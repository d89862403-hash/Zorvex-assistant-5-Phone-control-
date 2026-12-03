package com.zorvex.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import androidx.webkit.WebViewAssetLoader
import com.zorvex.assistant.ai.GeminiBackendClient
import com.zorvex.assistant.ai.GeminiLiveWebSocketClient
import com.zorvex.assistant.bridge.ZorvexNativeBridge
import com.zorvex.assistant.commands.LocalCommandRouter
import com.zorvex.assistant.device.DeviceControlManager
import com.zorvex.assistant.security.SecureConfigStore
import com.zorvex.assistant.service.FloatingOrbService
import com.zorvex.assistant.service.ZorvexForegroundService
import com.zorvex.assistant.service.ZorvexNotificationListenerService
import com.zorvex.assistant.service.ZorvexPhoneControlAccessibilityService
import com.zorvex.assistant.voice.LiveAudioEngine
import com.zorvex.assistant.voice.SensorInterruptManager
import com.zorvex.assistant.voice.SpeechEngineManager
import kotlinx.coroutines.launch
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var speechEngine: SpeechEngineManager
    private lateinit var liveAudioEngine: LiveAudioEngine
    private lateinit var liveClient: GeminiLiveWebSocketClient
    private lateinit var sensorInterrupt: SensorInterruptManager
    private lateinit var deviceControl: DeviceControlManager
    private lateinit var commandRouter: LocalCommandRouter
    private lateinit var configStore: SecureConfigStore
    private lateinit var geminiClient: GeminiBackendClient
    private lateinit var nativeBridge: ZorvexNativeBridge

    private var pendingRequiredPermission: String? = null
    private var pendingPermissionAction: (() -> Unit)? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val required = pendingRequiredPermission
        val callback = pendingPermissionAction
        pendingRequiredPermission = null
        pendingPermissionAction = null

        val granted = if (required != null) {
            results[required] == true ||
                ContextCompat.checkSelfPermission(this, required) == PackageManager.PERMISSION_GRANTED
        } else {
            results.values.any { it }
        }

        if (granted) {
            callback?.invoke()
        } else {
            val label = when (required) {
                Manifest.permission.RECORD_AUDIO -> "Microphone"
                Manifest.permission.CAMERA -> "Camera"
                Manifest.permission.POST_NOTIFICATIONS -> "Notification"
                else -> "Required"
            }
            evalJs("window.onAndroidFeatureMessage && window.onAndroidFeatureMessage(${JSONObject.quote("$label permission denied by user.")});")
        }

        if (::nativeBridge.isInitialized) {
            nativeBridge.pushStatusToWeb()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)

        WindowCompat.setDecorFitsSystemWindows(window, true)
        window.statusBarColor = Color.parseColor("#050507")
        window.navigationBarColor = Color.parseColor("#050507")

        configStore = SecureConfigStore(this)
        geminiClient = GeminiBackendClient(this, configStore)
        deviceControl = DeviceControlManager(this)
        commandRouter = LocalCommandRouter(deviceControl)

        liveAudioEngine = LiveAudioEngine(
            context = this,
            onPcmInputChunk = { base64Pcm ->
                if (::liveClient.isInitialized) {
                    liveClient.sendAudioChunk(base64Pcm)
                }
            },
            onAudioLevel = { level ->
                evalJs("window.onAndroidLiveAudioLevel && window.onAndroidLiveAudioLevel($level);")
            },
            onError = { err ->
                evalJs("window.onAndroidLiveError && window.onAndroidLiveError(${JSONObject.quote(err)});")
            }
        ).apply {
            talkOverEnabled = configStore.isTalkOverEnabled()
        }

        liveClient = GeminiLiveWebSocketClient(
            context = this,
            configStore = configStore,
            audioEngine = liveAudioEngine,
            commandRouter = commandRouter,
            onStateChanged = { state ->
                evalJs("window.onAndroidLiveState && window.onAndroidLiveState(${JSONObject.quote(state)});")
            },
            onTranscript = { role, text ->
                if (role == "user" && configStore.isLearningEnabled() && text.isNotBlank()) {
                    if (Regex("[\\u0900-\\u097F\\u0980-\\u09FF]").containsMatchIn(text) ||
                        Regex("\\b(kya|hai|hain|karo|baje|kitni|kaun|kaise|koro|koto)\\b", RegexOption.IGNORE_CASE).containsMatchIn(text)
                    ) {
                        configStore.recordLearnedPreference("Uses Hindi, Hinglish, or Bengali voice commands")
                    }
                }
                evalJs("window.onAndroidLiveTranscript && window.onAndroidLiveTranscript(${JSONObject.quote(role)}, ${JSONObject.quote(text)});")
            },
            onError = { err ->
                evalJs("window.onAndroidLiveError && window.onAndroidLiveError(${JSONObject.quote(err)});")
            }
        )

        speechEngine = SpeechEngineManager(
            context = this,
            onStateChanged = { state ->
                if (state == "STANDBY" && configStore.isWakeWordEnabled()) {
                    ZorvexForegroundService.sendAction(this, ZorvexForegroundService.ACTION_RESUME_WAKE_WORD)
                }
                evalJs("window.onAndroidSpeechState && window.onAndroidSpeechState(${JSONObject.quote(state)});")
            },
            onPartialTranscript = { partial ->
                evalJs("window.onAndroidSpeechPartial && window.onAndroidSpeechPartial(${JSONObject.quote(partial)});")
            },
            onTranscript = { transcript, alternatives, confidence ->
                handlePhoneSpeechTranscript(transcript, alternatives, confidence)
            },
            onError = { error ->
                ZorvexForegroundService.sendAction(this, ZorvexForegroundService.ACTION_RESUME_WAKE_WORD)
                evalJs("window.onAndroidSpeechError && window.onAndroidSpeechError(${JSONObject.quote(error)});")
            }
        ).apply {
            talkOverEnabled = configStore.isTalkOverEnabled()
            continuousModeEnabled = configStore.isContinuousSpeechEnabled()
        }

        sensorInterrupt = SensorInterruptManager(this) {
            if (liveClient.isActive()) {
                liveAudioEngine.flushPlayback()
                evalJs("window.onAndroidWaveInterrupt && window.onAndroidWaveInterrupt();")
            } else {
                speechEngine.stopSpeaking()
                evalJs("window.onAndroidWaveInterrupt && window.onAndroidWaveInterrupt();")
            }
        }

        if (configStore.isWaveInterruptEnabled()) {
            val (ok, _) = sensorInterrupt.setEnabled(true)
            if (!ok) {
                configStore.setWaveInterruptEnabled(false)
            }
        }

        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#050507"))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.allowFileAccess = false
            settings.allowContentAccess = false
        }

        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        nativeBridge = ZorvexNativeBridge(
            context = this,
            device = deviceControl,
            commandRouter = commandRouter,
            speech = speechEngine,
            liveAudioEngine = liveAudioEngine,
            liveClient = liveClient,
            sensorInterrupt = sensorInterrupt,
            geminiClient = geminiClient,
            configStore = configStore,
            scope = lifecycleScope,
            requestPermissionsForFeature = { permissions, onGranted ->
                requestPermissionsOnDemand(permissions, onGranted)
            },
            dispatchToWeb = { script -> evalJs(script) }
        )

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest
            ): WebResourceResponse? {
                return assetLoader.shouldInterceptRequest(request.url)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                nativeBridge.pushStatusToWeb()
            }
        }
        webView.webChromeClient = WebChromeClient()

        webView.addJavascriptInterface(nativeBridge, "ZorvexAndroid")
        setContentView(webView)
        webView.loadUrl("https://appassets.androidplatform.net/assets/www/index.html")

        ZorvexForegroundService.stateListener = {
            if (::nativeBridge.isInitialized) nativeBridge.pushStatusToWeb()
        }
        FloatingOrbService.stateListener = {
            if (::nativeBridge.isInitialized) nativeBridge.pushStatusToWeb()
        }
        ZorvexNotificationListenerService.statusListener = {
            if (::nativeBridge.isInitialized) nativeBridge.pushStatusToWeb()
        }
        ZorvexPhoneControlAccessibilityService.statusListener = {
            if (::nativeBridge.isInitialized) nativeBridge.pushStatusToWeb()
        }

        handleLaunchIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        reconcilePermissionsAndServices()
        if (::nativeBridge.isInitialized) {
            nativeBridge.pushStatusToWeb()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleLaunchIntent(intent)
    }

    private fun reconcilePermissionsAndServices() {
        if (FloatingOrbService.isRunning && !Settings.canDrawOverlays(this)) {
            stopService(Intent(this, FloatingOrbService::class.java))
        }

        val micGranted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        if (!micGranted && ZorvexForegroundService.isRunning) {
            configStore.setWakeWordEnabled(false)
            configStore.setBackgroundEnabled(false)
            ZorvexForegroundService.sendAction(this, ZorvexForegroundService.ACTION_STOP_SERVICE)
        } else if (micGranted && (configStore.isBackgroundEnabled() || configStore.isWakeWordEnabled()) && !ZorvexForegroundService.isRunning) {
            val action = if (configStore.isWakeWordEnabled()) {
                ZorvexForegroundService.ACTION_START_WAKE_WORD
            } else {
                ZorvexForegroundService.ACTION_START_BACKGROUND
            }
            ZorvexForegroundService.sendAction(this, action)
        }

        if (deviceControl.isNotificationListenerPermitted() &&
            ZorvexNotificationListenerService.instance == null &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.N
        ) {
            runCatching {
                NotificationListenerService.requestRebind(
                    ComponentName(this, ZorvexNotificationListenerService::class.java)
                )
            }
        }
    }

    private fun requestPermissionsOnDemand(permissions: Array<String>, onGranted: () -> Unit) {
        runOnUiThread {
            val missing = permissions.filter {
                ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
            }
            if (missing.isEmpty()) {
                onGranted()
                nativeBridge.pushStatusToWeb()
                return@runOnUiThread
            }
            pendingRequiredPermission = missing.first()
            pendingPermissionAction = onGranted
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun handlePhoneSpeechTranscript(
        transcript: String,
        alternatives: List<String>,
        confidence: Float
    ) {
        val bestTranscript = commandRouter.pickBestAlternative(alternatives).ifBlank { transcript }
        evalJs("window.onAndroidSpeechResult && window.onAndroidSpeechResult(${JSONObject.quote(bestTranscript)});")

        val lower = bestTranscript.lowercase()
        val allowLocal = configStore.isLocalCommandsEnabled() || lower.contains("stop") || lower.contains("cancel")
        val localResult = if (allowLocal) commandRouter.tryExecute(bestTranscript, confidence, confirmed = false) else null

        if (localResult != null) {
            if (localResult.optBoolean("unclear", false)) {
                val msg = localResult.optString("message")
                evalJs("window.onAndroidFeatureMessage && window.onAndroidFeatureMessage(${JSONObject.quote(msg)});")
                speechEngine.resumeContinuousIfNeeded()
                return
            }

            if (localResult.optBoolean("needsConfirmation", false)) {
                evalJs("window.onAndroidVoiceConfirmationRequired && window.onAndroidVoiceConfirmationRequired(${JSONObject.quote(localResult.toString())});")
                return
            }

            if (localResult.optString("needsPermission") == "camera") {
                val turnOn = !Regex("\\b(off|of|band|bandh|bondho|bujhao)\\b|बंद|বন্ধ|ऑफ|অফ").containsMatchIn(lower)
                requestPermissionsOnDemand(arrayOf(Manifest.permission.CAMERA)) {
                    val retry = deviceControl.toggleTorch(turnOn)
                    val msg = JSONObject.quote(retry.optString("message"))
                    evalJs("window.onAndroidFeatureMessage && window.onAndroidFeatureMessage($msg);")
                }
            }

            val msg = localResult.optString("message")
            val ok = localResult.optBoolean("ok")
            val title = localResult.optString("actionName", "Local command")
            val lang = localResult.optString("language", "en-IN")
            val payload = JSONObject().apply {
                put("requestId", "speech_local_${System.currentTimeMillis()}")
                put("ok", ok)
                put("reply", msg)
                put("language", lang)
                put("actionType", "LOCAL")
                put("actionTitle", title)
                put("actionPayload", "")
                put("errorCode", if (ok) "" else "LOCAL_RESTRICTED")
            }
            evalJs("window.onAndroidGeminiResult && window.onAndroidGeminiResult(${JSONObject.quote(payload.toString())});")
            return
        }

        if (configStore.getActiveUserProfile() == null) {
            evalJs("window.onAndroidRequireLogin && window.onAndroidRequireLogin();")
            return
        }

        lifecycleScope.launch {
            val bat = deviceControl.getBatteryInfo().optString("statusText", "")
            val reply = geminiClient.askGemini(
                prompt = bestTranscript,
                mode = "assistant",
                batteryLevel = bat
            )
            val payload = JSONObject().apply {
                put("requestId", "speech_ai_${System.currentTimeMillis()}")
                put("ok", reply.ok)
                put("reply", reply.reply)
                put("language", reply.language)
                put("actionType", reply.actionType)
                put("actionTitle", reply.actionTitle)
                put("actionPayload", reply.actionPayload)
                put("errorCode", reply.errorCode ?: "")
            }
            evalJs("window.onAndroidGeminiResult && window.onAndroidGeminiResult(${JSONObject.quote(payload.toString())});")
        }
    }

    private fun handleLaunchIntent(intent: Intent?) {
        when (intent?.action) {
            ACTION_START_VOICE,
            ACTION_WAKE_WORD_TRIGGERED,
            Intent.ACTION_ASSIST,
            Intent.ACTION_VOICE_COMMAND -> {
                webView.postDelayed({
                    if (configStore.getActiveUserProfile() == null) {
                        evalJs("window.onAndroidRequireLogin && window.onAndroidRequireLogin();")
                    } else if (!configStore.isGeminiKeyValidated()) {
                        evalJs("window.onAndroidShowApiKeySetup && window.onAndroidShowApiKeySetup();")
                    } else if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                        requestPermissionsOnDemand(arrayOf(Manifest.permission.RECORD_AUDIO)) {
                            if (configStore.isPhoneSpeechEnabled()) {
                                nativeBridge.startPhoneSpeechRecognition(configStore.getVoiceLanguagePreference())
                            } else {
                                liveClient.startSession()
                            }
                        }
                    } else if (configStore.isPhoneSpeechEnabled()) {
                        nativeBridge.startPhoneSpeechRecognition(configStore.getVoiceLanguagePreference())
                    } else {
                        liveClient.startSession()
                    }
                }, 450)
            }
            ACTION_OPEN_TYPE_PROMPT -> {
                webView.postDelayed({
                    evalJs("window.openTextPromptModal && window.openTextPromptModal();")
                }, 350)
            }
        }
    }

    private fun evalJs(script: String) {
        runOnUiThread {
            if (::webView.isInitialized) {
                webView.evaluateJavascript(script, null)
            }
        }
    }

    override fun onDestroy() {
        ZorvexForegroundService.stateListener = null
        FloatingOrbService.stateListener = null
        ZorvexNotificationListenerService.statusListener = null
        ZorvexPhoneControlAccessibilityService.statusListener = null
        liveClient.endSession(silent = true)
        sensorInterrupt.release()
        speechEngine.destroy()
        webView.destroy()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START_VOICE = "com.zorvex.assistant.ACTION_START_VOICE"
        const val ACTION_OPEN_TYPE_PROMPT = "com.zorvex.assistant.ACTION_OPEN_TYPE_PROMPT"
        const val ACTION_WAKE_WORD_TRIGGERED = "com.zorvex.assistant.ACTION_WAKE_WORD_TRIGGERED"
    }
}
