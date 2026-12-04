package com.jarvis.assistant.remote

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * Keeps [TelegramBridge] and Chat LLM alive independently of the ARKITAK voice/listening service.
 * Stopping or snoozing ARKITAK never stops or blocks [TelegramRemoteService] or its watchdog.
 *
 * Use [ensure] from anywhere: it starts the service when the remote is linked and ON, and stops it otherwise.
 */
class TelegramRemoteService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!TelegramRemote.isLinked(this) || !TelegramRemote.isEnabled(this)) {
            cancelWatchdog(this)
            TelegramBridge.stop()
            stopSelf()
            return START_NOT_STICKY
        }
        scheduleWatchdog(this)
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

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (TelegramRemote.isLinked(this) && TelegramRemote.isEnabled(this)) {
            scheduleWatchdog(this, delayMs = 1_500L)
            ensure(this)
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        TelegramBridge.stop()
        super.onDestroy()
    }

    internal fun buildNotification(): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        runCatching { nm.deleteNotificationChannel(LEGACY_CHANNEL) }
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "ARKITAK Telegram remote", NotificationManager.IMPORTANCE_DEFAULT).apply {
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            }
        )

        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(com.jarvis.assistant.R.drawable.ic_stat_arkitak)
            .setContentTitle("ARKITAK Telegram remote")
            .setContentText("Listening for your Telegram messages")
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()
    }

    companion object {
        private const val TAG = "TelegramRemoteService"
        private const val LEGACY_CHANNEL = "arkitak_telegram_remote"
        private const val CHANNEL = "arkitak_telegram_status"
        private const val NOTIF_ID = 7351
        private const val REQ_TELEGRAM_WATCHDOG = 7352
        const val WATCHDOG_INTERVAL_MS = 60_000L

        private fun watchdogPendingIntent(ctx: Context, flags: Int): PendingIntent? =
            PendingIntent.getBroadcast(
                ctx.applicationContext,
                REQ_TELEGRAM_WATCHDOG,
                Intent(ctx.applicationContext, TelegramWatchdogReceiver::class.java),
                flags or PendingIntent.FLAG_IMMUTABLE
            )

        fun scheduleWatchdog(ctx: Context, delayMs: Long = WATCHDOG_INTERVAL_MS) {
            val app = ctx.applicationContext
            if (!TelegramRemote.isLinked(app) || !TelegramRemote.isEnabled(app)) return
            try {
                val am = app.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
                val pi = watchdogPendingIntent(app, PendingIntent.FLAG_UPDATE_CURRENT) ?: return
                am.setAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    SystemClock.elapsedRealtime() + delayMs.coerceAtLeast(1_000L),
                    pi
                )
            } catch (e: Exception) {
                Log.w(TAG, "scheduleWatchdog failed: ${e.message}")
            }
        }

        fun cancelWatchdog(ctx: Context) {
            val app = ctx.applicationContext
            try {
                val am = app.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
                val pi = watchdogPendingIntent(app, PendingIntent.FLAG_NO_CREATE)
                if (pi != null) {
                    am.cancel(pi)
                    pi.cancel()
                }
            } catch (e: Exception) {
                Log.w(TAG, "cancelWatchdog failed: ${e.message}")
            }
        }

        fun isWatchdogScheduled(ctx: Context): Boolean =
            watchdogPendingIntent(ctx, PendingIntent.FLAG_NO_CREATE) != null

        /** Starts or stops the listener to match the saved settings (linked + ON), independent of ARKITAK voice state. */
        fun ensure(ctx: Context) {
            val app = ctx.applicationContext
            try {
                if (TelegramRemote.isLinked(app) && TelegramRemote.isEnabled(app)) {
                    scheduleWatchdog(app)
                    try {
                        ContextCompat.startForegroundService(app, Intent(app, TelegramRemoteService::class.java))
                    } catch (e: Exception) {
                        // Background start refused by Android: poll from the app process instead of not at all.
                        Log.w(TAG, "foreground start refused (${e.message}); polling without the service")
                        TelegramBridge.start(app)
                    }
                } else {
                    cancelWatchdog(app)
                    TelegramBridge.stop()
                    app.stopService(Intent(app, TelegramRemoteService::class.java))
                }
            } catch (e: Exception) {
                Log.w(TAG, "ensure failed: ${e.message}")
            }
        }
    }
}

/**
 * Independent 1-minute watchdog for Telegram remote / Chat LLM.
 * Deliberately ignores ARKITAK stop/snooze flags so stopping ARKITAK never silences Telegram Chat LLM.
 */
class TelegramWatchdogReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        TelegramRemoteService.ensure(context)
    }
}
