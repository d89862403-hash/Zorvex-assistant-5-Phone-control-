package com.zorvex.assistant.security

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.zorvex.assistant.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

data class AuthActionResult(
    val ok: Boolean,
    val message: String,
    val errorCode: String? = null,
    val userJson: JSONObject? = null
)

/**
 * Android Keystore-backed encrypted storage (AES-256-GCM) for multi-user
 * ZORVEX accounts, salted PBKDF2 passwords, isolated per-user BYOK Gemini API keys,
 * profile info (About Me, Interests, Profession), and learned preferences.
 */
class SecureConfigStore(context: Context) {

    private val prefs: SharedPreferences
    private val rng = SecureRandom()

    init {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()

        prefs = EncryptedSharedPreferences.create(
            context,
            "zorvex_secure_prefs",
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    private fun readUsersMap(): JSONObject {
        val raw = prefs.getString(KEY_USERS_MAP, "{}") ?: "{}"
        return runCatching { JSONObject(raw) }.getOrElse { JSONObject() }
    }

    private fun writeUsersMap(map: JSONObject) {
        prefs.edit().putString(KEY_USERS_MAP, map.toString()).apply()
    }

    fun getActiveUserId(): String = prefs.getString(KEY_ACTIVE_USER_ID, "")?.trim().orEmpty()

    private fun getActiveUserRecord(): JSONObject? {
        val activeId = getActiveUserId()
        if (activeId.isBlank()) return null
        val map = readUsersMap()
        return map.optJSONObject(activeId)
    }

    fun getActiveUserProfile(): JSONObject? {
        val record = getActiveUserRecord() ?: return null
        return toSafeProfile(record)
    }

    private fun toSafeProfile(record: JSONObject): JSONObject {
        val rawKey = record.optString("geminiApiKey", "").trim()
        return JSONObject().apply {
            put("userId", record.optString("userId"))
            put("fullName", record.optString("fullName"))
            put("aboutMe", record.optString("aboutMe"))
            put("interests", record.optString("interests"))
            put("profession", record.optString("profession"))
            put("geminiConfigured", rawKey.isNotEmpty())
            put("geminiValidated", rawKey.isNotEmpty() && record.optBoolean("geminiValidated", false))
            put("maskedGeminiKey", maskKey(rawKey))
            put("createdAt", record.optLong("createdAt", 0L))
            put("updatedAt", record.optLong("updatedAt", 0L))
        }
    }

    fun registerLocalUser(
        fullName: String,
        geminiApiKey: String,
        apiKeyValidated: Boolean,
        aboutMe: String,
        interests: String,
        profession: String,
        userId: String,
        password: String
    ): AuthActionResult {
        val cleanName = fullName.trim()
        val cleanId = userId.trim().lowercase(Locale.ROOT)
        val cleanKey = geminiApiKey.trim()

        if (cleanName.length < 2) {
            return AuthActionResult(false, "Please enter your full name.", "VALIDATION_ERROR")
        }
        if (!Regex("^[a-z0-9._-]{3,32}$").matches(cleanId)) {
            return AuthActionResult(
                false,
                "User ID must be 3-32 characters (letters, numbers, '.', '_', or '-').",
                "VALIDATION_ERROR"
            )
        }
        if (password.length < 6) {
            return AuthActionResult(false, "Password must be at least 6 characters.", "VALIDATION_ERROR")
        }
        if (cleanKey.isBlank() || !apiKeyValidated) {
            return AuthActionResult(false, "A verified personal Gemini API key is required.", "INVALID_API_KEY")
        }

        val users = readUsersMap()
        if (users.has(cleanId)) {
            return AuthActionResult(
                false,
                "User ID '$cleanId' already exists. Please choose a different User ID.",
                "USER_ID_EXISTS"
            )
        }

        val (saltB64, hashB64) = hashPassword(password)
        val now = System.currentTimeMillis()
        val userObj = JSONObject().apply {
            put("userId", cleanId)
            put("fullName", cleanName)
            put("aboutMe", aboutMe.trim())
            put("interests", interests.trim())
            put("profession", profession.trim())
            put("passwordSalt", saltB64)
            put("passwordHash", hashB64)
            put("geminiApiKey", cleanKey)
            put("geminiValidated", true)
            put("learnedNotes", JSONArray())
            put("createdAt", now)
            put("updatedAt", now)
        }
        users.put(cleanId, userObj)
        writeUsersMap(users)

        // Do NOT auto-login on registration — user returns to login page with success message
        return AuthActionResult(
            ok = true,
            message = "Registration successful! Please log in with your User ID and password.",
            userJson = toSafeProfile(userObj)
        )
    }

    fun loginLocalUser(userId: String, password: String): AuthActionResult {
        val cleanId = userId.trim().lowercase(Locale.ROOT)
        if (cleanId.isBlank() || password.isEmpty()) {
            return AuthActionResult(false, "Enter both User ID and Password.", "MISSING_CREDENTIALS")
        }
        val users = readUsersMap()
        val record = users.optJSONObject(cleanId)
            ?: return AuthActionResult(false, "Invalid User ID or password.", "INVALID_CREDENTIALS")

        val saltB64 = record.optString("passwordSalt", "")
        val hashB64 = record.optString("passwordHash", "")
        if (!verifyPassword(password, saltB64, hashB64)) {
            return AuthActionResult(false, "Invalid User ID or password.", "INVALID_CREDENTIALS")
        }

        prefs.edit().putString(KEY_ACTIVE_USER_ID, cleanId).apply()
        return AuthActionResult(
            ok = true,
            message = "Welcome back, ${record.optString("fullName")}!",
            userJson = toSafeProfile(record)
        )
    }

    fun logoutLocalUser() {
        prefs.edit()
            .remove(KEY_ACTIVE_USER_ID)
            .remove(KEY_AUTH_TOKEN)
            .apply()
    }

    fun updateActiveProfile(
        fullName: String,
        aboutMe: String,
        interests: String,
        profession: String,
        newGeminiApiKey: String? = null
    ): AuthActionResult {
        val activeId = getActiveUserId()
        if (activeId.isBlank()) {
            return AuthActionResult(false, "No user logged in.", "AUTH_REQUIRED")
        }
        val users = readUsersMap()
        val record = users.optJSONObject(activeId)
            ?: return AuthActionResult(false, "Account not found.", "AUTH_REQUIRED")

        val cleanName = fullName.trim()
        if (cleanName.length < 2) {
            return AuthActionResult(false, "Full name must be at least 2 characters.", "VALIDATION_ERROR")
        }
        record.put("fullName", cleanName)
        record.put("aboutMe", aboutMe.trim())
        record.put("interests", interests.trim())
        record.put("profession", profession.trim())
        if (!newGeminiApiKey.isNullOrBlank()) {
            record.put("geminiApiKey", newGeminiApiKey.trim())
            record.put("geminiValidated", true)
        }
        record.put("updatedAt", System.currentTimeMillis())
        users.put(activeId, record)
        writeUsersMap(users)

        return AuthActionResult(
            ok = true,
            message = "Profile updated securely.",
            userJson = toSafeProfile(record)
        )
    }

    fun clearActivePersonalFields(): AuthActionResult {
        val activeId = getActiveUserId()
        if (activeId.isBlank()) {
            return AuthActionResult(false, "No user logged in.", "AUTH_REQUIRED")
        }
        val users = readUsersMap()
        val record = users.optJSONObject(activeId)
            ?: return AuthActionResult(false, "Account not found.", "AUTH_REQUIRED")
        record.put("aboutMe", "")
        record.put("interests", "")
        record.put("profession", "")
        record.put("updatedAt", System.currentTimeMillis())
        users.put(activeId, record)
        writeUsersMap(users)
        return AuthActionResult(true, "Personal profile details cleared.", userJson = toSafeProfile(record))
    }

    fun changeActivePassword(currentPassword: String, newPassword: String): AuthActionResult {
        val activeId = getActiveUserId()
        if (activeId.isBlank()) {
            return AuthActionResult(false, "No user logged in.", "AUTH_REQUIRED")
        }
        if (newPassword.length < 6) {
            return AuthActionResult(false, "New password must be at least 6 characters.", "VALIDATION_ERROR")
        }
        val users = readUsersMap()
        val record = users.optJSONObject(activeId)
            ?: return AuthActionResult(false, "Account not found.", "AUTH_REQUIRED")
        val salt = record.optString("passwordSalt", "")
        val hash = record.optString("passwordHash", "")
        if (!verifyPassword(currentPassword, salt, hash)) {
            return AuthActionResult(false, "Current password is incorrect.", "INVALID_CREDENTIALS")
        }
        val (newSalt, newHash) = hashPassword(newPassword)
        record.put("passwordSalt", newSalt)
        record.put("passwordHash", newHash)
        record.put("updatedAt", System.currentTimeMillis())
        users.put(activeId, record)
        writeUsersMap(users)
        return AuthActionResult(true, "Password changed successfully.")
    }

    fun resetPasswordWithApiKey(userId: String, geminiApiKey: String, newPassword: String): AuthActionResult {
        val cleanId = userId.trim().lowercase(Locale.ROOT)
        if (newPassword.length < 6) {
            return AuthActionResult(false, "New password must be at least 6 characters.", "VALIDATION_ERROR")
        }
        val users = readUsersMap()
        val record = users.optJSONObject(cleanId)
            ?: return AuthActionResult(false, "User ID or registered Gemini API key did not match.", "RECOVERY_FAILED")
        val storedKey = record.optString("geminiApiKey", "").trim()
        val matches = storedKey.isNotEmpty() && MessageDigest.isEqual(
            storedKey.toByteArray(Charsets.UTF_8),
            geminiApiKey.trim().toByteArray(Charsets.UTF_8)
        )
        if (!matches) {
            return AuthActionResult(false, "User ID or registered Gemini API key did not match.", "RECOVERY_FAILED")
        }
        val (newSalt, newHash) = hashPassword(newPassword)
        record.put("passwordSalt", newSalt)
        record.put("passwordHash", newHash)
        record.put("updatedAt", System.currentTimeMillis())
        users.put(cleanId, record)
        writeUsersMap(users)
        return AuthActionResult(true, "Password reset successful. Please log in with your new password.")
    }

    // Scoped BYOK Gemini API key for the active logged-in user (strictly isolated per account)
    fun getGeminiApiKey(): String {
        val active = getActiveUserRecord()
        if (active != null) {
            return active.optString("geminiApiKey", "").trim()
        }
        return ""
    }

    fun setGeminiApiKey(apiKey: String, validated: Boolean) {
        val activeId = getActiveUserId()
        if (activeId.isBlank()) return
        val users = readUsersMap()
        val record = users.optJSONObject(activeId) ?: return
        val clean = apiKey.trim()
        record.put("geminiApiKey", clean)
        record.put("geminiValidated", validated && clean.isNotEmpty())
        record.put("updatedAt", System.currentTimeMillis())
        users.put(activeId, record)
        writeUsersMap(users)
    }

    fun isGeminiKeyValidated(): Boolean {
        val active = getActiveUserRecord() ?: return false
        val key = active.optString("geminiApiKey", "").trim()
        return key.isNotEmpty() && active.optBoolean("geminiValidated", false)
    }

    fun setGeminiKeyValidated(validated: Boolean) {
        val activeId = getActiveUserId()
        if (activeId.isBlank()) return
        val users = readUsersMap()
        val record = users.optJSONObject(activeId) ?: return
        val hasKey = record.optString("geminiApiKey", "").trim().isNotEmpty()
        record.put("geminiValidated", validated && hasKey)
        users.put(activeId, record)
        writeUsersMap(users)
    }

    fun removeGeminiApiKey() {
        val activeId = getActiveUserId()
        if (activeId.isBlank()) return
        val users = readUsersMap()
        val record = users.optJSONObject(activeId) ?: return
        record.put("geminiApiKey", "")
        record.put("geminiValidated", false)
        users.put(activeId, record)
        writeUsersMap(users)
    }

    fun getMaskedGeminiApiKey(): String = maskKey(getGeminiApiKey())

    fun getBackendUrl(): String {
        val raw = prefs.getString(KEY_BACKEND_URL, BuildConfig.ZORVEX_BACKEND_URL)
            ?.trim()
            ?.trimEnd('/')
            .orEmpty()
        return if (raw.isBlank()) "direct" else raw
    }

    fun setBackendUrl(url: String) {
        val clean = url.trim().trimEnd('/')
        prefs.edit().putString(KEY_BACKEND_URL, if (clean.isBlank()) "direct" else clean).apply()
    }

    fun isDirectGeminiMode(): Boolean {
        val u = getBackendUrl().lowercase()
        return u == "direct" ||
            u.isBlank() ||
            u.contains("your-zorvex-backend.example.com") ||
            u.contains("ais-pre-vf5fuqsoq4gtedjiy3fhuw-758278205335")
    }

    fun getPreferredTextModel(): String =
        prefs.getString(KEY_TEXT_MODEL, DEFAULT_TEXT_MODEL)?.trim().takeUnless { it.isNullOrBlank() }
            ?: DEFAULT_TEXT_MODEL

    fun setPreferredTextModel(model: String) {
        val clean = model.removePrefix("models/").trim()
        if (clean.isNotEmpty()) {
            prefs.edit().putString(KEY_TEXT_MODEL, clean).apply()
        }
    }

    fun getPreferredLiveModel(): String =
        prefs.getString(KEY_LIVE_MODEL, DEFAULT_LIVE_MODEL)?.trim().takeUnless { it.isNullOrBlank() }
            ?: DEFAULT_LIVE_MODEL

    fun setPreferredLiveModel(model: String) {
        val clean = model.removePrefix("models/").trim()
        if (clean.isNotEmpty()) {
            prefs.edit().putString(KEY_LIVE_MODEL, clean).apply()
        }
    }

    fun getAuthToken(): String = prefs.getString(KEY_AUTH_TOKEN, "") ?: ""

    fun setAuthToken(token: String) {
        prefs.edit().putString(KEY_AUTH_TOKEN, token.trim()).apply()
    }

    fun clearAuthToken() {
        prefs.edit().remove(KEY_AUTH_TOKEN).apply()
    }

    // Voice & Feature Preferences
    fun getVoiceLanguagePreference(): String = prefs.getString(KEY_VOICE_LANG, "auto") ?: "auto"
    fun setVoiceLanguagePreference(lang: String) {
        prefs.edit().putString(KEY_VOICE_LANG, lang.ifBlank { "auto" }).apply()
    }

    fun isContinuousSpeechEnabled(): Boolean = prefs.getBoolean(KEY_CONTINUOUS_SPEECH, true)
    fun setContinuousSpeechEnabled(enabled: Boolean) = prefs.edit().putBoolean(KEY_CONTINUOUS_SPEECH, enabled).apply()

    fun isTalkOverEnabled(): Boolean = prefs.getBoolean(KEY_TALK_OVER, true)
    fun setTalkOverEnabled(enabled: Boolean) = prefs.edit().putBoolean(KEY_TALK_OVER, enabled).apply()

    fun isWaveInterruptEnabled(): Boolean = prefs.getBoolean(KEY_WAVE_INTERRUPT, false)
    fun setWaveInterruptEnabled(enabled: Boolean) = prefs.edit().putBoolean(KEY_WAVE_INTERRUPT, enabled).apply()

    fun isPhoneSpeechEnabled(): Boolean = prefs.getBoolean(KEY_PHONE_SPEECH, true)
    fun setPhoneSpeechEnabled(enabled: Boolean) = prefs.edit().putBoolean(KEY_PHONE_SPEECH, enabled).apply()

    fun isLocalCommandsEnabled(): Boolean = prefs.getBoolean(KEY_LOCAL_COMMANDS, true)
    fun setLocalCommandsEnabled(enabled: Boolean) = prefs.edit().putBoolean(KEY_LOCAL_COMMANDS, enabled).apply()

    fun isWakeWordEnabled(): Boolean = prefs.getBoolean(KEY_WAKE_WORD, false)
    fun setWakeWordEnabled(enabled: Boolean) = prefs.edit().putBoolean(KEY_WAKE_WORD, enabled).apply()

    fun isBackgroundEnabled(): Boolean = prefs.getBoolean(KEY_BACKGROUND, false)
    fun setBackgroundEnabled(enabled: Boolean) = prefs.edit().putBoolean(KEY_BACKGROUND, enabled).apply()

    fun isLearningEnabled(): Boolean = prefs.getBoolean(KEY_LEARNING_ENABLED, false)
    fun setLearningEnabled(enabled: Boolean) = prefs.edit().putBoolean(KEY_LEARNING_ENABLED, enabled).apply()

    fun recordLearnedPreference(note: String) {
        if (!isLearningEnabled()) return
        val activeId = getActiveUserId()
        if (activeId.isBlank()) return
        val clean = note.trim()
        if (clean.isEmpty()) return
        val users = readUsersMap()
        val record = users.optJSONObject(activeId) ?: return
        val current = getLearnedPreferences().toMutableList()
        current.removeAll { it.equals(clean, ignoreCase = true) }
        current.add(0, clean)
        val trimmed = current.take(15)
        record.put("learnedNotes", JSONArray(trimmed))
        users.put(activeId, record)
        writeUsersMap(users)
    }

    fun getLearnedPreferences(): List<String> {
        val active = getActiveUserRecord() ?: return emptyList()
        val arr = active.optJSONArray("learnedNotes") ?: return emptyList()
        val list = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val item = arr.optString(i).trim()
            if (item.isNotEmpty()) list.add(item)
        }
        return list
    }

    fun clearLearnedPreferences() {
        val activeId = getActiveUserId()
        if (activeId.isBlank()) return
        val users = readUsersMap()
        val record = users.optJSONObject(activeId) ?: return
        record.put("learnedNotes", JSONArray())
        users.put(activeId, record)
        writeUsersMap(users)
    }

    private fun hashPassword(password: String): Pair<String, String> {
        val salt = ByteArray(16)
        rng.nextBytes(salt)
        val hash = pbkdf2(password, salt)
        return Base64.getEncoder().encodeToString(salt) to Base64.getEncoder().encodeToString(hash)
    }

    private fun verifyPassword(password: String, saltB64: String, expectedHashB64: String): Boolean {
        if (saltB64.isBlank() || expectedHashB64.isBlank()) return false
        val salt = runCatching { Base64.getDecoder().decode(saltB64) }.getOrNull() ?: return false
        val expected = runCatching { Base64.getDecoder().decode(expectedHashB64) }.getOrNull() ?: return false
        val actual = pbkdf2(password, salt)
        return MessageDigest.isEqual(actual, expected)
    }

    private fun pbkdf2(password: String, salt: ByteArray): ByteArray {
        return try {
            val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            val spec = PBEKeySpec(password.toCharArray(), salt, 65536, 256)
            factory.generateSecret(spec).encoded
        } catch (_: Exception) {
            val md = MessageDigest.getInstance("SHA-256")
            md.update(salt)
            md.digest(password.toByteArray(Charsets.UTF_8))
        }
    }

    companion object {
        private const val KEY_USERS_MAP = "zorvex_users_vault_v1"
        private const val KEY_ACTIVE_USER_ID = "zorvex_active_user_id"
        private const val KEY_BACKEND_URL = "backend_url"
        private const val KEY_AUTH_TOKEN = "backend_auth_token"
        private const val KEY_TEXT_MODEL = "preferred_text_model"
        private const val KEY_LIVE_MODEL = "preferred_live_model"
        private const val KEY_VOICE_LANG = "voice_language_pref"
        private const val KEY_CONTINUOUS_SPEECH = "pref_continuous_speech"

        const val DEFAULT_TEXT_MODEL = "gemini-3.5-flash-lite"
        const val DEFAULT_LIVE_MODEL = "gemini-3.8-live"

        private const val KEY_TALK_OVER = "pref_talk_over"
        private const val KEY_WAVE_INTERRUPT = "pref_wave_interrupt"
        private const val KEY_PHONE_SPEECH = "pref_phone_speech"
        private const val KEY_LOCAL_COMMANDS = "pref_local_commands"
        private const val KEY_WAKE_WORD = "pref_wake_word"
        private const val KEY_BACKGROUND = "pref_background"
        private const val KEY_LEARNING_ENABLED = "pref_learning_enabled"

        fun maskKey(raw: String): String {
            val k = raw.trim()
            if (k.isEmpty()) return ""
            if (k.length <= 10) return "${k.take(2)}••••${k.takeLast(2)}"
            return "${k.take(4)}••••${k.takeLast(4)}"
        }
    }
}
