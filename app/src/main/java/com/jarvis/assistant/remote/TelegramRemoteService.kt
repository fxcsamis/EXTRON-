package com.jarvis.assistant.remote

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * Keeps [TelegramBridge] alive while ARKITAK is in the background. Without a foreground service Android freezes the
 * process soon after the screen turns off and the bot would stop answering.
 *
 * Use [ensure] from anywhere: it starts the service when the remote is linked and ON, and stops it otherwise.
 */
class TelegramRemoteService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!TelegramRemote.isLinked(this) || !TelegramRemote.isEnabled(this)) {
            TelegramBridge.stop()
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            val n = buildNotification()
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIF_ID, n)
            }
        } catch (e: Exception) {
            // Could not become a foreground service (e.g. started from the background). The loop still runs while
            // the app process is alive, so keep going instead of failing silently.
            Log.w(TAG, "startForeground failed: ${e.message}")
        }
        TelegramBridge.start(this)
        return START_STICKY
    }

    override fun onDestroy() {
        TelegramBridge.stop()
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "ARKITAK Telegram remote", NotificationManager.IMPORTANCE_MIN))

        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("ARKITAK Telegram remote")
            .setContentText("Listening for your Telegram messages")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .build()
    }

    companion object {
        private const val TAG = "TelegramRemoteService"
        private const val CHANNEL = "arkitak_telegram_remote"
        private const val NOTIF_ID = 7351

        /** Starts or stops the listener to match the saved settings (linked + ON). */
        fun ensure(ctx: Context) {
            val app = ctx.applicationContext
            try {
                if (TelegramRemote.isLinked(app) && TelegramRemote.isEnabled(app)) {
                    try {
                        ContextCompat.startForegroundService(app, Intent(app, TelegramRemoteService::class.java))
                    } catch (e: Exception) {
                        // Background start refused by Android: poll from the app process instead of not at all.
                        Log.w(TAG, "foreground start refused (${e.message}); polling without the service")
                        TelegramBridge.start(app)
                    }
                } else {
                    TelegramBridge.stop()
                    app.stopService(Intent(app, TelegramRemoteService::class.java))
                }
            } catch (e: Exception) {
                Log.w(TAG, "ensure failed: ${e.message}")
            }
        }
    }
}
