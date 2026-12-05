package com.rahul.airbridge.service

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.rahul.airbridge.network.AirBridgeClient

class NotificationMirrorService : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null || !AirBridgeClient.isConnected) return
        if (sbn.packageName == packageName) return

        val isCallNotification = sbn.notification.category == Notification.CATEGORY_CALL
        if (sbn.isOngoing && !isCallNotification) return

        val extras = sbn.notification.extras
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        if (title.isBlank() && text.isBlank()) return

        if (isCallNotification) {
            AirBridgeClient.sendCallEvent("ringing", title.ifBlank { text })
            return
        }

        val appLabel = try {
            val appInfo = packageManager.getApplicationInfo(sbn.packageName, 0)
            packageManager.getApplicationLabel(appInfo).toString()
        } catch (_: Exception) {
            sbn.packageName
        }

        AirBridgeClient.sendNotification(appLabel, title, text)
    }
}
