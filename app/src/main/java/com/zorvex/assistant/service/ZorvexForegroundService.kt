package com.zorvex.assistant.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.zorvex.assistant.MainActivity
import com.zorvex.assistant.R
import com.zorvex.assistant.security.SecureConfigStore
import com.zorvex.assistant.voice.WakeWordEngine

class ZorvexForegroundService : Service() {

    private var wakeWordEngine: WakeWordEngine? = null
    private lateinit var configStore: SecureConfigStore

    override fun onCreate() {
        super.onCreate()
        configStore = SecureConfigStore(this)
        createChannel()

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            isRunning = false
            isWakeWordActive = false
            stopSelf()
            return
        }

        val notification = buildNotification(wakeActive = false)
        val started = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (_: SecurityException) {
            false
        }

        if (!started) {
            isRunning = false
            isWakeWordActive = false
            stopSelf()
            return
        }

        isRunning = true
        wakeWordEngine = WakeWordEngine(
            context = this,
            onWakeWordDetected = { phrase ->
                val launchIntent = Intent(this, MainActivity::class.java).apply {
                    action = MainActivity.ACTION_WAKE_WORD_TRIGGERED
                    putExtra(EXTRA_WAKE_PHRASE, phrase)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
                startActivity(launchIntent)
            },
            onStateChanged = { active, statusText ->
                isWakeWordActive = active
                lastStatusText = statusText
                updateNotification(active)
                stateListener?.invoke()
            }
        )
        stateListener?.invoke()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!isRunning) {
            stopSelf()
            return START_NOT_STICKY
        }

        when (intent?.action) {
            ACTION_START_WAKE_WORD -> {
                val (ok, msg) = wakeWordEngine?.start() ?: (false to "Wake word engine unavailable")
                isWakeWordActive = ok
                lastStatusText = msg
                if (!ok) {
                    configStore.setWakeWordEnabled(false)
                }
                updateNotification(ok)
                stateListener?.invoke()
            }
            ACTION_STOP_WAKE_WORD -> {
                wakeWordEngine?.stop()
                isWakeWordActive = false
                lastStatusText = "Wake word stopped"
                updateNotification(false)
                stateListener?.invoke()
                if (!configStore.isBackgroundEnabled()) {
                    stopSelf()
                    return START_NOT_STICKY
                }
            }
            ACTION_PAUSE_WAKE_WORD -> {
                wakeWordEngine?.pauseForActiveSpeech()
            }
            ACTION_RESUME_WAKE_WORD -> {
                if (configStore.isWakeWordEnabled()) {
                    wakeWordEngine?.resumeAfterActiveSpeech()
                }
            }
            ACTION_STOP_SERVICE -> {
                wakeWordEngine?.stop()
                isWakeWordActive = false
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                // Default / ACTION_START_BACKGROUND or OS restart
                if (configStore.isWakeWordEnabled() && wakeWordEngine?.isRunning() != true) {
                    val (ok, msg) = wakeWordEngine?.start() ?: (false to "Wake word engine unavailable")
                    isWakeWordActive = ok
                    lastStatusText = msg
                    updateNotification(ok)
                } else {
                    updateNotification(isWakeWordActive)
                }
                stateListener?.invoke()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        wakeWordEngine?.stop()
        wakeWordEngine = null
        isWakeWordActive = false
        isRunning = false
        lastStatusText = "Background service stopped"
        stateListener?.invoke()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.foreground_channel_name),
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }
    }

    private fun updateNotification(wakeActive: Boolean) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.notify(NOTIFICATION_ID, buildNotification(wakeActive))
    }

    private fun buildNotification(wakeActive: Boolean): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = Intent(this, ZorvexForegroundService::class.java).apply {
            action = ACTION_STOP_SERVICE
        }
        val stopPending = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val title = if (wakeActive) {
            "ZORVEX · Wake Word Mic Active"
        } else {
            getString(R.string.foreground_notification_title)
        }
        val body = if (wakeActive) {
            "Foreground microphone listening for 'Hey ZORVEX' while screen is on"
        } else {
            getString(R.string.foreground_notification_text)
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_zorvex_orb)
            .setContentTitle(title)
            .setContentText(body)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .addAction(0, "Stop", stopPending)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "zorvex_assistant_channel"
        private const val NOTIFICATION_ID = 401

        const val ACTION_START_BACKGROUND = "com.zorvex.assistant.ACTION_START_BACKGROUND"
        const val ACTION_START_WAKE_WORD = "com.zorvex.assistant.ACTION_START_WAKE_WORD"
        const val ACTION_STOP_WAKE_WORD = "com.zorvex.assistant.ACTION_STOP_WAKE_WORD"
        const val ACTION_PAUSE_WAKE_WORD = "com.zorvex.assistant.ACTION_PAUSE_WAKE_WORD"
        const val ACTION_RESUME_WAKE_WORD = "com.zorvex.assistant.ACTION_RESUME_WAKE_WORD"
        const val ACTION_STOP_SERVICE = "com.zorvex.assistant.ACTION_STOP_SERVICE"
        const val EXTRA_WAKE_PHRASE = "extra_wake_phrase"

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var isWakeWordActive: Boolean = false
            private set

        @Volatile
        var lastStatusText: String = "Stopped"
            private set

        @Volatile
        var stateListener: (() -> Unit)? = null

        fun sendAction(context: Context, action: String) {
            val intent = Intent(context, ZorvexForegroundService::class.java).apply {
                this.action = action
            }
            if (action == ACTION_STOP_SERVICE || action == ACTION_STOP_WAKE_WORD ||
                action == ACTION_PAUSE_WAKE_WORD || action == ACTION_RESUME_WAKE_WORD
            ) {
                if (!isRunning) return
                context.startService(intent)
                return
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ContextCompat.startForegroundService(context, intent)
            } else {
                context.startService(intent)
            }
        }
    }
}
