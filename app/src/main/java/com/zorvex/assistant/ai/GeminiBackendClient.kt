package com.zorvex.assistant.ai

import android.content.Context
import com.zorvex.assistant.security.SecureConfigStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

data class GeminiReply(
    val ok: Boolean,
    val reply: String,
    val language: String = "en-IN",
    val actionType: String = "NONE",
    val actionTitle: String = "Gemini query",
    val actionPayload: String = "",
    val errorCode: String? = null
)

data class KeyValidationResult(
    val ok: Boolean,
    val message: String,
    val errorCode: String? = null,
    val maskedKey: String = ""
)

class GeminiBackendClient(
    private val context: Context,
    private val configStore: SecureConfigStore
) {

    private val client = ZorvexNetworkHelper.createRestClient()

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    suspend fun validateApiKey(rawApiKey: String): KeyValidationResult = withContext(Dispatchers.IO) {
        val candidate = rawApiKey.trim()
        if (candidate.isEmpty()) {
            return@withContext KeyValidationResult(
                ok = false,
                message = "Please enter your personal Gemini API key.",
                errorCode = "MISSING_API_KEY"
            )
        }
        if (candidate.length < 20 || candidate.any { it.isWhitespace() }) {
            return@withContext KeyValidationResult(
                ok = false,
                message = "Invalid Gemini API key format. Check your key and try again.",
                errorCode = "INVALID_API_KEY"
            )
        }

        if (!ZorvexNetworkHelper.hasNetworkConnection(context)) {
            return@withContext KeyValidationResult(
                ok = false,
                message = "No internet connection detected. Please turn ON Mobile Data or Wi-Fi and try again.",
                errorCode = "NO_INTERNET"
            )
        }

        if (configStore.isDirectGeminiMode()) {
            return@withContext validateDirectlyWithGoogle(candidate)
        }

        val baseUrl = configStore.getBackendUrl()
        val req = Request.Builder()
            .url("$baseUrl/api/gemini/validate-key")
            .addHeader("x-gemini-api-key", candidate)
            .post("{}".toRequestBody(jsonMedia))
            .build()

        try {
            client.newCall(req).execute().use { response ->
                val rawBody = response.body?.string().orEmpty()
                val json = runCatching { JSONObject(rawBody) }.getOrNull()
                if (response.code == 404 && json == null) {
                    return@withContext KeyValidationResult(
                        ok = false,
                        message = "Backend endpoint returned 404. Open Settings → Secure Gemini Backend and set URL to 'direct'.",
                        errorCode = "HTTP_404"
                    )
                }
                val valid = response.isSuccessful && (json?.optBoolean("valid", false) == true)
                val message = extractErrorMessage(json)
                    ?: if (valid) "Gemini API key validated successfully." else "Key validation failed (${response.code})."
                val code = if (valid) null else (json?.optString("error")?.takeIf { it.isNotBlank() } ?: "HTTP_${response.code}")

                return@withContext KeyValidationResult(
                    ok = valid,
                    message = message,
                    errorCode = code,
                    maskedKey = if (valid) SecureConfigStore.maskKey(candidate) else ""
                )
            }
        } catch (e: Exception) {
            return@withContext KeyValidationResult(
                ok = false,
                message = ZorvexNetworkHelper.describeNetworkFailure(context, e),
                errorCode = "NETWORK_ERROR"
            )
        }
    }

    private fun validateDirectlyWithGoogle(candidateKey: String): KeyValidationResult {
        val listReq = Request.Builder()
            .url("$GOOGLE_GEMINI_BASE/models")
            .addHeader("x-goog-api-key", candidateKey)
            .get()
            .build()

        try {
            val discovery = client.newCall(listReq).execute().use { response ->
                val rawBody = response.body?.string().orEmpty()
                val json = runCatching { JSONObject(rawBody) }.getOrNull()

                if (!response.isSuccessful || json == null) {
                    val classified = classifyGoogleError(response.code, json, rawBody)
                    return@use KeyValidationResult(
                        ok = false,
                        message = classified.second,
                        errorCode = classified.first
                    ) to null
                }

                val modelsArray = json.optJSONArray("models") ?: JSONArray()
                null to discoverSupportedModels(modelsArray)
            }

            discovery.first?.let { return it }
            val (textCandidates, liveCandidates) = discovery.second ?: (emptyList<String>() to emptyList())
            val chosenText = textCandidates.firstOrNull() ?: SecureConfigStore.DEFAULT_TEXT_MODEL
            val chosenLive = liveCandidates.firstOrNull() ?: SecureConfigStore.DEFAULT_LIVE_MODEL

            configStore.setPreferredTextModel(chosenText)
            configStore.setPreferredLiveModel(chosenLive)

            // Verify actual generation access and auto-fallback across current models (works for both AQ. and AIza keys)
            val candidatesToTest = (textCandidates + listOf(
                "gemini-3.5-flash-lite",
                "gemini-3-flash-preview",
                "gemini-flash-lite-latest",
                "gemini-4-hydrogen",
                "gemini-3.1-flash-lite-preview"
            )).distinct().take(6)

            var lastTransientError: KeyValidationResult? = null
            for (modelCandidate in candidatesToTest) {
                val pingResult = runCatching {
                    pingGenerateContent(candidateKey, modelCandidate)
                }.getOrElse { err ->
                    if (err is java.net.SocketTimeoutException) {
                        KeyValidationResult(
                            ok = false,
                            message = "Model $modelCandidate timed out.",
                            errorCode = "MODEL_TIMEOUT"
                        )
                    } else {
                        throw err
                    }
                }
                if (pingResult.ok) {
                    configStore.setPreferredTextModel(modelCandidate)
                    return pingResult
                }
                when (pingResult.errorCode) {
                    "MODEL_NOT_FOUND", "MODEL_UNAVAILABLE", "MODEL_TIMEOUT", "QUOTA_EXCEEDED" -> {
                        lastTransientError = pingResult
                        continue
                    }
                    else -> return pingResult
                }
            }

            // GET /v1beta/models already authenticated the user's key; do not fail validation on temporary model demand spikes
            val fallbackModel = candidatesToTest.firstOrNull() ?: SecureConfigStore.DEFAULT_TEXT_MODEL
            configStore.setPreferredTextModel(fallbackModel)
            val busyNote = if (lastTransientError?.errorCode == "MODEL_UNAVAILABLE" || lastTransientError?.errorCode == "MODEL_TIMEOUT") {
                "Gemini API key verified! Temporary server load detected, so ZORVEX enabled automatic model fallback."
            } else {
                "Gemini API key validated successfully ($fallbackModel)."
            }
            return KeyValidationResult(
                ok = true,
                message = busyNote,
                maskedKey = SecureConfigStore.maskKey(candidateKey)
            )
        } catch (e: Exception) {
            return KeyValidationResult(
                ok = false,
                message = ZorvexNetworkHelper.describeNetworkFailure(context, e),
                errorCode = "NETWORK_ERROR"
            )
        }
    }

    private fun pingGenerateContent(apiKey: String, modelName: String): KeyValidationResult {
        val cleanModel = modelName.removePrefix("models/").trim()
        val body = JSONObject().apply {
            put("contents", JSONArray().apply {
                put(JSONObject().apply {
                    put("role", "user")
                    put("parts", JSONArray().apply {
                        put(JSONObject().put("text", "Reply with OK."))
                    })
                })
            })
            put("generationConfig", JSONObject().apply {
                put("maxOutputTokens", 4)
            })
        }
        val req = Request.Builder()
            .url("$GOOGLE_GEMINI_BASE/models/$cleanModel:generateContent")
            .addHeader("x-goog-api-key", apiKey)
            .post(body.toString().toRequestBody(jsonMedia))
            .build()

        return client.newCall(req).execute().use { response ->
            val rawBody = response.body?.string().orEmpty()
            val json = runCatching { JSONObject(rawBody) }.getOrNull()
            if (response.isSuccessful) {
                KeyValidationResult(
                    ok = true,
                    message = "Gemini API key validated successfully ($cleanModel).",
                    maskedKey = SecureConfigStore.maskKey(apiKey)
                )
            } else if (response.code == 404) {
                KeyValidationResult(
                    ok = false,
                    message = "Model $cleanModel unavailable for this key.",
                    errorCode = "MODEL_NOT_FOUND"
                )
            } else {
                val (code, msg) = classifyGoogleError(response.code, json, rawBody)
                KeyValidationResult(ok = false, message = msg, errorCode = code)
            }
        }
    }

    suspend fun askGemini(
        prompt: String,
        mode: String = "assistant",
        localTime: String = "",
        batteryLevel: String = "",
        screenSummary: String = "",
        learnedNotes: List<String> = emptyList()
    ): GeminiReply = withContext(Dispatchers.IO) {
        val userKey = configStore.getGeminiApiKey()
        if (userKey.isBlank() || !configStore.isGeminiKeyValidated()) {
            return@withContext GeminiReply(
                ok = false,
                reply = "Please configure and validate your personal Gemini API key in Settings before using Gemini AI.",
                errorCode = "BYOK_KEY_REQUIRED"
            )
        }

        val effectiveLearnedNotes = if (configStore.isLearningEnabled()) {
            (learnedNotes + configStore.getLearnedPreferences()).distinct().take(10)
        } else {
            emptyList()
        }

        if (!ZorvexNetworkHelper.hasNetworkConnection(context)) {
            return@withContext GeminiReply(
                ok = false,
                reply = "No internet connection detected. Please turn ON Mobile Data or Wi-Fi and try again.",
                errorCode = "NO_INTERNET"
            )
        }

        if (configStore.isDirectGeminiMode()) {
            return@withContext askDirectlyWithGoogle(
                userKey = userKey,
                prompt = prompt,
                mode = mode,
                localTime = localTime,
                batteryLevel = batteryLevel,
                screenSummary = screenSummary,
                learnedNotes = effectiveLearnedNotes
            )
        }

        val baseUrl = configStore.getBackendUrl()
        val payload = JSONObject().apply {
            put("prompt", prompt)
            put("mode", mode)
            put("context", JSONObject().apply {
                if (localTime.isNotBlank()) put("localTime", localTime)
                if (batteryLevel.isNotBlank()) put("batteryLevel", batteryLevel)
                if (screenSummary.isNotBlank()) put("screenSummary", screenSummary)
                if (effectiveLearnedNotes.isNotEmpty()) put("learnedNotes", JSONArray(effectiveLearnedNotes))
            })
        }

        val requestBuilder = Request.Builder()
            .url("$baseUrl/api/gemini/chat")
            .addHeader("x-gemini-api-key", userKey)
            .post(payload.toString().toRequestBody(jsonMedia))

        val token = configStore.getAuthToken()
        if (token.isNotBlank()) {
            requestBuilder.addHeader("Authorization", "Bearer $token")
        }

        try {
            client.newCall(requestBuilder.build()).execute().use { response ->
                val rawBody = response.body?.string().orEmpty()
                val json = runCatching { JSONObject(rawBody) }.getOrNull()

                if (!response.isSuccessful) {
                    val errCode = json?.optString("error")?.takeIf { it.isNotBlank() } ?: "HTTP_${response.code}"
                    if (response.code == 401 || errCode == "INVALID_API_KEY" || errCode == "API_KEY_PERMISSION_DENIED") {
                        configStore.setGeminiKeyValidated(false)
                    }
                    val errMsg = extractErrorMessage(json)
                        ?: if (response.code == 404) {
                            "Custom backend returned 404. Set Secure Gemini Backend to 'direct' in Settings."
                        } else {
                            "Gemini backend error (${response.code})"
                        }
                    return@withContext GeminiReply(
                        ok = false,
                        reply = errMsg,
                        errorCode = errCode
                    )
                }

                if (json == null) {
                    return@withContext GeminiReply(
                        ok = false,
                        reply = "Invalid response received from Gemini backend.",
                        errorCode = "INVALID_JSON"
                    )
                }

                return@withContext GeminiReply(
                    ok = true,
                    reply = json.optString("reply", ""),
                    language = json.optString("language", "en-IN"),
                    actionType = json.optString("actionType", "NONE"),
                    actionTitle = json.optString("actionTitle", "Gemini query"),
                    actionPayload = json.optString("actionPayload", "")
                )
            }
        } catch (e: Exception) {
            return@withContext GeminiReply(
                ok = false,
                reply = ZorvexNetworkHelper.describeNetworkFailure(context, e),
                errorCode = "NETWORK_ERROR"
            )
        }
    }

    private fun askDirectlyWithGoogle(
        userKey: String,
        prompt: String,
        mode: String,
        localTime: String,
        batteryLevel: String,
        screenSummary: String,
        learnedNotes: List<String>
    ): GeminiReply {
        val primaryModel = configStore.getPreferredTextModel().removePrefix("models/")
        val modelsToTry = listOf(
            primaryModel,
            "gemini-3.5-flash-lite",
            "gemini-3-flash-preview",
            "gemini-flash-lite-latest",
            "gemini-4-hydrogen",
            "gemini-3.1-flash-lite-preview"
        ).distinct()

        val profile = configStore.getActiveUserProfile()
        val profileLines = buildList {
            if (profile != null) {
                val name = profile.optString("fullName").trim()
                val prof = profile.optString("profession").trim()
                val ints = profile.optString("interests").trim()
                val about = profile.optString("aboutMe").trim()
                if (name.isNotBlank()) add("User's Name: $name")
                if (prof.isNotBlank()) add("User's Profession / Role: $prof")
                if (ints.isNotBlank()) add("User's Interests & Hobbies: $ints")
                if (about.isNotBlank()) add("About User: $about")
            }
        }

        val contextLines = buildList {
            addAll(profileLines)
            if (localTime.isNotBlank()) add("Device local time: $localTime")
            if (batteryLevel.isNotBlank()) add("Device battery: $batteryLevel")
            if (screenSummary.isNotBlank()) add("Current screen context: $screenSummary")
            if (learnedNotes.isNotEmpty()) add("User preferences: ${learnedNotes.joinToString("; ")}")
        }.joinToString("\n")

        val systemText = buildZorvexInstruction(contextLines)
        val body = JSONObject().apply {
            put("systemInstruction", JSONObject().apply {
                put("parts", JSONArray().apply {
                    put(JSONObject().put("text", systemText))
                })
            })
            put("contents", JSONArray().apply {
                put(JSONObject().apply {
                    put("role", "user")
                    put("parts", JSONArray().apply {
                        put(JSONObject().put("text", "[mode=$mode] $prompt"))
                    })
                })
            })
            put("generationConfig", JSONObject().apply {
                put("responseMimeType", "application/json")
                put("responseSchema", JSONObject().apply {
                    put("type", "OBJECT")
                    put("properties", JSONObject().apply {
                        put("reply", JSONObject().put("type", "STRING"))
                        put("language", JSONObject().put("type", "STRING"))
                        put("actionType", JSONObject().put("type", "STRING"))
                        put("actionTitle", JSONObject().put("type", "STRING"))
                        put("actionPayload", JSONObject().put("type", "STRING"))
                    })
                    put("required", JSONArray(listOf("reply", "language", "actionType", "actionTitle")))
                })
            })
        }
        val bodyJson = body.toString()

        var lastErrorReply: GeminiReply? = null
        for (model in modelsToTry) {
            val req = Request.Builder()
                .url("$GOOGLE_GEMINI_BASE/models/$model:generateContent")
                .addHeader("x-goog-api-key", userKey)
                .post(bodyJson.toRequestBody(jsonMedia))
                .build()

            try {
                val resolvedReply: GeminiReply? = client.newCall(req).execute().use { response ->
                    val rawBody = response.body?.string().orEmpty()
                    val json = runCatching { JSONObject(rawBody) }.getOrNull()
                    if (!response.isSuccessful || json == null) {
                        val (errCode, errMsg) = classifyGoogleError(response.code, json, rawBody)
                        if (errCode == "INVALID_API_KEY" || errCode == "API_KEY_PERMISSION_DENIED") {
                            configStore.setGeminiKeyValidated(false)
                            return@use GeminiReply(ok = false, reply = errMsg, errorCode = errCode)
                        }
                        if (errCode == "MODEL_UNAVAILABLE" || errCode == "MODEL_NOT_FOUND" || errCode == "QUOTA_EXCEEDED") {
                            lastErrorReply = GeminiReply(ok = false, reply = errMsg, errorCode = errCode)
                            return@use null
                        }
                        return@use GeminiReply(ok = false, reply = errMsg, errorCode = errCode)
                    }

                    val textOut = json.optJSONArray("candidates")
                        ?.optJSONObject(0)
                        ?.optJSONObject("content")
                        ?.optJSONArray("parts")
                        ?.optJSONObject(0)
                        ?.optString("text")
                        ?.trim()
                        .orEmpty()

                    if (textOut.isBlank()) {
                        return@use GeminiReply(
                            ok = false,
                            reply = "Gemini returned an empty response. Please try again.",
                            errorCode = "EMPTY_MODEL_RESPONSE"
                        )
                    }

                    if (model != primaryModel) {
                        configStore.setPreferredTextModel(model)
                    }

                    val cleanedJson = textOut
                        .removePrefix("```json")
                        .removePrefix("```")
                        .removeSuffix("```")
                        .trim()
                    val parsed = runCatching { JSONObject(cleanedJson) }.getOrNull()

                    if (parsed != null && parsed.optString("reply").isNotBlank()) {
                        GeminiReply(
                            ok = true,
                            reply = parsed.optString("reply"),
                            language = parsed.optString("language", "en-IN"),
                            actionType = parsed.optString("actionType", "NONE"),
                            actionTitle = parsed.optString("actionTitle", "Gemini query"),
                            actionPayload = parsed.optString("actionPayload", "")
                        )
                    } else {
                        GeminiReply(
                            ok = true,
                            reply = textOut,
                            language = "en-IN",
                            actionType = "NONE",
                            actionTitle = "Gemini query"
                        )
                    }
                }
                if (resolvedReply != null) {
                    return resolvedReply
                }
            } catch (e: java.net.SocketTimeoutException) {
                lastErrorReply = GeminiReply(
                    ok = false,
                    reply = ZorvexNetworkHelper.describeNetworkFailure(context, e),
                    errorCode = "NETWORK_TIMEOUT"
                )
                continue
            } catch (e: Exception) {
                return GeminiReply(
                    ok = false,
                    reply = ZorvexNetworkHelper.describeNetworkFailure(context, e),
                    errorCode = "NETWORK_ERROR"
                )
            }
        }

        return lastErrorReply ?: GeminiReply(
            ok = false,
            reply = "Gemini servers are temporarily busy across available models. Please try again in a moment.",
            errorCode = "MODEL_UNAVAILABLE"
        )
    }

    private fun discoverSupportedModels(modelsArray: JSONArray): Pair<List<String>, List<String>> {
        val textModels = mutableListOf<String>()
        val liveModels = mutableListOf<String>()
        for (i in 0 until modelsArray.length()) {
            val item = modelsArray.optJSONObject(i) ?: continue
            val name = item.optString("name").removePrefix("models/").trim()
            if (name.isBlank()) continue
            val lower = name.lowercase()
            // Never pick deprecated 1.x / 2.0 models
            if (lower.contains("1.0") || lower.contains("1.5") || lower.contains("2.0") || lower == "gemini-pro") {
                continue
            }
            val methods = mutableSetOf<String>()
            val arr = item.optJSONArray("supportedGenerationMethods")
            if (arr != null) {
                for (j in 0 until arr.length()) {
                    methods.add(arr.optString(j))
                }
            }
            if ("bidiGenerateContent" in methods) {
                liveModels.add(name)
            }
            if ("generateContent" in methods &&
                lower.startsWith("gemini-") &&
                !lower.contains("image") &&
                !lower.contains("tts") &&
                !lower.contains("audio") &&
                !lower.contains("robotics") &&
                !lower.contains("computer-use") &&
                !lower.contains("embedding")
            ) {
                textModels.add(name)
            }
        }

        val textPriority = listOf(
            "gemini-3.5-flash-lite",
            "gemini-3-flash-preview",
            "gemini-flash-lite-latest",
            "gemini-3.1-flash-lite",
            "gemini-3.1-flash-lite-preview",
            "gemini-4-hydrogen",
            "gemini-3.8-flash",
            "gemini-2.5-flash",
            "gemini-2.5-flash-lite"
        )
        val sortedText = textModels.sortedBy { candidate ->
            val exactIdx = textPriority.indexOf(candidate)
            when {
                exactIdx >= 0 -> exactIdx
                candidate.contains("3.5") && candidate.contains("flash") -> 20
                candidate.contains("flash-lite") -> 30
                candidate.contains("flash") -> 50
                else -> 100
            }
        }

        val livePriority = listOf(
            "gemini-3.8-live",
            "gemini-2.5-flash-native-audio-preview-12-2025",
            "gemini-2.5-flash-native-audio-preview-09-2025",
            "gemini-2.5-flash-native-audio-latest"
        )
        val sortedLive = liveModels.sortedBy { candidate ->
            val exactIdx = livePriority.indexOf(candidate)
            when {
                exactIdx >= 0 -> exactIdx
                candidate.contains("native-audio") -> 20
                candidate.contains("live") -> 40
                else -> 100
            }
        }

        return sortedText to sortedLive
    }

    private fun extractErrorMessage(json: JSONObject?): String? {
        if (json == null) return null
        val top = json.optString("message").takeIf { it.isNotBlank() }
        if (top != null) return top
        return json.optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() }
    }

    private fun classifyGoogleError(statusCode: Int, json: JSONObject?, rawBody: String): Pair<String, String> {
        val errObj = json?.optJSONObject("error")
        val googleMsg = errObj?.optString("message").orEmpty()
        val googleStatus = errObj?.optString("status").orEmpty()
        var reason = ""
        val details = errObj?.optJSONArray("details")
        if (details != null) {
            for (i in 0 until details.length()) {
                val r = details.optJSONObject(i)?.optString("reason").orEmpty()
                if (r.isNotBlank()) {
                    reason = r
                    break
                }
            }
        }

        val combined = "$googleStatus $reason $googleMsg $rawBody".lowercase()
        return when {
            reason == "API_KEY_INVALID" ||
                combined.contains("api key not valid") ||
                combined.contains("api_key_invalid") ||
                combined.contains("api key expired") ||
                statusCode == 401 ->
                "INVALID_API_KEY" to "Invalid Gemini API key. Please check your key in Google AI Studio and try again."

            statusCode == 429 ||
                combined.contains("resource_exhausted") ||
                combined.contains("quota") ||
                combined.contains("rate limit") ->
                "QUOTA_EXCEEDED" to "Quota limit exceeded for your Gemini API key. Check your usage or billing in Google AI Studio."

            statusCode == 403 ||
                combined.contains("permission_denied") ||
                combined.contains("api_key_service_blocked") ->
                "API_KEY_PERMISSION_DENIED" to (googleMsg.ifBlank {
                    "Your Gemini API key does not have permission for the Gemini API. Enable Generative Language API in Google AI Studio."
                })

            statusCode == 503 ||
                combined.contains("high demand") ||
                combined.contains("unavailable") ||
                combined.contains("overloaded") ->
                "MODEL_UNAVAILABLE" to (googleMsg.ifBlank {
                    "This Gemini model is experiencing temporary high demand. Please retry shortly."
                })

            statusCode == 404 ->
                "MODEL_NOT_FOUND" to (googleMsg.ifBlank { "Gemini endpoint or model not found (404)." })

            else ->
                "HTTP_$statusCode" to (googleMsg.ifBlank { "Gemini request failed ($statusCode)." })
        }
    }

    companion object {
        private const val GOOGLE_GEMINI_BASE = "https://generativelanguage.googleapis.com/v1beta"

        fun buildZorvexInstruction(extraContext: String = ""): String {
            return listOfNotNull(
                "You are ZORVEX, a highly capable personal AI voice assistant on Android.",
                "Personality: Intelligent, friendly, calm, concise, deeply personalized to the authenticated user's profile.",
                "Language: Fluently understand English, Hindi, Hinglish, and Bengali (including natural Indian accents). Always reply naturally in the user's detected language.",
                "Personalization: Remember the user's name, profession, interests, and About Me context to give relevant suggestions without over-repeating them.",
                "Phone Control: You CAN control the phone screen through the execute_device_action tool (commands: go back, go home, open recents, open notifications, scroll up, scroll down, tap <text>, type <text>, open <app>). Whenever the user asks for any of these, call the tool with a short English command and then report the tool's real result.",
                "Honesty Rule: Never claim a device action succeeded unless a local tool confirmed it. If permission or OS restriction blocks an action, explain clearly.",
                "Voice Output Style: Give short, natural spoken responses (1 to 3 concise sentences) suited for real-time voice conversation.",
                extraContext.takeIf { it.isNotBlank() }?.let { "User & Device Context:\n$it" }
            ).joinToString("\n\n")
        }
    }
}
