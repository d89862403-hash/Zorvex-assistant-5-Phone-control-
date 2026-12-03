package com.zorvex.assistant.bridge

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.webkit.JavascriptInterface
import androidx.core.content.ContextCompat
import com.zorvex.assistant.ai.GeminiBackendClient
import com.zorvex.assistant.ai.GeminiLiveWebSocketClient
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

class ZorvexNativeBridge(
    private val context: Context,
    private val device: DeviceControlManager,
    private val commandRouter: LocalCommandRouter,
    private val speech: SpeechEngineManager,
    private val liveAudioEngine: LiveAudioEngine,
    private val liveClient: GeminiLiveWebSocketClient,
    private val sensorInterrupt: SensorInterruptManager,
    private val geminiClient: GeminiBackendClient,
    private val configStore: SecureConfigStore,
    private val scope: CoroutineScope,
    private val requestPermissionsForFeature: (Array<String>, () -> Unit) -> Unit,
    private val dispatchToWeb: (String) -> Unit
) {

    @JavascriptInterface
    fun isNativeAndroid(): Boolean = true

    // --- Authentication & Multi-User Profile Management (Keystore AES-256-GCM + PBKDF2) ---

    @JavascriptInterface
    fun getAuthSessionJson(): String {
        val profile = configStore.getActiveUserProfile()
        return JSONObject().apply {
            put("authenticated", profile != null)
            if (profile != null) put("user", profile) else put("user", JSONObject.NULL)
        }.toString()
    }

    @JavascriptInterface
    fun registerUserAsync(requestId: String, payloadJson: String) {
        scope.launch(Dispatchers.Main) {
            val body = runCatching { JSONObject(payloadJson) }.getOrNull()
            if (body == null) {
                emitAuthResult(requestId, false, "Invalid registration payload.", "INVALID_PAYLOAD")
                return@launch
            }
            val fullName = body.optString("fullName").trim()
            val geminiApiKey = body.optString("geminiApiKey").trim()
            val aboutMe = body.optString("aboutMe").trim()
            val interests = body.optString("interests").trim()
            val profession = body.optString("profession").trim()
            val userId = body.optString("userId").trim()
            val password = body.optString("password")
            val confirmPassword = body.optString("confirmPassword")

            if (password != confirmPassword) {
                emitAuthResult(requestId, false, "Password and Confirm Password do not match.", "PASSWORD_MISMATCH")
                return@launch
            }

            val keyCheck = geminiClient.validateApiKey(geminiApiKey)
            if (!keyCheck.ok) {
                emitAuthResult(requestId, false, keyCheck.message, keyCheck.errorCode ?: "INVALID_API_KEY")
                return@launch
            }

            val reg = configStore.registerLocalUser(
                fullName = fullName,
                geminiApiKey = geminiApiKey,
                apiKeyValidated = true,
                aboutMe = aboutMe,
                interests = interests,
                profession = profession,
                userId = userId,
                password = password
            )
            emitAuthResult(requestId, reg.ok, reg.message, reg.errorCode ?: "", reg.userJson)
        }
    }

    @JavascriptInterface
    fun loginUser(userId: String, password: String): String {
        val res = configStore.loginLocalUser(userId, password)
        pushStatusToWeb()
        return JSONObject().apply {
            put("ok", res.ok)
            put("message", res.message)
            put("errorCode", res.errorCode ?: "")
            if (res.userJson != null) put("user", res.userJson)
        }.toString()
    }

    @JavascriptInterface
    fun logoutUser(): String {
        liveClient.endSession(silent = true)
        speech.stopListening()
        speech.stopSpeaking()
        configStore.logoutLocalUser()
        pushStatusToWeb()
        return JSONObject().apply {
            put("ok", true)
            put("message", "Logged out securely.")
        }.toString()
    }

    @JavascriptInterface
    fun forgotPasswordResetJson(payloadJson: String): String {
        val body = runCatching { JSONObject(payloadJson) }.getOrNull()
            ?: return jsonOutcome(false, "Invalid password reset payload.")
        val userId = body.optString("userId")
        val geminiApiKey = body.optString("geminiApiKey")
        val newPassword = body.optString("newPassword")
        val confirmPassword = body.optString("confirmNewPassword")
        if (newPassword != confirmPassword) {
            return jsonOutcome(false, "New password and Confirm Password do not match.")
        }
        val res = configStore.resetPasswordWithApiKey(userId, geminiApiKey, newPassword)
        return JSONObject().apply {
            put("ok", res.ok)
            put("message", res.message)
            put("errorCode", res.errorCode ?: "")
        }.toString()
    }

    @JavascriptInterface
    fun updateUserProfileAsync(requestId: String, payloadJson: String) {
        scope.launch(Dispatchers.Main) {
            val body = runCatching { JSONObject(payloadJson) }.getOrNull()
            if (body == null) {
                emitAuthResult(requestId, false, "Invalid profile payload.", "INVALID_PAYLOAD")
                return@launch
            }
            val fullName = body.optString("fullName").trim()
            val aboutMe = body.optString("aboutMe").trim()
            val interests = body.optString("interests").trim()
            val profession = body.optString("profession").trim()
            val newApiKey = body.optString("geminiApiKey").trim()

            if (newApiKey.isNotEmpty()) {
                val keyCheck = geminiClient.validateApiKey(newApiKey)
                if (!keyCheck.ok) {
                    emitAuthResult(requestId, false, keyCheck.message, keyCheck.errorCode ?: "INVALID_API_KEY")
                    return@launch
                }
            }

            val updated = configStore.updateActiveProfile(
                fullName = fullName,
                aboutMe = aboutMe,
                interests = interests,
                profession = profession,
                newGeminiApiKey = newApiKey.takeIf { it.isNotEmpty() }
            )
            pushStatusToWeb()
            emitAuthResult(requestId, updated.ok, updated.message, updated.errorCode ?: "", updated.userJson)
        }
    }

    @JavascriptInterface
    fun changePasswordJson(currentPassword: String, newPassword: String, confirmPassword: String): String {
        if (newPassword != confirmPassword) {
            return jsonOutcome(false, "New password and confirmation do not match.")
        }
        val res = configStore.changeActivePassword(currentPassword, newPassword)
        return JSONObject().apply {
            put("ok", res.ok)
            put("message", res.message)
            put("errorCode", res.errorCode ?: "")
        }.toString()
    }

    @JavascriptInterface
    fun clearPersonalProfileFields(): String {
        val res = configStore.clearActivePersonalFields()
        pushStatusToWeb()
        return JSONObject().apply {
            put("ok", res.ok)
            put("message", res.message)
            if (res.userJson != null) put("user", res.userJson)
        }.toString()
    }

    private fun emitAuthResult(
        requestId: String,
        ok: Boolean,
        message: String,
        errorCode: String,
        userJson: JSONObject? = null
    ) {
        val payload = JSONObject().apply {
            put("requestId", requestId)
            put("ok", ok)
            put("message", message)
            put("errorCode", errorCode)
            if (userJson != null) put("user", userJson)
        }
        val escaped = JSONObject.quote(payload.toString())
        dispatchToWeb("window.onAndroidAuthAsyncResult && window.onAndroidAuthAsyncResult($escaped);")
    }

    // --- Gemini Key Management ---

    @JavascriptInterface
    fun getGeminiKeyStatus(): String {
        val raw = configStore.getGeminiApiKey()
        return JSONObject().apply {
            put("configured", raw.isNotEmpty())
            put("validated", configStore.isGeminiKeyValidated())
            put("maskedKey", configStore.getMaskedGeminiApiKey())
            put("storage", "Android Keystore (AES-256-GCM)")
        }.toString()
    }

    @JavascriptInterface
    fun validateAndSaveGeminiKey(requestId: String, apiKey: String, saveOnSuccess: Boolean) {
        scope.launch(Dispatchers.Main) {
            val result = geminiClient.validateApiKey(apiKey)
            if (result.ok && saveOnSuccess) {
                configStore.setGeminiApiKey(apiKey, true)
            }
            val payload = JSONObject().apply {
                put("requestId", requestId)
                put("ok", result.ok)
                put("message", result.message)
                put("errorCode", result.errorCode ?: "")
                put("maskedKey", result.maskedKey)
            }
            val escaped = JSONObject.quote(payload.toString())
            dispatchToWeb("window.onAndroidKeyValidationResult && window.onAndroidKeyValidationResult($escaped);")
            pushStatusToWeb()
        }
    }

    @JavascriptInterface
    fun validateStoredGeminiKey(requestId: String) {
        scope.launch(Dispatchers.Main) {
            val stored = configStore.getGeminiApiKey()
            val result = geminiClient.validateApiKey(stored)
            configStore.setGeminiKeyValidated(result.ok)
            val payload = JSONObject().apply {
                put("requestId", requestId)
                put("ok", result.ok)
                put("message", result.message)
                put("errorCode", result.errorCode ?: "")
                put("maskedKey", configStore.getMaskedGeminiApiKey())
            }
            val escaped = JSONObject.quote(payload.toString())
            dispatchToWeb("window.onAndroidKeyValidationResult && window.onAndroidKeyValidationResult($escaped);")
            pushStatusToWeb()
        }
    }

    @JavascriptInterface
    fun removeGeminiKey(): String {
        liveClient.endSession(silent = true)
        configStore.removeGeminiApiKey()
        pushStatusToWeb()
        return JSONObject().apply {
            put("ok", true)
            put("message", "Gemini API key removed from Android Keystore.")
        }.toString()
    }

    // --- Live & Speech Sessions ---

    @JavascriptInterface
    fun startLiveSession(): String {
        if (configStore.getActiveUserProfile() == null) {
            return jsonOutcome(false, "Please log in first to start Gemini Live.")
        }
        if (!hasPermission(Manifest.permission.RECORD_AUDIO)) {
            requestPermissionsForFeature(arrayOf(Manifest.permission.RECORD_AUDIO)) {
                liveClient.startSession()
                pushStatusToWeb()
            }
            return JSONObject().apply {
                put("ok", false)
                put("needsPermission", "microphone")
                put("message", "Microphone permission requested to start Gemini Live.")
            }.toString()
        }
        liveClient.startSession()
        return JSONObject().apply {
            put("ok", true)
            put("message", "Starting Gemini Live session…")
        }.toString()
    }

    @JavascriptInterface
    fun endLiveSession() {
        liveClient.endSession()
    }

    @JavascriptInterface
    fun isLiveSessionActive(): Boolean = liveClient.isActive()

    // --- Device Actions ---

    @JavascriptInterface
    fun isTorchOn(): Boolean = device.isTorchOn()

    @JavascriptInterface
    fun toggleTorch(turnOn: Boolean): String {
        val res = device.toggleTorch(turnOn)
        if (res.optString("needsPermission") == "camera") {
            requestPermissionsForFeature(arrayOf(Manifest.permission.CAMERA)) {
                val retry = device.toggleTorch(turnOn)
                val msg = JSONObject.quote(retry.optString("message"))
                dispatchToWeb("window.onAndroidFeatureMessage && window.onAndroidFeatureMessage($msg);")
                pushStatusToWeb()
            }
        }
        return res.toString()
    }

    @JavascriptInterface
    fun getBatteryInfo(): String = device.getBatteryInfo().toString()

    @JavascriptInterface
    fun adjustVolume(direction: String): String = device.adjustVolume(direction).toString()

    @JavascriptInterface
    fun mediaControl(action: String): String = device.controlMedia(action).toString()

    @JavascriptInterface
    fun openApp(appQuery: String): String = device.openInstalledApp(appQuery).toString()

    @JavascriptInterface
    fun openWifiSettings(): String = device.openWifiSettings().toString()

    @JavascriptInterface
    fun openDeviceSettings(): String = device.openDeviceSettings().toString()

    @JavascriptInterface
    fun setTimer(seconds: Int, label: String): String = device.setTimer(seconds, label).toString()

    @JavascriptInterface
    fun setAlarm(hour: Int, minute: Int, label: String): String = device.setAlarm(hour, minute, label).toString()

    @JavascriptInterface
    fun openDialer(phoneNumber: String): String = device.openDialer(phoneNumber).toString()

    @JavascriptInterface
    fun sendWhatsAppDraft(recipient: String, message: String): String =
        device.openWhatsAppDraft(recipient, message).toString()

    @JavascriptInterface
    fun confirmVoiceCommand(transcript: String): String {
        val res = commandRouter.tryExecute(transcript, 1.0f, confirmed = true)
            ?: return jsonOutcome(false, "Could not interpret command: $transcript")
        if (res.optString("needsPermission") == "camera") {
            val turnOn = !Regex("\\b(off|of|band|bandh|bondho|bujhao)\\b|बंद|বন্ধ|ऑफ|অফ").containsMatchIn(transcript.lowercase())
            requestPermissionsForFeature(arrayOf(Manifest.permission.CAMERA)) {
                val retry = device.toggleTorch(turnOn)
                val msg = JSONObject.quote(retry.optString("message"))
                dispatchToWeb("window.onAndroidFeatureMessage && window.onAndroidFeatureMessage($msg);")
            }
        }
        return res.toString()
    }

    @JavascriptInterface
    fun setVoiceLanguagePreference(lang: String): String {
        configStore.setVoiceLanguagePreference(lang)
        pushStatusToWeb()
        return JSONObject().apply {
            put("ok", true)
            put("language", configStore.getVoiceLanguagePreference())
            put("message", "Voice language updated to ${configStore.getVoiceLanguagePreference()}.")
        }.toString()
    }

    @JavascriptInterface
    fun setContinuousSpeechMode(enabled: Boolean): String {
        configStore.setContinuousSpeechEnabled(enabled)
        speech.continuousModeEnabled = enabled
        pushStatusToWeb()
        return JSONObject().apply {
            put("ok", true)
            put("enabled", enabled)
            put(
                "message",
                if (enabled) "Continuous listening mode enabled."
                else "Single-utterance listening mode enabled."
            )
        }.toString()
    }

    @JavascriptInterface
    fun startListening(lang: String) {
        if (configStore.isPhoneSpeechEnabled()) {
            startPhoneSpeechRecognition(lang)
        } else {
            startLiveSession()
        }
    }

    @JavascriptInterface
    fun stopListening() {
        if (speech.isListeningNow) {
            speech.stopListening()
        }
        if (liveClient.isActive()) {
            liveClient.endSession()
        }
    }

    @JavascriptInterface
    fun speakText(text: String, lang: String) {
        speech.speak(text, if (lang.isBlank()) "en-IN" else lang)
    }

    @JavascriptInterface
    fun stopSpeaking() {
        speech.stopSpeaking()
    }

    @JavascriptInterface
    fun askGeminiAsync(requestId: String, prompt: String, mode: String, screenSummary: String) {
        if (configStore.getActiveUserProfile() == null) {
            val payload = JSONObject().apply {
                put("requestId", requestId)
                put("ok", false)
                put("reply", "Please log in first to use ZORVEX.")
                put("language", "en-IN")
                put("actionType", "NONE")
                put("actionTitle", "Auth required")
                put("errorCode", "AUTH_REQUIRED")
            }
            dispatchToWeb("window.onAndroidGeminiResult && window.onAndroidGeminiResult(${JSONObject.quote(payload.toString())});")
            return
        }

        if (configStore.isLearningEnabled() && prompt.isNotBlank()) {
            if (Regex("[\\u0900-\\u097F\\u0980-\\u09FF]").containsMatchIn(prompt) ||
                Regex("\\b(kya|hai|hain|karo|baje|kitni|kaun|kaise|koro|koto|shomoy)\\b", RegexOption.IGNORE_CASE).containsMatchIn(prompt)
            ) {
                configStore.recordLearnedPreference("Uses Hindi, Hinglish, or Bengali voice commands")
            }
            if (mode.isNotBlank() && mode != "assistant") {
                configStore.recordLearnedPreference("Uses Gemini $mode mode")
            }
        }

        scope.launch(Dispatchers.Main) {
            val bat = device.getBatteryInfo().optString("statusText", "")
            val resolvedScreenSummary = if (mode == "screen" && screenSummary.isBlank()) {
                ZorvexPhoneControlAccessibilityService.instance?.captureSafeScreenSummary().orEmpty()
            } else {
                screenSummary
            }
            val reply = geminiClient.askGemini(
                prompt = prompt,
                mode = mode.ifBlank { "assistant" },
                batteryLevel = bat,
                screenSummary = resolvedScreenSummary
            )
            val payload = JSONObject().apply {
                put("requestId", requestId)
                put("ok", reply.ok)
                put("reply", reply.reply)
                put("language", reply.language)
                put("actionType", reply.actionType)
                put("actionTitle", reply.actionTitle)
                put("actionPayload", reply.actionPayload)
                put("errorCode", reply.errorCode ?: "")
            }
            val escaped = JSONObject.quote(payload.toString())
            dispatchToWeb("window.onAndroidGeminiResult && window.onAndroidGeminiResult($escaped);")
            pushStatusToWeb()
        }
    }

    @JavascriptInterface
    fun setBackendUrl(url: String): String {
        val trimmed = url.trim().trimEnd('/')
        configStore.setBackendUrl(if (trimmed.isBlank()) "direct" else trimmed)
        val isDirect = configStore.isDirectGeminiMode()
        if (isDirect) {
            configStore.setBackendUrl("direct")
        }
        pushStatusToWeb()
        return JSONObject().apply {
            put("ok", true)
            put("backendMode", if (isDirect) "direct" else "custom")
            put("url", if (isDirect) "direct" else configStore.getBackendUrl())
            put(
                "message",
                if (isDirect) "Using Direct Google Gemini API (no external server needed)."
                else "Custom ZORVEX backend URL updated."
            )
        }.toString()
    }

    @JavascriptInterface
    fun getBackendUrl(): String = if (configStore.isDirectGeminiMode()) "direct" else configStore.getBackendUrl()

    @JavascriptInterface
    fun setTalkOverEnabled(enabled: Boolean): String {
        configStore.setTalkOverEnabled(enabled)
        liveAudioEngine.talkOverEnabled = enabled
        speech.talkOverEnabled = enabled
        pushStatusToWeb()
        return JSONObject().apply {
            put("ok", true)
            put("enabled", enabled)
            put(
                "message",
                if (enabled) "Talk over ZORVEX enabled — voice barge-in active during replies."
                else "Talk over ZORVEX disabled — mic pauses while ZORVEX speaks."
            )
        }.toString()
    }

    @JavascriptInterface
    fun setWaveInterruptEnabled(enabled: Boolean): String {
        val (ok, msg) = sensorInterrupt.setEnabled(enabled)
        configStore.setWaveInterruptEnabled(ok && enabled)
        pushStatusToWeb()
        return JSONObject().apply {
            put("ok", ok)
            put("available", sensorInterrupt.isAvailable())
            put("enabled", sensorInterrupt.isEnabled())
            put("message", msg)
        }.toString()
    }

    @JavascriptInterface
    fun setFloatingOrbEnabled(enabled: Boolean): String {
        return if (enabled) {
            if (!Settings.canDrawOverlays(context)) {
                device.openOverlaySettings()
                pushStatusToWeb()
                JSONObject().apply {
                    put("ok", false)
                    put("running", false)
                    put("needsPermission", "overlay")
                    put("message", "Grant 'Display over other apps' permission in Android Settings, then return.")
                }.toString()
            } else {
                context.startService(Intent(context, FloatingOrbService::class.java))
                pushStatusToWeb()
                JSONObject().apply {
                    put("ok", true)
                    put("running", true)
                    put("message", "Floating Orb enabled over all apps.")
                }.toString()
            }
        } else {
            context.stopService(Intent(context, FloatingOrbService::class.java))
            pushStatusToWeb()
            JSONObject().apply {
                put("ok", true)
                put("running", false)
                put("message", "Floating Orb disabled.")
            }.toString()
        }
    }

    @JavascriptInterface
    fun setMissedNotificationsEnabled(enabled: Boolean): String {
        if (!enabled) {
            pushStatusToWeb()
            return JSONObject().apply {
                put("ok", true)
                put("permitted", device.isNotificationListenerPermitted())
                put("connected", ZorvexNotificationListenerService.instance != null)
                put("message", "Missed notifications summary disabled.")
            }.toString()
        }

        val permitted = device.isNotificationListenerPermitted()
        if (!permitted) {
            device.openNotificationListenerSettings()
            pushStatusToWeb()
            return JSONObject().apply {
                put("ok", false)
                put("permitted", false)
                put("connected", false)
                put("needsPermission", "notificationListener")
                put("message", "Enable ZORVEX in Android Notification Access settings. Status updates automatically on return.")
            }.toString()
        }

        if (ZorvexNotificationListenerService.instance == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            runCatching {
                NotificationListenerService.requestRebind(
                    ComponentName(context, ZorvexNotificationListenerService::class.java)
                )
            }
        }
        val connected = ZorvexNotificationListenerService.instance != null
        pushStatusToWeb()
        return JSONObject().apply {
            put("ok", true)
            put("permitted", true)
            put("connected", connected)
            put(
                "message",
                if (connected) "Notification Listener active and connected."
                else "Notification Access granted — waiting for Android system service bind."
            )
        }.toString()
    }

    @JavascriptInterface
    fun getMissedNotificationsSummary(): String {
        return ZorvexNotificationListenerService.instance?.getRecentSummaryJson() ?: "[]"
    }

    @JavascriptInterface
    fun setPhoneControlEnabled(enabled: Boolean): String {
        if (!enabled) {
            val service = ZorvexPhoneControlAccessibilityService.instance
            if (service != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                service.disableSelf()
                pushStatusToWeb()
                return JSONObject().apply {
                    put("ok", true)
                    put("permitted", false)
                    put("connected", false)
                    put("message", "Phone control (voice assistant) disabled.")
                }.toString()
            }
            device.openAccessibilitySettings()
            pushStatusToWeb()
            return JSONObject().apply {
                put("ok", true)
                put("permitted", device.isPhoneControlAccessibilityEnabled())
                put("connected", ZorvexPhoneControlAccessibilityService.instance != null)
                put("message", "Opened Android Accessibility settings to manage Phone control.")
            }.toString()
        }

        val permitted = device.isPhoneControlAccessibilityEnabled()
        val connected = ZorvexPhoneControlAccessibilityService.instance != null
        if (!permitted || !connected) {
            device.openAccessibilitySettings()
            pushStatusToWeb()
            return JSONObject().apply {
                put("ok", false)
                put("permitted", permitted)
                put("connected", connected)
                put("needsPermission", "phoneControlAccessibility")
                put("message", "Open Downloaded apps → 'Phone control (voice assistant)' and enable both switches.")
            }.toString()
        }

        pushStatusToWeb()
        return JSONObject().apply {
            put("ok", true)
            put("permitted", true)
            put("connected", true)
            put("message", "Phone control (voice assistant) is already active.")
        }.toString()
    }

    @JavascriptInterface
    fun openPhoneControlSettings(): Boolean = device.openAccessibilitySettings()

    @JavascriptInterface
    fun getCurrentScreenSummary(): String {
        return ZorvexPhoneControlAccessibilityService.instance?.captureSafeScreenSummary().orEmpty()
    }

    @JavascriptInterface
    fun setWakeWordEnabled(enabled: Boolean): String {
        if (!enabled) {
            configStore.setWakeWordEnabled(false)
            ZorvexForegroundService.sendAction(context, ZorvexForegroundService.ACTION_STOP_WAKE_WORD)
            pushStatusToWeb()
            return JSONObject().apply {
                put("ok", true)
                put("active", false)
                put("message", "Wake word stopped.")
            }.toString()
        }

        if (!speech.isAvailable()) {
            configStore.setWakeWordEnabled(false)
            pushStatusToWeb()
            return JSONObject().apply {
                put("ok", false)
                put("active", false)
                put("message", "Android Speech Recognition service is unavailable on this device for wake-word verification.")
            }.toString()
        }

        if (!hasPermission(Manifest.permission.RECORD_AUDIO)) {
            val perms = buildMicAndNotifPermissions()
            requestPermissionsForFeature(perms) {
                configStore.setWakeWordEnabled(true)
                ZorvexForegroundService.sendAction(context, ZorvexForegroundService.ACTION_START_WAKE_WORD)
                pushStatusToWeb()
            }
            return JSONObject().apply {
                put("ok", false)
                put("active", false)
                put("needsPermission", "microphone")
                put("message", "Microphone permission requested for foreground wake-word detection.")
            }.toString()
        }

        configStore.setWakeWordEnabled(true)
        ZorvexForegroundService.sendAction(context, ZorvexForegroundService.ACTION_START_WAKE_WORD)
        pushStatusToWeb()
        return JSONObject().apply {
            put("ok", true)
            put("active", true)
            put(
                "message",
                "Wake word enabled (foreground mic active while screen is on; Android OS restricts screen-off 3P hotword)."
            )
        }.toString()
    }

    @JavascriptInterface
    fun setBackgroundRunning(enabled: Boolean): String {
        if (!enabled) {
            configStore.setBackgroundEnabled(false)
            configStore.setWakeWordEnabled(false)
            ZorvexForegroundService.sendAction(context, ZorvexForegroundService.ACTION_STOP_SERVICE)
            pushStatusToWeb()
            return JSONObject().apply {
                put("ok", true)
                put("running", false)
                put("message", "ZORVEX background service stopped.")
            }.toString()
        }

        if (!hasPermission(Manifest.permission.RECORD_AUDIO)) {
            val perms = buildMicAndNotifPermissions()
            requestPermissionsForFeature(perms) {
                configStore.setBackgroundEnabled(true)
                ZorvexForegroundService.sendAction(context, ZorvexForegroundService.ACTION_START_BACKGROUND)
                pushStatusToWeb()
            }
            return JSONObject().apply {
                put("ok", false)
                put("running", false)
                put("needsPermission", "microphone")
                put("message", "Microphone permission is required for Android 14+ background assistant service.")
            }.toString()
        }

        configStore.setBackgroundEnabled(true)
        ZorvexForegroundService.sendAction(context, ZorvexForegroundService.ACTION_START_BACKGROUND)
        pushStatusToWeb()
        return JSONObject().apply {
            put("ok", true)
            put("running", true)
            put("message", "ZorvexForegroundService running.")
        }.toString()
    }

    @JavascriptInterface
    fun setLocalCommandsEnabled(enabled: Boolean): String {
        configStore.setLocalCommandsEnabled(enabled)
        pushStatusToWeb()
        return JSONObject().apply {
            put("ok", true)
            put("enabled", enabled)
            put("message", if (enabled) "Local phone commands enabled." else "Local phone commands disabled.")
        }.toString()
    }

    @JavascriptInterface
    fun setPhoneSpeechServiceEnabled(enabled: Boolean): String {
        if (enabled && !speech.isAvailable()) {
            configStore.setPhoneSpeechEnabled(false)
            pushStatusToWeb()
            return JSONObject().apply {
                put("ok", false)
                put("available", false)
                put("enabled", false)
                put("message", "Android SpeechRecognizer service is not available on this device.")
            }.toString()
        }
        if (enabled && !hasPermission(Manifest.permission.RECORD_AUDIO)) {
            requestPermissionsForFeature(arrayOf(Manifest.permission.RECORD_AUDIO)) {
                configStore.setPhoneSpeechEnabled(true)
                pushStatusToWeb()
            }
            return JSONObject().apply {
                put("ok", false)
                put("available", speech.isAvailable())
                put("enabled", false)
                put("needsPermission", "microphone")
                put("message", "Microphone permission requested for Phone Speech Service.")
            }.toString()
        }
        configStore.setPhoneSpeechEnabled(enabled)
        if (!enabled && speech.isListeningNow) {
            speech.stopListening()
        }
        pushStatusToWeb()
        return JSONObject().apply {
            put("ok", true)
            put("available", speech.isAvailable())
            put("enabled", enabled)
            put(
                "message",
                if (enabled) "Continuous Phone Speech Service (Android SpeechRecognizer) enabled."
                else "Phone Speech Service disabled (using Gemini Live PCM audio)."
            )
        }.toString()
    }

    @JavascriptInterface
    fun startPhoneSpeechRecognition(lang: String): String {
        val chosenLang = lang.ifBlank { configStore.getVoiceLanguagePreference() }
        if (!speech.isAvailable()) {
            return JSONObject().apply {
                put("ok", false)
                put("message", "Android Speech Recognition service is unavailable on this device.")
            }.toString()
        }
        if (!hasPermission(Manifest.permission.RECORD_AUDIO)) {
            requestPermissionsForFeature(arrayOf(Manifest.permission.RECORD_AUDIO)) {
                ZorvexForegroundService.sendAction(context, ZorvexForegroundService.ACTION_PAUSE_WAKE_WORD)
                speech.continuousModeEnabled = configStore.isContinuousSpeechEnabled()
                speech.startListening(chosenLang)
            }
            return JSONObject().apply {
                put("ok", false)
                put("needsPermission", "microphone")
                put("message", "Microphone permission requested for Speech Recognition.")
            }.toString()
        }
        ZorvexForegroundService.sendAction(context, ZorvexForegroundService.ACTION_PAUSE_WAKE_WORD)
        speech.continuousModeEnabled = configStore.isContinuousSpeechEnabled()
        val (ok, msg) = speech.startListening(chosenLang)
        if (!ok) {
            ZorvexForegroundService.sendAction(context, ZorvexForegroundService.ACTION_RESUME_WAKE_WORD)
        }
        return JSONObject().apply {
            put("ok", ok)
            put("message", msg)
        }.toString()
    }

    @JavascriptInterface
    fun stopPhoneSpeechRecognition() {
        speech.stopListening()
        ZorvexForegroundService.sendAction(context, ZorvexForegroundService.ACTION_RESUME_WAKE_WORD)
    }

    @JavascriptInterface
    fun setLearningEnabled(enabled: Boolean): String {
        configStore.setLearningEnabled(enabled)
        pushStatusToWeb()
        return JSONObject().apply {
            put("ok", true)
            put("enabled", enabled)
            put("message", if (enabled) "On-device preference learning enabled." else "On-device learning paused.")
        }.toString()
    }

    @JavascriptInterface
    fun recordLearnedPreference(note: String): String {
        configStore.recordLearnedPreference(note)
        pushStatusToWeb()
        return JSONObject().apply {
            put("ok", true)
            put("count", configStore.getLearnedPreferences().size)
        }.toString()
    }

    @JavascriptInterface
    fun getLearnedPreferencesJson(): String {
        return JSONArray(configStore.getLearnedPreferences()).toString()
    }

    @JavascriptInterface
    fun clearLearnedPreferences(): String {
        configStore.clearLearnedPreferences()
        pushStatusToWeb()
        return JSONObject().apply {
            put("ok", true)
            put("message", "Learned preferences cleared from Keystore storage.")
        }.toString()
    }

    @JavascriptInterface
    fun getPermissionStatusJson(): String {
        val micGranted = hasPermission(Manifest.permission.RECORD_AUDIO)
        val hasFlash = device.hasFlashHardware()
        val camStatus = when {
            !hasFlash -> "NOT_APPLICABLE"
            hasPermission(Manifest.permission.CAMERA) -> "GRANTED"
            else -> "NOT_GRANTED"
        }
        val notifStatus = when {
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU -> "NOT_APPLICABLE"
            hasPermission(Manifest.permission.POST_NOTIFICATIONS) -> "GRANTED"
            else -> "NOT_GRANTED"
        }
        val overlayStatus = if (Settings.canDrawOverlays(context)) "GRANTED" else "NOT_GRANTED"
        val phoneControlPermitted = device.isPhoneControlAccessibilityEnabled()
        val phoneControlStatus = if (phoneControlPermitted) "GRANTED" else "NOT_GRANTED"
        val notifListenerStatus = if (device.isNotificationListenerPermitted()) "GRANTED" else "NOT_GRANTED"
        val batteryOptIgnored = device.isBatteryOptimizationIgnored()
        val batteryStatus = when (batteryOptIgnored) {
            null -> "NOT_APPLICABLE"
            true -> "GRANTED"
            false -> "NOT_GRANTED"
        }
        val defaultAssistantStatus = if (device.isDefaultAssistant()) "GRANTED" else "NOT_GRANTED"
        val proximityStatus = if (sensorInterrupt.isAvailable()) "GRANTED" else "NOT_APPLICABLE"
        val speechStatus = if (speech.isAvailable()) "GRANTED" else "NOT_APPLICABLE"

        val items = JSONArray().apply {
            put(permItem("microphone", "Microphone (Voice & Live)", micGranted.toStatus(), "runtime", "Required for Continuous Speech, Gemini Live, and Wake Word"))
            put(permItem("camera", "Camera (Flashlight)", camStatus, "runtime", if (hasFlash) "Needed for Torch toggle" else "No flashlight hardware on device"))
            put(permItem("notifications", "Post Notifications", notifStatus, "runtime", "Displays foreground mic indicator on Android 13+"))
            put(permItem("phoneControlAccessibility", "Phone control (voice assistant)", phoneControlStatus, "settings", "Accessibility → Downloaded apps → turn on Use Phone control & Shortcut"))
            put(permItem("overlay", "Display Over Other Apps", overlayStatus, "settings", "Required for Floating Orb overlay"))
            put(permItem("notificationListener", "Notification Access", notifListenerStatus, "settings", "Required for 'What did I miss?' notification summary"))
            put(permItem("batteryOptimization", "Unrestricted Battery", batteryStatus, "settings", "Helps prevent OS killing background service"))
            put(permItem("defaultAssistant", "Default Digital Assistant", defaultAssistantStatus, "settings", "System assistant role / hardware assist button"))
            put(permItem("proximitySensor", "Proximity Sensor Hardware", proximityStatus, "hardware", if (sensorInterrupt.isAvailable()) "Sensor: ${sensorInterrupt.getSensorName()}" else "No proximity sensor on device"))
            put(permItem("speechRecognition", "Phone Speech Service", speechStatus, "system", if (speech.isAvailable()) "System SpeechRecognizer available" else "No RecognitionService installed"))
        }

        return JSONObject().apply {
            put("items", items)
            put("microphone", micGranted.toStatus())
            put("camera", camStatus)
            put("notifications", notifStatus)
            put("phoneControlAccessibility", phoneControlStatus)
            put("overlay", overlayStatus)
            put("notificationListener", notifListenerStatus)
            put("batteryOptimization", batteryStatus)
            put("defaultAssistant", defaultAssistantStatus)
            put("proximitySensor", proximityStatus)
            put("speechRecognition", speechStatus)
        }.toString()
    }

    @JavascriptInterface
    fun getFullStatusJson(): String {
        val permObj = JSONObject(getPermissionStatusJson())
        val rawKey = configStore.getGeminiApiKey()
        val activeProfile = configStore.getActiveUserProfile()
        return JSONObject().apply {
            put("permissions", permObj)
            put("authenticated", activeProfile != null)
            if (activeProfile != null) put("userProfile", activeProfile) else put("userProfile", JSONObject.NULL)
            put("keyConfigured", rawKey.isNotEmpty())
            put("keyValidated", configStore.isGeminiKeyValidated())
            put("maskedKey", configStore.getMaskedGeminiApiKey())
            put("backendMode", if (configStore.isDirectGeminiMode()) "direct" else "custom")
            put("backendUrl", if (configStore.isDirectGeminiMode()) "direct" else configStore.getBackendUrl())
            put("voiceLanguage", configStore.getVoiceLanguagePreference())
            put("continuousSpeechEnabled", configStore.isContinuousSpeechEnabled())
            put("backgroundRunning", ZorvexForegroundService.isRunning)
            put("backgroundStatusText", ZorvexForegroundService.lastStatusText)
            put("wakeWordEnabled", configStore.isWakeWordEnabled() && ZorvexForegroundService.isWakeWordActive)
            put("wakeWordActive", ZorvexForegroundService.isWakeWordActive)
            put("floatingOrbRunning", FloatingOrbService.isRunning && Settings.canDrawOverlays(context))
            put("overlayPermitted", Settings.canDrawOverlays(context))
            put("phoneControlPermitted", device.isPhoneControlAccessibilityEnabled())
            put("phoneControlConnected", ZorvexPhoneControlAccessibilityService.instance != null)
            put("phoneControlActive", device.isPhoneControlAccessibilityEnabled() && ZorvexPhoneControlAccessibilityService.instance != null)
            put("notificationListenerPermitted", device.isNotificationListenerPermitted())
            put("notificationListenerConnected", ZorvexNotificationListenerService.instance != null)
            put("waveInterruptAvailable", sensorInterrupt.isAvailable())
            put("waveInterruptEnabled", sensorInterrupt.isEnabled())
            put("waveSensorName", sensorInterrupt.getSensorName())
            put("talkOverEnabled", configStore.isTalkOverEnabled())
            put("localCommandsEnabled", configStore.isLocalCommandsEnabled())
            put("phoneSpeechAvailable", speech.isAvailable())
            put("phoneSpeechEnabled", configStore.isPhoneSpeechEnabled() && speech.isAvailable())
            put("phoneSpeechListening", speech.isListeningNow)
            put("defaultAssistantActive", device.isDefaultAssistant())
            put("learningEnabled", configStore.isLearningEnabled())
            put("learnedNotes", JSONArray(configStore.getLearnedPreferences()))
        }.toString()
    }

    @JavascriptInterface
    fun requestPermission(permissionKey: String): String {
        return when (permissionKey) {
            "microphone" -> {
                if (hasPermission(Manifest.permission.RECORD_AUDIO)) {
                    pushStatusToWeb()
                    jsonOutcome(true, "Microphone permission is already granted.")
                } else {
                    requestPermissionsForFeature(arrayOf(Manifest.permission.RECORD_AUDIO)) { pushStatusToWeb() }
                    jsonOutcome(false, "Requesting Microphone permission…")
                }
            }
            "camera" -> {
                if (!device.hasFlashHardware()) {
                    jsonOutcome(false, "Camera flash hardware is not applicable on this device.")
                } else if (hasPermission(Manifest.permission.CAMERA)) {
                    pushStatusToWeb()
                    jsonOutcome(true, "Camera permission is already granted.")
                } else {
                    requestPermissionsForFeature(arrayOf(Manifest.permission.CAMERA)) { pushStatusToWeb() }
                    jsonOutcome(false, "Requesting Camera permission…")
                }
            }
            "notifications" -> {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                    jsonOutcome(true, "Runtime notification permission is not required on this Android version.")
                } else if (hasPermission(Manifest.permission.POST_NOTIFICATIONS)) {
                    pushStatusToWeb()
                    jsonOutcome(true, "Notification permission is already granted.")
                } else {
                    requestPermissionsForFeature(arrayOf(Manifest.permission.POST_NOTIFICATIONS)) { pushStatusToWeb() }
                    jsonOutcome(false, "Requesting Notification permission…")
                }
            }
            "overlay" -> {
                device.openOverlaySettings()
                jsonOutcome(false, "Opening Display Over Other Apps settings…")
            }
            "phoneControlAccessibility" -> {
                device.openAccessibilitySettings()
                jsonOutcome(false, "Opening Accessibility → Downloaded apps → Phone control (voice assistant)…")
            }
            "notificationListener" -> {
                device.openNotificationListenerSettings()
                jsonOutcome(false, "Opening Android Notification Access settings…")
            }
            "batteryOptimization" -> {
                device.openBackgroundSettings()
                jsonOutcome(false, "Opening Android Battery Optimization settings…")
            }
            "defaultAssistant" -> {
                device.openAssistantSettings()
                jsonOutcome(false, "Opening Android Default Assistant settings…")
            }
            else -> jsonOutcome(false, "Unknown permission key: $permissionKey")
        }
    }

    @JavascriptInterface
    fun openAssistantSettings(): Boolean = device.openAssistantSettings()

    @JavascriptInterface
    fun openAppPermissions() = device.openAppPermissions()

    @JavascriptInterface
    fun openBackgroundSettings() = device.openBackgroundSettings()

    fun pushStatusToWeb() {
        val escaped = JSONObject.quote(getFullStatusJson())
        dispatchToWeb("window.onAndroidStatusChanged && window.onAndroidStatusChanged($escaped);")
    }

    private fun hasPermission(permission: String): Boolean {
        return ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
    }

    private fun buildMicAndNotifPermissions(): Array<String> {
        val list = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !hasPermission(Manifest.permission.POST_NOTIFICATIONS)) {
            list.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        return list.toTypedArray()
    }

    private fun Boolean.toStatus(): String = if (this) "GRANTED" else "NOT_GRANTED"

    private fun permItem(key: String, label: String, status: String, source: String, detail: String): JSONObject {
        return JSONObject().apply {
            put("key", key)
            put("label", label)
            put("status", status)
            put("source", source)
            put("detail", detail)
        }
    }

    private fun jsonOutcome(ok: Boolean, message: String): String {
        return JSONObject().apply {
            put("ok", ok)
            put("message", message)
        }.toString()
    }
}
