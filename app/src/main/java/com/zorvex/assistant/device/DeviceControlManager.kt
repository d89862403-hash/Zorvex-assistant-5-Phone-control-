package com.zorvex.assistant.device

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.role.RoleManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.AlarmClock
import android.provider.MediaStore
import android.provider.Settings
import android.view.KeyEvent
import android.view.accessibility.AccessibilityManager
import androidx.core.content.ContextCompat
import com.zorvex.assistant.service.ZorvexNotificationListenerService
import com.zorvex.assistant.service.ZorvexPhoneControlAccessibilityService
import org.json.JSONObject
import java.util.Locale

class DeviceControlManager(private val context: Context) {

    @Volatile
    private var torchState = false

    private val torchCallback = object : CameraManager.TorchCallback() {
        override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
            torchState = enabled
        }
    }

    init {
        runCatching {
            (context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager)
                ?.registerTorchCallback(torchCallback, android.os.Handler(android.os.Looper.getMainLooper()))
        }
    }

    /** Real torch state as reported by Android (not a guess). */
    fun isTorchOn(): Boolean = torchState

    fun hasFlashHardware(): Boolean {
        val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return false
        return runCatching {
            cameraManager.cameraIdList.any { id ->
                cameraManager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }
        }.getOrDefault(false)
    }

    fun isDefaultAssistant(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val roleManager = context.getSystemService(RoleManager::class.java)
            if (roleManager != null && roleManager.isRoleAvailable(RoleManager.ROLE_ASSISTANT)) {
                if (roleManager.isRoleHeld(RoleManager.ROLE_ASSISTANT)) return true
            }
        }
        val assistantSetting = runCatching {
            Settings.Secure.getString(context.contentResolver, "assistant")
        }.getOrNull().orEmpty()
        val voiceSetting = runCatching {
            Settings.Secure.getString(context.contentResolver, "voice_interaction_service")
        }.getOrNull().orEmpty()
        return assistantSetting.contains(context.packageName) || voiceSetting.contains(context.packageName)
    }

    fun isNotificationListenerPermitted(): Boolean {
        val enabled = runCatching {
            Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
        }.getOrNull().orEmpty()
        if (enabled.isBlank()) return false
        val expected = ComponentName(context, ZorvexNotificationListenerService::class.java)
        return enabled.split(":").any { token ->
            val cn = ComponentName.unflattenFromString(token)
            cn == expected || token.contains(context.packageName)
        }
    }

    fun isBatteryOptimizationIgnored(): Boolean? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return null
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return null
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    fun isPhoneControlAccessibilityEnabled(): Boolean {
        if (ZorvexPhoneControlAccessibilityService.instance != null) return true
        val expected = ComponentName(context, ZorvexPhoneControlAccessibilityService::class.java)
        val accessibilityEnabled = runCatching {
            Settings.Secure.getInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0)
        }.getOrDefault(0) == 1
        if (accessibilityEnabled) {
            val enabledServices = runCatching {
                Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            }.getOrNull().orEmpty()
            val matchedInSettings = enabledServices.split(":").any { token ->
                val cn = ComponentName.unflattenFromString(token)
                cn == expected ||
                    token.equals(expected.flattenToString(), ignoreCase = true) ||
                    token.equals(expected.flattenToShortString(), ignoreCase = true)
            }
            if (matchedInSettings) return true
        }
        val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager ?: return false
        return runCatching {
            am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK).any { info ->
                val svc = info.resolveInfo?.serviceInfo
                svc != null && svc.packageName == context.packageName && svc.name == expected.className
            }
        }.getOrDefault(false)
    }

    fun toggleTorch(turnOn: Boolean): JSONObject {
        if (!hasFlashHardware()) {
            return result(false, "Is device mein flashlight hardware uplabdh nahi hai.")
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            return JSONObject().apply {
                put("ok", false)
                put("needsPermission", "camera")
                put("message", "Flashlight control ke liye Camera permission zaroori hai. Allow karein.")
            }
        }

        val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            ?: return result(false, "Camera service device par uplabdh nahi hai.")

        return try {
            val cameraId = cameraManager.cameraIdList.firstOrNull { id ->
                val chars = cameraManager.getCameraCharacteristics(id)
                chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return result(false, "No flashlight hardware found on this device.")

            cameraManager.setTorchMode(cameraId, turnOn)
            torchState = turnOn
            result(true, if (turnOn) "Torch ON kar di hai." else "Torch OFF kar di hai.")
        } catch (e: CameraAccessException) {
            result(false, "Flashlight abhi camera ya dusri app dwara use ho rahi hai (${e.localizedMessage ?: "busy"}).")
        } catch (e: Exception) {
            result(false, "Flashlight toggle nahi ho saki: ${e.localizedMessage ?: "Hardware error"}")
        }
    }

    fun getBatteryInfo(): JSONObject {
        val intentFilter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        val batteryIntent = context.registerReceiver(null, intentFilter)
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL

        val pct = if (level >= 0 && scale > 0) (level * 100) / scale else {
            val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
            bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        }

        return if (pct >= 0) {
            val stateLabel = if (isCharging) "Charging" else "Discharging"
            JSONObject().apply {
                put("ok", true)
                put("level", pct)
                put("charging", isCharging)
                put("statusText", "Battery abhi $pct% hai ($stateLabel).")
            }
        } else {
            result(false, "Battery level read nahi ho pa raha hai.")
        }
    }

    fun adjustVolume(direction: String): JSONObject {
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return result(false, "Audio service unavailable.")

        return try {
            val current = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
            val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            when (direction.lowercase(Locale.ROOT)) {
                "up" -> {
                    audio.adjustStreamVolume(
                        AudioManager.STREAM_MUSIC,
                        AudioManager.ADJUST_RAISE,
                        AudioManager.FLAG_SHOW_UI
                    )
                    val next = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
                    result(true, "Volume badha diya hai (${(next * 100) / max}%).")
                }
                "down" -> {
                    audio.adjustStreamVolume(
                        AudioManager.STREAM_MUSIC,
                        AudioManager.ADJUST_LOWER,
                        AudioManager.FLAG_SHOW_UI
                    )
                    val next = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
                    result(true, "Volume kam kar diya hai (${(next * 100) / max}%).")
                }
                "mute" -> {
                    audio.adjustStreamVolume(
                        AudioManager.STREAM_MUSIC,
                        AudioManager.ADJUST_MUTE,
                        AudioManager.FLAG_SHOW_UI
                    )
                    result(true, "Media audio mute kar diya hai.")
                }
                "unmute" -> {
                    audio.adjustStreamVolume(
                        AudioManager.STREAM_MUSIC,
                        AudioManager.ADJUST_UNMUTE,
                        AudioManager.FLAG_SHOW_UI
                    )
                    result(true, "Audio unmute kar diya hai ($current/$max).")
                }
                else -> result(false, "Unsupported volume action: $direction")
            }
        } catch (e: SecurityException) {
            result(false, "Do Not Disturb permission volume change ko block kar rahi hai: ${e.localizedMessage}")
        } catch (e: Exception) {
            result(false, "Volume change nahi ho saka: ${e.localizedMessage ?: "Audio error"}")
        }
    }

    fun controlMedia(action: String): JSONObject {
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return result(false, "Audio service unavailable.")

        val keyCode = when (action.lowercase(Locale.ROOT)) {
            "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
            else -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
        }

        val eventTime = SystemClock.uptimeMillis()
        audio.dispatchMediaKeyEvent(KeyEvent(eventTime, eventTime, KeyEvent.ACTION_DOWN, keyCode, 0))
        audio.dispatchMediaKeyEvent(KeyEvent(eventTime, eventTime, KeyEvent.ACTION_UP, keyCode, 0))
        return result(true, "Media control bhej diya gaya hai ($action).")
    }

    fun openWifiSettings(): JSONObject {
        val intent = Intent(Settings.ACTION_WIFI_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            context.startActivity(intent)
            result(true, "Wi-Fi settings khol di hain.")
        }.getOrElse { err ->
            val fallback = Intent(Settings.ACTION_WIRELESS_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching {
                context.startActivity(fallback)
                result(true, "Network & Wi-Fi settings khol di hain.")
            }.getOrElse {
                result(false, "Wi-Fi settings open nahi ho sakin: ${err.localizedMessage ?: "Unsupported"}")
            }
        }
    }

    fun openDeviceSettings(): JSONObject {
        val intent = Intent(Settings.ACTION_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            context.startActivity(intent)
            result(true, "Android Settings khol di hain.")
        }.getOrElse { err ->
            result(false, "Android Settings open nahi ho sakin: ${err.localizedMessage ?: "Error"}")
        }
    }

    fun openInstalledApp(appQuery: String): JSONObject {
        val cleaned = appQuery.trim().lowercase(Locale.ROOT)
        if (cleaned.isBlank()) return result(false, "Kaunsi app kholni hai?")

        if (cleaned.contains("wifi") || cleaned.contains("wi-fi")) {
            return openWifiSettings()
        }
        if (cleaned == "settings" || cleaned == "setting" || cleaned.contains("phone setting") || cleaned.contains("system setting")) {
            return openDeviceSettings()
        }

        if (cleaned.contains("camera")) {
            val camIntent = Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (camIntent.resolveActivity(context.packageManager) != null) {
                context.startActivity(camIntent)
                return result(true, "Camera open kar raha hoon.")
            }
        }

        val knownPackages = mapOf(
            "youtube" to "com.google.android.youtube",
            "whatsapp" to "com.whatsapp",
            "chrome" to "com.android.chrome",
            "maps" to "com.google.android.apps.maps",
            "google maps" to "com.google.android.apps.maps",
            "spotify" to "com.spotify.music",
            "gmail" to "com.google.android.gm",
            "instagram" to "com.instagram.android",
            "settings" to "com.android.settings"
        )

        knownPackages.entries.firstOrNull { cleaned.contains(it.key) }?.let { (label, pkg) ->
            val launch = context.packageManager.getLaunchIntentForPackage(pkg)
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(launch)
                val nice = label.replaceFirstChar { it.uppercase() }
                return result(true, "$nice open kar diya hai.")
            }
            return result(false, "$appQuery is phone mein install nahi hai.")
        }

        val mainIntent = Intent(Intent.ACTION_MAIN, null).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val apps = context.packageManager.queryIntentActivities(mainIntent, 0)
        val matched = apps.firstOrNull { info ->
            val label = info.loadLabel(context.packageManager).toString().lowercase(Locale.ROOT)
            label == cleaned || label.contains(cleaned)
        } ?: return result(false, "App '$appQuery' is device par installed nahi mili.")

        val launch = context.packageManager.getLaunchIntentForPackage(matched.activityInfo.packageName)
            ?: return result(false, "'$appQuery' launch nahi ho saki.")

        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(launch)
        return result(true, "${matched.loadLabel(context.packageManager)} open kar diya hai.")
    }

    fun setTimer(seconds: Int, label: String): JSONObject {
        val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, seconds)
            putExtra(AlarmClock.EXTRA_MESSAGE, label)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return if (intent.resolveActivity(context.packageManager) != null) {
            context.startActivity(intent)
            result(true, "Timer set kar diya gaya hai: $label.")
        } else {
            result(false, "Is device par timer set karne ke liye Clock app nahi mili.")
        }
    }

    fun setAlarm(hour: Int, minute: Int, label: String): JSONObject {
        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, hour.coerceIn(0, 23))
            putExtra(AlarmClock.EXTRA_MINUTES, minute.coerceIn(0, 59))
            putExtra(AlarmClock.EXTRA_MESSAGE, label)
            putExtra(AlarmClock.EXTRA_SKIP_UI, false)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return if (intent.resolveActivity(context.packageManager) != null) {
            context.startActivity(intent)
            result(true, "Alarm screen khol di hai: %02d:%02d.".format(hour, minute))
        } else {
            result(false, "Alarm set karne ke liye Clock app nahi mili.")
        }
    }

    fun openDialer(phoneNumberOrName: String): JSONObject {
        val digits = phoneNumberOrName.filter { it.isDigit() || it == '+' }
        val uri = if (digits.isNotBlank()) Uri.parse("tel:$digits") else Uri.parse("tel:")
        val intent = Intent(Intent.ACTION_DIAL, uri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            context.startActivity(intent)
            result(true, "$phoneNumberOrName ke liye phone dialer khol diya hai.")
        } catch (e: Exception) {
            result(false, "Phone dialer open nahi ho saka: ${e.localizedMessage}")
        }
    }

    fun openWhatsAppDraft(recipient: String, message: String): JSONObject {
        val fullText = if (recipient.isNotBlank() && recipient != "Contact") {
            "Hi $recipient, $message".trim()
        } else {
            message
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            `package` = "com.whatsapp"
            putExtra(Intent.EXTRA_TEXT, fullText)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            context.startActivity(intent)
            result(true, "WhatsApp mein aapka draft message open kar diya hai.")
        } catch (_: Exception) {
            result(false, "Is device par WhatsApp install nahi hai.")
        }
    }

    fun openAssistantSettings(): Boolean {
        val primary = Intent(Settings.ACTION_VOICE_INPUT_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (primary.resolveActivity(context.packageManager) != null) {
            context.startActivity(primary)
            return true
        }
        val fallback = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)
        } else {
            Intent(Settings.ACTION_SETTINGS)
        }.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            context.startActivity(fallback)
            true
        }.getOrDefault(false)
    }

    fun openAppPermissions() {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", context.packageName, null)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    fun openBackgroundSettings() {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", context.packageName, null)
            }
        }.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    fun openOverlaySettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:${context.packageName}")
            ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            context.startActivity(intent)
        } else {
            openAppPermissions()
        }
    }

    fun openNotificationListenerSettings() {
        val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    fun openAccessibilitySettings(): Boolean {
        val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    private fun result(ok: Boolean, message: String): JSONObject {
        return JSONObject().apply {
            put("ok", ok)
            put("message", message)
        }
    }
}
