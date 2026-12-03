package com.zorvex.assistant.service

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import org.json.JSONArray
import org.json.JSONObject

class ZorvexNotificationListenerService : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        statusListener?.invoke()
    }

    override fun onListenerDisconnected() {
        instance = null
        statusListener?.invoke()
        super.onListenerDisconnected()
    }

    fun getRecentSummaryJson(): String {
        val list: Array<StatusBarNotification> = runCatching { activeNotifications }.getOrNull() ?: emptyArray()
        val arr = JSONArray()
        list.take(10).forEach { sbn ->
            val extras = sbn.notification.extras
            val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
            val text = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
            if (title.isNotBlank() || text.isNotBlank()) {
                arr.put(JSONObject().apply {
                    put("app", sbn.packageName)
                    put("title", title)
                    put("preview", text.take(80))
                })
            }
        }
        return arr.toString()
    }

    companion object {
        @Volatile
        var instance: ZorvexNotificationListenerService? = null
            private set

        @Volatile
        var statusListener: (() -> Unit)? = null
    }
}
