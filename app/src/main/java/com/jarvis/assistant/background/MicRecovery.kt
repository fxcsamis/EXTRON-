package com.jarvis.assistant.background

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.jarvis.assistant.ui.home.MainActivity

/**
 * Android 14+ refuses to start a microphone foreground service from the background unless the user just did
 * something (opened the app, tapped a notification action, ...). When that happens we cannot force the
 * microphone on, so we post a notification: tapping it IS the user action Android accepts, and it restarts the
 * microphone service with one tap.
 */
object MicRecovery {
    private const val CHANNEL = "arkitak_mic_recovery"
    private const val NOTIF_ID = 4711

    fun post(c: Context) {
        try {
            val app = c.applicationContext
            val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "ARKITAK microphone", NotificationManager.IMPORTANCE_HIGH))
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val open = PendingIntent.getActivity(
                app, 4711, Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP), flags
            )
            val start = PendingIntent.getForegroundService(
                app, 4712, Intent(app, JarvisConversationService::class.java).setAction(JarvisConversationService.ACTION_ENTER_STANDBY), flags
            )
            val n = NotificationCompat.Builder(app, CHANNEL)
                .setSmallIcon(com.jarvis.assistant.R.drawable.ic_stat_arkitak)
                .setContentTitle("ARKITAK-এর মাইক বন্ধ আছে")
                .setContentText("ট্যাপ করুন — মাইক আবার চালু হবে")
                .setContentIntent(open)
                .addAction(0, "মাইক চালু করুন", start)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .build()
            nm.notify(NOTIF_ID, n)
        } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("MicRecovery", e) }
    }

    fun clear(c: Context) {
        try { (c.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(NOTIF_ID) } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("MicRecovery", e) }
    }
}
