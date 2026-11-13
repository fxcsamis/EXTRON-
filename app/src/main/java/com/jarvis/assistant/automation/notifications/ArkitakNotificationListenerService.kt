package com.jarvis.assistant.automation.notifications

import androidx.core.app.NotificationCompat
import android.app.Notification
import android.content.Context
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log

/**
 * Watches notifications from a fixed list of chat/social apps (WhatsApp, Messenger, Facebook, Instagram,
 * Twitter, Telegram) and keeps the currently-unread ones in [UnreadMessageStore], so ARKITAK can read them
 * out on request ("Messenger-e ja notun SMS esheche shegula bolo"). It never opens, reads, or automates
 * anything inside those apps -- only the notification text Android already shows on the lock screen / status
 * bar. Needs the user to turn on Notification access for ARKITAK once; does nothing until then.
 */
class ArkitakNotificationListenerService : NotificationListenerService() {

    companion object {
        private const val TAG = "ArkitakNotifListener"

        /** The connected listener, or null while Notification access is off. */
        @Volatile var instance: ArkitakNotificationListenerService? = null

        fun isEnabled(context: Context): Boolean = try {
            val enabled = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners").orEmpty()
            enabled.contains(context.packageName)
        } catch (_: Exception) {
            false
        }

        fun openSettings(context: Context) {
            try {
                context.startActivity(
                    android.content.Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("ArkitakNotificationListenerService", e) }
        }
    }

    override fun onListenerDisconnected() {
        instance = null
        super.onListenerDisconnected()
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        try { com.jarvis.assistant.longmem.ChatProxy.restore(applicationContext) } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("ArkitakNotificationListenerService", e) }
        try {
            activeNotifications?.forEach { handle(it) }
        } catch (e: Exception) {
            Log.w(TAG, "could not read existing notifications: ${e.message}")
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        handle(sbn)
        try { com.jarvis.assistant.longmem.ChatProxy.onNotification(applicationContext, sbn) } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("ArkitakNotificationListenerService", e) }
        try { com.jarvis.assistant.call.CallAssistant.onVoipNotification(applicationContext, sbn) } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("ArkitakNotificationListenerService", e) }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        UnreadMessageStore.remove(sbn.packageName, sbn.key)
    }

    private fun handle(sbn: StatusBarNotification) {
        val appName = UnreadMessageStore.APP_LABELS[sbn.packageName] ?: return
        if (sbn.notification.extras.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION, false) &&
            sbn.notification.group != null && sbn.isGroup && sbn.notification.flags and Notification.FLAG_GROUP_SUMMARY != 0
        ) {
            return // the group summary line duplicates the individual messages; skip it
        }
        val extras = sbn.notification.extras

        val lastMessaging = try {
            androidx.core.app.NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(sbn.notification)?.messages?.lastOrNull()
        } catch (_: Throwable) {
            null
        }

        val sender: String
        val text: String
        if (lastMessaging != null) {
            sender = lastMessaging.person?.name?.toString()?.ifBlank { null }
                ?: extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
            text = lastMessaging.text?.toString().orEmpty()
        } else {
            sender = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
            text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        }
        if (sender.isBlank()) return
        UnreadMessageStore.put(sbn.packageName, appName, sbn.key, sender, text, sbn.postTime)
    }
}
