package com.zorvex.assistant.commands

import android.accessibilityservice.AccessibilityService
import com.zorvex.assistant.device.DeviceControlManager
import com.zorvex.assistant.service.ZorvexPhoneControlAccessibilityService
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class LocalCommandRouter(private val device: DeviceControlManager) {

    fun pickBestAlternative(alternatives: List<String>): String {
        val cleaned = alternatives.map { it.trim() }.filter { it.isNotBlank() }
        if (cleaned.isEmpty()) return ""
        val commandHints = Regex(
            "\\b(torch|flashlight|wifi|wi-fi|settings|youtube|instagram|chrome|battery|time|samay|shomoy|volume|awaaz|awaz|timer|alarm)\\b",
            RegexOption.IGNORE_CASE
        )
        return cleaned.maxByOrNull { candidate ->
            val norm = normalizeMultilingualText(candidate)
            var score = 0
            if (commandHints.containsMatchIn(norm)) score += 20
            if (commandHints.containsMatchIn(candidate)) score += 8
            if (norm.split(Regex("\\s+")).size >= 2) score += 3
            score
        } ?: cleaned.first()
    }

    fun normalizeMultilingualText(rawInput: String): String {
        var text = stripWakePrefix(rawInput).trim()
        val replacements = listOf(
            Regex("टॉर्च|फ्लैशलाइट|टॉच|টর্চ|ফ্ল্যাশলাইট") to "torch",
            Regex("वाइ-?फाई|वाईफाई|ওয়াই-?ফাই|ওয়াইফাই|\\bwi\\s+fi\\b|\\bwhy\\s+fi\\b", RegexOption.IGNORE_CASE) to "wifi",
            Regex("सेटिंग्स|सेटिंग|সেটিংস|সেটিং") to "settings",
            Regex("बैटरी|ব্যাটারি") to "battery",
            Regex("समय|वक्त|टाइम|সময়|কটা বাজে") to "time",
            Regex("वॉल्यूम|आवाज़|आवाज|ভলিউম|আওয়াজ|সাউন্ড") to "volume",
            Regex("बढ़ाओ|तेज करो|বাড়াও|বাড়িয়ে দাও") to "badhao",
            Regex("कम करो|घटाओ|কমাও|কমিয়ে দাও") to "kam karo",
            Regex("बंद करो|অফ করো|বন্ধ করো") to "band karo",
            Regex("चालू करो|ऑन करो|জ্বালাও|অন করো") to "on karo",
            Regex("खोलो|খুলো|খোলো") to "kholo",
            Regex("यूट्यूब|ইউটিউব") to "youtube",
            Regex("इंस्टाग्राम|ইনস্টাগ্রাম|\\binsta\\b", RegexOption.IGNORE_CASE) to "instagram",
            Regex("क्रोम|ক্রোম") to "chrome",
            Regex("व्हाट्सएप|হোয়াটসঅ্যাপ") to "whatsapp",
            Regex("\\b(tourch|torture|torque)\\b", RegexOption.IGNORE_CASE) to "torch",
            Regex("\\bflash\\s*on\\b", RegexOption.IGNORE_CASE) to "flashlight on",
            Regex("\\bflash\\s*off\\b", RegexOption.IGNORE_CASE) to "flashlight off"
        )
        for ((pattern, replacement) in replacements) {
            text = text.replace(pattern, " $replacement ")
        }
        return text.replace(Regex("\\s+"), " ").trim()
    }

    fun detectLanguage(input: String): String {
        if (Regex("[\\u0980-\\u09FF]").containsMatchIn(input)) return "bn-IN"
        if (Regex("[\\u0900-\\u097F]").containsMatchIn(input)) return "hi-IN"
        val lower = input.lowercase(Locale.ROOT)
        if (Regex("\\b(koro|khulo|bondho|koto|barao|komao|shomoy|somoy|amar|tumi)\\b").containsMatchIn(lower)) {
            return "bn-IN"
        }
        if (Regex("\\b(karo|kholo|band|kitna|badhao|kam|baje|samay|waqt|kya|hua|hai|hain|zara)\\b").containsMatchIn(lower)) {
            return "hi-IN"
        }
        return "en-IN"
    }

    fun isUnclear(rawInput: String, confidence: Float): Boolean {
        val cleaned = stripWakePrefix(rawInput).trim()
        if (cleaned.length < 2) return true
        val words = cleaned.lowercase(Locale.ROOT).split(Regex("\\s+")).filter { it.isNotBlank() }
        if (words.size == 1 && words.first() in FILLER_WORDS) return true
        if (confidence > 0f && confidence < 0.38f) return true
        return false
    }

    fun tryExecute(rawInput: String, confidence: Float = 1.0f, confirmed: Boolean = false): JSONObject? {
        if (isUnclear(rawInput, confidence)) {
            return JSONObject().apply {
                put("ok", false)
                put("unclear", true)
                put("message", "Awaaz clear nahi thi (\"${rawInput.trim()}\"). Kripya saaf dobara bolein.")
                put("actionName", "Ignored unclear speech")
            }
        }

        val normalized = normalizeMultilingualText(rawInput)
        val cleaned = stripWakePrefix(rawInput).trim()
        val lower = normalized.lowercase(Locale.ROOT)
        val lang = detectLanguage(rawInput)
        val isBorderline = confidence > 0f && confidence < 0.68f && !confirmed

        if (lower == "stop" || lower == "cancel" || lower == "ruko" || lower == "thamo" || lower.contains("stop zorvex")) {
            return response(true, "Stopped.", "Stopped active assistant action", lang)
        }

        val screenResult = trySpeechScreenControl(cleaned, lower, lang)
        if (screenResult != null) return screenResult

        if (Regex("\\b(wifi|wi-fi)\\b").containsMatchIn(lower) &&
            (Regex("\\b(setting|settings|kholo|khulo|open|dikhao|launch|menu|panel)\\b").containsMatchIn(lower) || lower == "wifi" || lower == "wi-fi")
        ) {
            if (isBorderline) {
                return confirmNeeded(rawInput, "Open Wi-Fi Settings", lang)
            }
            val res = device.openWifiSettings()
            return response(res.optBoolean("ok"), res.optString("message"), "Open Wi-Fi Settings", lang)
        }

        if (Regex("\\bsettings?\\b").containsMatchIn(lower) &&
            !Regex("\\b(zorvex|app)\\s+settings?\\b").containsMatchIn(lower) &&
            Regex("\\b(kholo|khulo|open|koro|karo|dikhao|launch|jao|start)\\b").containsMatchIn(lower)
        ) {
            if (isBorderline) {
                return confirmNeeded(rawInput, "Open Android System Settings", lang)
            }
            val res = device.openDeviceSettings()
            return response(res.optBoolean("ok"), res.optString("message"), "Open Device Settings", lang)
        }

        if (Regex("\\b(torch|flashlight|flash light|flash)\\b").containsMatchIn(lower)) {
            val flat = lower.replace(Regex("[\\p{Punct}।]"), " ")
            val offWords = Regex("\\b(off|of|auf|band|bandh|bondho|close|disable|bujhao|bujha|ऑफ|ओफ|অফ)\\b|बंद|बन्द|বন্ধ")
            val onWords = Regex("\\b(on|chalu|chalao|jalao|jolo|jala|enable|open|start|ऑन|ओन|অন)\\b|चालू|जलाओ|জ্বালাও|চালু")
            val explicitOff = offWords.containsMatchIn(flat)
            val explicitOn = onWords.containsMatchIn(flat) && !explicitOff
            // Low-confidence speech with a clear on/off is still asked once; plain "torch" toggles the REAL state.
            if (isBorderline && !confirmed) {
                return confirmNeeded(rawInput, "Torch " + (if (explicitOff) "OFF" else if (explicitOn) "ON" else "toggle"), lang)
            }
            val turnOn = when {
                explicitOff -> false
                explicitOn -> true
                else -> !device.isTorchOn()
            }
            val res = device.toggleTorch(turnOn)
            val heard = " (suna: \"${cleaned.take(40)}\")"
            return response(res.optBoolean("ok"), res.optString("message") + heard, "Flashlight " + (if (turnOn) "ON" else "OFF"), lang, res.optString("needsPermission"))
        }

        if (Regex("\\b(battery|charge|charging|bettery)\\b").containsMatchIn(lower)) {
            val res = device.getBatteryInfo()
            return response(res.optBoolean("ok"), res.optString("statusText", res.optString("message")), "Checked battery", lang)
        }

        if (Regex("\\b(time|baje|samay|shomoy|somoy|waqt|date|tarikh|kota)\\b").containsMatchIn(lower)) {
            val now = Date()
            val timeStr = SimpleDateFormat("hh:mm a", Locale("en", "IN")).format(now)
            val dateStr = SimpleDateFormat("EEE, dd MMM yyyy", Locale("en", "IN")).format(now)
            val msg = if (lang == "bn-IN") "Ekhon $timeStr baje ($dateStr)." else "Abhi $timeStr baje hain ($dateStr)."
            return response(true, msg, "Checked time & date", lang)
        }

        if (Regex("\\b(volume|awaaz|awaz|sound|mute|unmute)\\b").containsMatchIn(lower)) {
            val dir = when {
                lower.contains("unmute") -> "unmute"
                lower.contains("mute") || lower.contains("silent") -> "mute"
                Regex("\\b(down|kam|kom|komao|low|decrease|reduce|ghatao)\\b").containsMatchIn(lower) -> "down"
                else -> "up"
            }
            if (isBorderline) {
                return confirmNeeded(rawInput, "Volume $dir", lang)
            }
            val res = device.adjustVolume(dir)
            return response(res.optBoolean("ok"), res.optString("message"), "Volume ($dir)", lang)
        }

        val timerRegex = Regex("(\\d+)\\s*(second|sec|minute|min|hour|hr|ghanta|ghante|minat)")
        val timerMatch = timerRegex.find(lower)
        if (lower.contains("timer") && timerMatch != null) {
            val value = timerMatch.groupValues[1].toIntOrNull()?.coerceAtLeast(1) ?: 1
            val unit = timerMatch.groupValues[2]
            val seconds = when {
                unit.startsWith("hour") || unit.startsWith("hr") || unit.startsWith("ghant") -> value * 3600
                unit.startsWith("min") -> value * 60
                else -> value
            }
            val res = device.setTimer(seconds, "$value $unit timer")
            return response(res.optBoolean("ok"), res.optString("message"), "Timer set", lang)
        }

        val openHindi = Regex(
            "^(?:please\\s+|zara\\s+|ektu\\s+)?(.+?)\\s+(?:kholo|khulo|khol\\s+do|chalao|chala\\s+do|open\\s+karo|open\\s+koro|open\\s+kar\\s+do|chalu\\s+karo|chalu\\s+koro)$",
            RegexOption.IGNORE_CASE
        ).find(normalized)
        val openEnglish = Regex("^(?:please\\s+)?(?:open|launch|start)\\s+(.+)$", RegexOption.IGNORE_CASE).find(normalized)
        val appTarget = (openHindi?.groupValues?.get(1) ?: openEnglish?.groupValues?.get(1))
            ?.replace(Regex("\\b(app|application|website|site)\\b", RegexOption.IGNORE_CASE), "")
            ?.trim()
        if (!appTarget.isNullOrBlank() && !appTarget.equals("gemini", ignoreCase = true)) {
            if (isBorderline) {
                return confirmNeeded(rawInput, "Open $appTarget", lang)
            }
            val res = device.openInstalledApp(appTarget)
            return response(res.optBoolean("ok"), res.optString("message"), "Open app: $appTarget", lang)
        }

        return null
    }

    private fun needPhoneControl(lang: String) = response(
        false,
        "Phone control band hai. Settings → Accessibility → Downloaded apps → 'Phone control (voice assistant)' ON karein. (Android 13+ par pehle App info → ⋮ → Allow restricted settings.)",
        "Phone control required",
        lang,
        "phoneControlAccessibility"
    )

    private fun trySpeechScreenControl(cleaned: String, lower: String, lang: String): JSONObject? {
        val flat = lower.replace(Regex("[\\p{Punct}।]"), " ").replace(Regex("\\s+"), " ").trim()
        val svc = ZorvexPhoneControlAccessibilityService.instance

        fun nav(action: Int, okMsg: String, failMsg: String, title: String): JSONObject {
            val s = svc ?: return needPhoneControl(lang)
            val ok = s.performNavigation(action)
            return response(ok, if (ok) okMsg else failMsg, title, lang)
        }

        val scrollDown = Regex("\\b(scroll\\s*(down|neeche|niche|nichey)|(neeche|niche|nichey)\\s*scroll|swipe\\s*up|स्क्रॉल\\s*(डाउन|नीचे)|नीचे\\s*(स्क्रॉल|करो))\\b|स्क्रॉल डाउन|नीचे स्क्रॉल")
        val scrollUp = Regex("\\b(scroll\\s*(up|upar|oopar|upor)|(upar|oopar|upor)\\s*scroll|swipe\\s*down)\\b|स्क्रॉल अप|ऊपर स्क्रॉल")
        val goBack = Regex("^(please )?(go back|back|back jao|back karo|piche jao|pichhe jao|peeche jao|wapas jao|vapas jao|वापस जाओ|पीछे जाओ|बैक|ফিরে যাও|পিছনে যাও)( please)?$")
        val goHome = Regex("^(please )?(go home|home|home screen|go to home( screen)?|home jao|home par jao|home pe jao|ghar jao|होम जाओ|होम स्क्रीन|होम पर जाओ|হোমে যাও)( please)?$")
        val recents = Regex("^(please )?(open )?(recents?|recent apps?|recent apps kholo|recents kholo|show recents?)( please)?$")
        val notifs = Regex("^(please )?(open |show )?(notifications?|notification panel|notification shade|notifications kholo|notification dikhao)( please)?$")

        if (scrollDown.containsMatchIn(flat)) {
            val s = svc ?: return needPhoneControl(lang)
            val ok = s.scrollCurrentScreen(down = true)
            return response(ok, if (ok) "Scrolled down." else "Is screen par scroll nahi ho paya (ZORVEX khula hai to pehle koi dusri app kholein).", "Scroll down", lang)
        }
        if (scrollUp.containsMatchIn(flat)) {
            val s = svc ?: return needPhoneControl(lang)
            val ok = s.scrollCurrentScreen(down = false)
            return response(ok, if (ok) "Scrolled up." else "Is screen par scroll nahi ho paya (ZORVEX khula hai to pehle koi dusri app kholein).", "Scroll up", lang)
        }
        if (goBack.matches(flat)) return nav(AccessibilityService.GLOBAL_ACTION_BACK, "Navigated back.", "Could not navigate back.", "Go back")
        if (goHome.matches(flat)) return nav(AccessibilityService.GLOBAL_ACTION_HOME, "Returned to Home screen.", "Could not go to Home screen.", "Go home")
        if (recents.matches(flat)) return nav(AccessibilityService.GLOBAL_ACTION_RECENTS, "Opened recent apps.", "Could not open recent apps.", "Recent apps")
        if (notifs.matches(flat)) return nav(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS, "Opened notifications shade.", "Could not open notifications.", "Open notifications")

        val tapMatch = Regex("^(?:please\\s+)?(?:tap|click|press|tap on|click on)\\s+(?:on\\s+)?(.+?)(?:\\s+(?:karo|kar do|dabao))?$", RegexOption.IGNORE_CASE).find(cleaned.trimEnd('.', '!', '?', ' '))
        if (tapMatch != null) {
            val target = tapMatch.groupValues[1].trim()
            val s = svc ?: return needPhoneControl(lang)
            val (ok, msg) = s.tapByText(target)
            return response(ok, msg, "Tap: $target", lang)
        }

        val typeMatch = Regex("^(?:please\\s+)?type\\s+(.+)$", RegexOption.IGNORE_CASE).find(cleaned.trimEnd(' '))
        if (typeMatch != null) {
            val txt = typeMatch.groupValues[1].trim()
            val s = svc ?: return needPhoneControl(lang)
            val (ok, msg) = s.typeIntoFocusedField(txt)
            return response(ok, msg, "Type on screen", lang)
        }
        return null
    }

    private fun stripWakePrefix(input: String): String {
        return input
            .replace(Regex("^(hey\\s+|ok\\s+|hi\\s+|oi\\s+|arre\\s+)?zorvex[\\s,.:!?-]*", RegexOption.IGNORE_CASE), "")
            .trim()
    }

    private fun confirmNeeded(rawInput: String, interpretedAction: String, lang: String): JSONObject {
        return JSONObject().apply {
            put("ok", true)
            put("needsConfirmation", true)
            put("recognizedText", rawInput.trim())
            put("interpretedAction", interpretedAction)
            put("language", lang)
            put("message", "Recognized \"${rawInput.trim()}\" → $interpretedAction. Confirm before executing.")
            put("actionName", "Confirm: $interpretedAction")
        }
    }

    private fun response(
        ok: Boolean,
        message: String,
        actionName: String,
        language: String = "en-IN",
        needsPermission: String = ""
    ): JSONObject {
        return JSONObject().apply {
            put("ok", ok)
            put("message", message)
            put("actionName", actionName)
            put("language", language)
            if (needsPermission.isNotBlank()) put("needsPermission", needsPermission)
        }
    }

    companion object {
        private val FILLER_WORDS = setOf("uh", "um", "umm", "hm", "hmm", "ah", "eh", "oh", "haan", "ha", "hello", "hey", "hi", "ok", "okay")
    }
}
