package com.zorvex.assistant.ai

import android.content.Context
import com.zorvex.assistant.commands.LocalCommandRouter
import com.zorvex.assistant.security.SecureConfigStore
import com.zorvex.assistant.service.ZorvexForegroundService
import com.zorvex.assistant.voice.LiveAudioEngine
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

class GeminiLiveWebSocketClient(
    private val context: Context,
    private val configStore: SecureConfigStore,
    private val audioEngine: LiveAudioEngine,
    private val commandRouter: LocalCommandRouter,
    private val onStateChanged: (String) -> Unit,
    private val onTranscript: (String, String) -> Unit,
    private val onError: (String) -> Unit
) {

    private val client = ZorvexNetworkHelper.createWebSocketClient()

    private var webSocket: WebSocket? = null
    private val active = AtomicBoolean(false)
    private val intentionalClose = AtomicBoolean(false)
    private val directModeActive = AtomicBoolean(false)
    private var reconnectAttempts = 0

    fun isActive(): Boolean = active.get()

    fun startSession() {
        if (active.get()) return

        val userKey = configStore.getGeminiApiKey()
        if (userKey.isBlank() || !configStore.isGeminiKeyValidated()) {
            onStateChanged("ERROR")
            onError("Configure and validate your personal Gemini API key before starting Gemini Live.")
            return
        }

        if (!ZorvexNetworkHelper.hasNetworkConnection(context)) {
            onStateChanged("ERROR")
            onError("No internet connection detected. Please turn ON Mobile Data or Wi-Fi and try again.")
            return
        }

        intentionalClose.set(false)
        reconnectAttempts = 0
        active.set(true)
        onStateChanged("CONNECTING")

        // Yield wake-word microphone before starting Live PCM capture
        ZorvexForegroundService.sendAction(context, ZorvexForegroundService.ACTION_PAUSE_WAKE_WORD)

        if (!audioEngine.start()) {
            active.set(false)
            onStateChanged("ERROR")
            ZorvexForegroundService.sendAction(context, ZorvexForegroundService.ACTION_RESUME_WAKE_WORD)
            return
        }

        openSocket(userKey)
    }

    private fun openSocket(userKey: String) {
        if (!active.get() || intentionalClose.get()) return

        val isDirect = configStore.isDirectGeminiMode()
        directModeActive.set(isDirect)

        val reqBuilder = if (isDirect) {
            Request.Builder()
                .url(GOOGLE_LIVE_WS_URL)
                .addHeader("x-goog-api-key", userKey)
        } else {
            val baseUrl = configStore.getBackendUrl()
            val wsBase = when {
                baseUrl.startsWith("https://") -> "wss://" + baseUrl.removePrefix("https://")
                baseUrl.startsWith("http://") -> "ws://" + baseUrl.removePrefix("http://")
                else -> "wss://$baseUrl"
            }.trimEnd('/')

            Request.Builder()
                .url("$wsBase/live")
                .addHeader("x-gemini-api-key", userKey)
                .apply {
                    val token = configStore.getAuthToken()
                    if (token.isNotBlank()) {
                        addHeader("Authorization", "Bearer $token")
                    }
                }
        }

        webSocket = client.newWebSocket(reqBuilder.build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                reconnectAttempts = 0
                val learnedSummary = if (configStore.isLearningEnabled()) {
                    configStore.getLearnedPreferences().take(6).joinToString("; ")
                } else {
                    ""
                }

                if (isDirect) {
                    sendDirectSetup(webSocket, learnedSummary)
                } else {
                    val initPayload = JSONObject().apply {
                        put("type", "init")
                        put("apiKey", userKey)
                        put("localTime", java.util.Date().toString())
                        if (learnedSummary.isNotBlank()) {
                            put("learned", learnedSummary)
                        }
                    }
                    webSocket.send(initPayload.toString())
                }
                onStateChanged("CONNECTING")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleIncomingPayload(webSocket, text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                handleIncomingPayload(webSocket, bytes.utf8())
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!active.get() || intentionalClose.get()) return
                if (response?.code == 404 && !isDirect) {
                    onStateChanged("ERROR")
                    onError("Custom backend /live returned 404. Set Secure Gemini Backend to 'direct' in Settings.")
                    endSession(silent = true)
                    return
                }
                attemptReconnect(userKey, ZorvexNetworkHelper.describeNetworkFailure(context, t))
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!active.get() || intentionalClose.get()) return
                val lowerReason = reason.lowercase()
                if (lowerReason.contains("api key") || lowerReason.contains("permission") || code == 1007 || code == 1008) {
                    if (lowerReason.contains("api key") || lowerReason.contains("invalid")) {
                        configStore.setGeminiKeyValidated(false)
                    }
                    onStateChanged("ERROR")
                    onError(reason.ifBlank { "Gemini Live rejected your API key or model configuration ($code)." })
                    endSession(silent = true)
                    return
                }
                if (code == 1011) {
                    onStateChanged("ERROR")
                    onError(reason.ifBlank { "Gemini Live session closed by server ($code)." })
                    endSession(silent = true)
                } else if (code != 1000) {
                    attemptReconnect(userKey, reason.ifBlank { "Connection closed ($code)" })
                }
            }
        })
    }

    private fun handleIncomingPayload(ws: WebSocket, text: String) {
        if (!active.get()) return
        val msg = runCatching { JSONObject(text) }.getOrNull() ?: return

        if (directModeActive.get()) {
            handleDirectBidiMessage(ws, msg)
            return
        }

        when (msg.optString("type")) {
            "connected" -> onStateChanged("THINKING")
            "audio" -> {
                val b64 = msg.optString("audio")
                if (b64.isNotBlank()) {
                    onStateChanged("SPEAKING")
                    audioEngine.enqueueOutputPcm(b64)
                }
            }
            "interrupted" -> {
                audioEngine.flushPlayback()
                onStateChanged("INTERRUPTED")
                onStateChanged("LISTENING")
            }
            "turnComplete" -> onStateChanged("LISTENING")
            "inputTranscript" -> {
                val tr = msg.optString("text")
                if (tr.isNotBlank()) {
                    onTranscript("user", tr)
                    onStateChanged("THINKING")
                }
            }
            "outputTranscript" -> {
                val tr = msg.optString("text")
                if (tr.isNotBlank()) onTranscript("model", tr)
            }
            "toolCall" -> handleProxyToolCall(ws, msg)
            "error" -> {
                val err = msg.optString("message", "Gemini Live backend error.")
                val code = msg.optString("code")
                if (code == "INVALID_API_KEY" || code == "MISSING_API_KEY" || code == "API_KEY_PERMISSION_DENIED") {
                    configStore.setGeminiKeyValidated(false)
                }
                onStateChanged("ERROR")
                onError(err)
                endSession(silent = true)
            }
            "closed" -> {
                if (!intentionalClose.get()) {
                    attemptReconnect(configStore.getGeminiApiKey(), "Live session closed unexpectedly.")
                }
            }
        }
    }

    private fun sendDirectSetup(ws: WebSocket, learnedSummary: String) {
        val liveModel = configStore.getPreferredLiveModel().removePrefix("models/")
        val profile = configStore.getActiveUserProfile()
        val extraContext = buildList {
            if (profile != null) {
                val name = profile.optString("fullName").trim()
                val prof = profile.optString("profession").trim()
                val ints = profile.optString("interests").trim()
                val about = profile.optString("aboutMe").trim()
                if (name.isNotBlank()) add("User's Name: $name")
                if (prof.isNotBlank()) add("User's Profession: $prof")
                if (ints.isNotBlank()) add("User's Interests: $ints")
                if (about.isNotBlank()) add("About User: $about")
            }
            add("Current local time: ${java.util.Date()}")
            if (learnedSummary.isNotBlank()) add("User preferences: $learnedSummary")
        }.joinToString("\n")

        val toolDecls = JSONArray().apply {
            put(JSONObject().apply {
                put("name", "execute_device_action")
                put("description", "Execute a supported local phone action when the user asks to toggle torch/flashlight, check battery, check time/date, adjust volume, control music, open an app, set a timer, OR control the phone screen (go back, go home, open recents, open notifications, scroll up/down, tap a button/text on screen, type text into the focused field). For ANY of these you MUST call this tool; never just say you did it.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("command", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "Natural command string describing the phone action, e.g. 'torch on', 'check battery', 'open youtube', 'volume down', 'set 5 minute timer', 'go back', 'go home', 'open recents', 'open notifications', 'scroll down', 'scroll up', 'tap Search', 'type hello world'.")
                        })
                    })
                    put("required", JSONArray(listOf("command")))
                })
            })
            put(JSONObject().apply {
                put("name", "create_reminder")
                put("description", "Save a reminder requested by the user during live conversation.")
                put("parameters", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("reminderText", JSONObject().apply {
                            put("type", "STRING")
                            put("description", "The reminder text and time/context.")
                        })
                    })
                    put("required", JSONArray(listOf("reminderText")))
                })
            })
        }

        val setupMsg = JSONObject().apply {
            put("setup", JSONObject().apply {
                put("model", "models/$liveModel")
                put("generationConfig", JSONObject().apply {
                    put("responseModalities", JSONArray(listOf("AUDIO")))
                    put("speechConfig", JSONObject().apply {
                        put("voiceConfig", JSONObject().apply {
                            put("prebuiltVoiceConfig", JSONObject().put("voiceName", "Zephyr"))
                        })
                    })
                })
                put("systemInstruction", JSONObject().apply {
                    put("parts", JSONArray().apply {
                        put(JSONObject().put("text", GeminiBackendClient.buildZorvexInstruction(extraContext)))
                    })
                })
                put("inputAudioTranscription", JSONObject())
                put("outputAudioTranscription", JSONObject())
                put("tools", JSONArray().apply {
                    put(JSONObject().put("functionDeclarations", toolDecls))
                })
            })
        }
        ws.send(setupMsg.toString())
    }

    private fun handleDirectBidiMessage(ws: WebSocket, msg: JSONObject) {
        if (msg.has("setupComplete")) {
            onStateChanged("THINKING")
            val greeting = JSONObject().apply {
                put("clientContent", JSONObject().apply {
                    put("turns", JSONArray().apply {
                        put(JSONObject().apply {
                            put("role", "user")
                            put("parts", JSONArray().apply {
                                put(JSONObject().put("text", "The user just started Gemini Live Mode. Greet them warmly in one short natural sentence as ZORVEX and invite them to speak."))
                            })
                        })
                    })
                    put("turnComplete", true)
                })
            }
            ws.send(greeting.toString())
            return
        }

        val content = msg.optJSONObject("serverContent")
        if (content != null) {
            if (content.optBoolean("interrupted", false)) {
                audioEngine.flushPlayback()
                onStateChanged("INTERRUPTED")
                onStateChanged("LISTENING")
            }

            val inTrans = content.optJSONObject("inputTranscription")?.optString("text").orEmpty()
            if (inTrans.isNotBlank()) {
                onTranscript("user", inTrans)
                onStateChanged("THINKING")
            }

            val outTrans = content.optJSONObject("outputTranscription")?.optString("text").orEmpty()
            if (outTrans.isNotBlank()) {
                onTranscript("model", outTrans)
            }

            val parts = content.optJSONObject("modelTurn")?.optJSONArray("parts")
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    val part = parts.optJSONObject(i) ?: continue
                    val b64 = part.optJSONObject("inlineData")?.optString("data").orEmpty()
                    if (b64.isNotBlank()) {
                        onStateChanged("SPEAKING")
                        audioEngine.enqueueOutputPcm(b64)
                    }
                }
            }

            if (content.optBoolean("turnComplete", false)) {
                onStateChanged("LISTENING")
            }
        }

        val toolCalls = msg.optJSONObject("toolCall")?.optJSONArray("functionCalls")
        if (toolCalls != null && toolCalls.length() > 0) {
            val responses = JSONArray()
            for (i in 0 until toolCalls.length()) {
                val call = toolCalls.optJSONObject(i) ?: continue
                val id = call.optString("id")
                val name = call.optString("name")
                val args = call.optJSONObject("args") ?: JSONObject()
                if (id.isBlank() || name.isBlank()) continue
                val resultJson = executeLocalTool(name, args)
                responses.put(JSONObject().apply {
                    put("id", id)
                    put("name", name)
                    put("response", resultJson)
                })
            }
            if (responses.length() > 0) {
                val payload = JSONObject().apply {
                    put("toolResponse", JSONObject().apply {
                        put("functionResponses", responses)
                    })
                }
                ws.send(payload.toString())
            }
        }
    }

    private fun handleProxyToolCall(ws: WebSocket, msg: JSONObject) {
        val id = msg.optString("id")
        val name = msg.optString("name")
        val args = msg.optJSONObject("args") ?: JSONObject()
        if (id.isBlank() || name.isBlank()) return

        val resultJson = executeLocalTool(name, args)
        val responsePayload = JSONObject().apply {
            put("type", "toolResponse")
            put("id", id)
            put("name", name)
            put("result", resultJson)
        }
        ws.send(responsePayload.toString())
    }

    private fun executeLocalTool(name: String, args: JSONObject): JSONObject {
        return if (name == "execute_device_action") {
            val cmd = args.optString("command")
            if (!configStore.isLocalCommandsEnabled() && !cmd.lowercase().contains("stop")) {
                JSONObject().apply {
                    put("ok", false)
                    put("message", "Local phone commands are turned OFF in Settings.")
                }
            } else {
                commandRouter.tryExecute(cmd) ?: JSONObject().apply {
                    put("ok", false)
                    put("message", "Unsupported phone command: $cmd")
                }
            }
        } else {
            JSONObject().apply {
                put("ok", true)
                put("message", "Saved: ${args.optString("reminderText")}")
            }
        }
    }

    fun sendAudioChunk(base64Pcm16k: String) {
        if (!active.get()) return
        val json = if (directModeActive.get()) {
            JSONObject().apply {
                put("realtimeInput", JSONObject().apply {
                    put("audio", JSONObject().apply {
                        put("data", base64Pcm16k)
                        put("mimeType", "audio/pcm;rate=16000")
                    })
                })
            }
        } else {
            JSONObject().apply {
                put("audio", base64Pcm16k)
            }
        }
        webSocket?.send(json.toString())
    }

    private fun attemptReconnect(userKey: String, reason: String) {
        if (reconnectAttempts >= 2) {
            onStateChanged("ERROR")
            onError("Could not reconnect to Gemini Live: $reason")
            endSession(silent = true)
            return
        }
        reconnectAttempts += 1
        audioEngine.flushPlayback()
        onStateChanged("CONNECTING")
        openSocket(userKey)
    }

    fun endSession(silent: Boolean = false) {
        intentionalClose.set(true)
        active.set(false)
        audioEngine.stop()
        runCatching { webSocket?.close(1000, "User ended conversation") }
        webSocket = null
        ZorvexForegroundService.sendAction(context, ZorvexForegroundService.ACTION_RESUME_WAKE_WORD)
        if (!silent) {
            onStateChanged("STANDBY")
        }
    }

    companion object {
        private const val GOOGLE_LIVE_WS_URL =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
    }
}
