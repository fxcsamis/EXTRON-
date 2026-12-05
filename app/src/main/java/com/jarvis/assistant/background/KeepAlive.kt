package com.jarvis.assistant.background

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.jarvis.assistant.ui.home.MainActivity
import com.jarvis.assistant.util.PermissionHelper

/**
 * Keeps ARKITAK listening in the background as long as Android allows:
 *  - asks for the battery-optimization exemption (the biggest cause of background kills),
 *  - a watchdog alarm that restarts the service if the system killed it,
 *  - restart after reboot / app update,
 *  - if Android refuses to start the microphone service from the background (Android 14-16 rules),
 *    a "Tap to start" notification is shown instead of failing silently.
 */
object KeepAlive {

    private const val TAG = "KeepAlive"
    private const val PREFS = "keepalive"
    private const val KEY_STOPPED = "user_stopped"
    private const val CHANNEL_ID = "arkitak_keepalive"
    private const val NOTIFICATION_ID = 4107
    private const val REQ_WATCHDOG = 7001
    private const val REQ_SNOOZE = 7002
    private const val KEY_SNOOZE_UNTIL = "snooze_until"

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun setUserStopped(c: Context, stopped: Boolean) {
        prefs(c).edit().putBoolean(KEY_STOPPED, stopped).apply()
    }

    fun isUserStopped(c: Context): Boolean = prefs(c).getBoolean(KEY_STOPPED, false)

    // ------------------------------------------------------------------ silent-kill detection
    private const val KEY_ALIVE = "service_alive"
    private const val KEY_LAST_KILL_POPUP = "last_kill_popup"

    /** The listening service sets this when it starts and clears it when it ends on purpose. If it is still set while the service is gone, Android killed it. */
    fun markServiceAlive(c: Context, alive: Boolean) {
        prefs(c).edit().putBoolean(KEY_ALIVE, alive).apply()
    }

    fun wasKilledSilently(c: Context): Boolean =
        prefs(c).getBoolean(KEY_ALIVE, false) &&
            !JarvisConversationService.isServiceRunning() &&
            !isUserStopped(c) &&
            !isSnoozed(c) &&
            !com.jarvis.assistant.offline.SleepMode.isSleeping(c)

    /** Records (and, at most once per 10 minutes, shows a popup for) a silent kill, with the likely reasons that can be checked. */
    fun reportSilentKill(c: Context) {
        val app = c.applicationContext
        val reasons = ArrayList<String>()
        if (!isIgnoringBatteryOptimizations(app)) reasons += "Battery optimization is ON for ARKITAK (Settings > Apps > ARKITAK > Battery > Unrestricted)."
        if (!PermissionHelper.hasRecordAudioPermission(app)) reasons += "Microphone permission is off."
        if (!PermissionHelper.hasOverlayPermission(app)) reasons += "'Display over other apps' is off, so Android 14+ may refuse to restart the microphone service from the background."
        if (reasons.isEmpty()) reasons += "No setting problem found: the phone's own battery/RAM manager (OEM) most likely stopped the service. Lock ARKITAK in Recents and allow Auto-start / Background activity."
        val text = "The ARKITAK listening service was stopped by Android while it was supposed to run.\n" + reasons.joinToString("\n") { "• $it" }
        com.jarvis.assistant.util.ErrorLog.record(app, "ServiceKilled", text, silent = true)
        val last = prefs(app).getLong(KEY_LAST_KILL_POPUP, 0L)
        if (System.currentTimeMillis() - last > 10 * 60 * 1000L) {
            prefs(app).edit().putLong(KEY_LAST_KILL_POPUP, System.currentTimeMillis()).apply()
            com.jarvis.assistant.ui.popup.DiagnosticsPopup.show(app, "Background service was killed", text)
        }
    }

    fun isIgnoringBatteryOptimizations(c: Context): Boolean = try {
        (c.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(c.packageName)
    } catch (e: Exception) {
        false
    }

    @SuppressLint("BatteryLife")
    fun batteryOptimizationIntent(c: Context): Intent =
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
            .setData(Uri.parse("package:${c.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    // ------------------------------------------------------------------ snooze ("stay off for N hours")

    fun snoozeUntil(c: Context): Long = prefs(c).getLong(KEY_SNOOZE_UNTIL, 0L)

    fun isSnoozed(c: Context): Boolean = snoozeUntil(c) > System.currentTimeMillis()

    private fun snoozeIntent(c: Context): PendingIntent =
        PendingIntent.getBroadcast(
            c.applicationContext, REQ_SNOOZE,
            Intent(c.applicationContext, SnoozeWakeReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun scheduleSnoozeWake(c: Context, delayMs: Long) {
        try {
            val am = c.applicationContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val trigger = SystemClock.elapsedRealtime() + delayMs.coerceAtLeast(1_000L)
            val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()
            if (canExact) {
                am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, trigger, snoozeIntent(c))
            } else {
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, trigger, snoozeIntent(c))
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not schedule snooze wake-up: ${e.message}")
        }
    }

    /** ARKITAK stays off (no 1-minute restarts) for [durationMs], then wakes itself. Returns the wake-up time. */
    fun startSnooze(c: Context, durationMs: Long): Long {
        com.jarvis.assistant.offline.SleepMode.endSilent(c)
        val until = System.currentTimeMillis() + durationMs
        prefs(c).edit().putLong(KEY_SNOOZE_UNTIL, until).apply()
        cancelWatchdog(c)
        scheduleSnoozeWake(c, durationMs)
        return until
    }

    fun endSnooze(c: Context) {
        prefs(c).edit().remove(KEY_SNOOZE_UNTIL).apply()
        try {
            (c.applicationContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager)?.cancel(snoozeIntent(c))
        } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("KeepAlive", e) }
    }

    /** After a reboot the alarm is gone: set it again for the remaining time, or finish an expired snooze. */
    fun resumeSnoozeAfterBoot(c: Context) {
        val left = snoozeUntil(c) - System.currentTimeMillis()
        if (left > 0L) scheduleSnoozeWake(c, left) else if (snoozeUntil(c) != 0L) endSnooze(c)
    }

    private fun watchdogIntent(c: Context): PendingIntent =
        PendingIntent.getBroadcast(
            c.applicationContext, REQ_WATCHDOG,
            Intent(c.applicationContext, WatchdogReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    /** How often the watchdog checks that the listener is alive (Doze may stretch this when the phone is idle). */
    const val WATCHDOG_INTERVAL_MS = 60_000L

    fun scheduleWatchdog(c: Context, delayMs: Long = WATCHDOG_INTERVAL_MS) {
        if (isSnoozed(c)) return
        try {
            val am = c.applicationContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            am.setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + delayMs,
                watchdogIntent(c)
            )
        } catch (e: Exception) {
            Log.w(TAG, "Could not schedule watchdog: ${e.message}")
        }
    }

    fun cancelWatchdog(c: Context) {
        try {
            val am = c.applicationContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            am.cancel(watchdogIntent(c))
        } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("KeepAlive", e) }
    }

    /** Starts the listening service if it is not running (unless the user stopped it on purpose). */
    fun ensureRunning(c: Context, reason: String): Boolean {
        if (isUserStopped(c)) return false
        if (isSnoozed(c)) return false
        if (JarvisConversationService.isServiceRunning()) return true
        if (com.jarvis.assistant.offline.SleepMode.isSleeping(c)) {
            return startSleepService(c, reason)
        }
        return startWithAction(c, reason, JarvisConversationService.ACTION_ENTER_STANDBY)
    }

    private fun startSleepService(c: Context, reason: String): Boolean {
        return try {
            ContextCompat.startForegroundService(
                c.applicationContext,
                Intent(c.applicationContext, JarvisConversationService::class.java)
                    .setAction(JarvisConversationService.ACTION_ENTER_SLEEP)
            )
            Log.i(TAG, "Sleep service restored ($reason)")
            true
        } catch (e: Exception) {
            Log.w(TAG, "Could not restore Sleep Mode service from background ($reason): ${e.message}")
            false
        }
    }

    /**
     * A "stay off for N hours" period has ended: wake ARKITAK up for real (mic on, avatar overlay,
     * a short "welcome back"), not just silent wake-word standby.
     */
    fun activateAfterSnooze(c: Context, reason: String): Boolean {
        setUserStopped(c, false)
        if (JarvisConversationService.isSessionOn.value) return true
        return startWithAction(c, reason, JarvisConversationService.ACTION_WELCOME_BACK)
    }

    private fun startWithAction(c: Context, reason: String, action: String): Boolean {
        if (!PermissionHelper.hasRecordAudioPermission(c)) return false
        return try {
            ContextCompat.startForegroundService(
                c.applicationContext,
                Intent(c.applicationContext, JarvisConversationService::class.java).setAction(action)
            )
            Log.i(TAG, "Service started ($reason, $action)")
            true
        } catch (e: Exception) {
            Log.w(TAG, "Android refused to start the service from the background ($reason): ${e.message}")
            notifyTapToStart(c)
            false
        }
    }

    private fun notifyTapToStart(c: Context) {
        try {
            val app = c.applicationContext
            val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "ARKITAK restart", NotificationManager.IMPORTANCE_HIGH)
            )

            val open = PendingIntent.getActivity(
                app, 0,
                Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val n = NotificationCompat.Builder(app, CHANNEL_ID)
                .setSmallIcon(com.jarvis.assistant.R.drawable.ic_stat_arkitak)
                .setContentTitle("ARKITAK stopped listening")
                .setContentText("Tap to start ARKITAK again.")
                .setContentIntent(open)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .build()
            NotificationManagerCompat.from(app).notify(NOTIFICATION_ID, n)
        } catch (e: Exception) {
            Log.w(TAG, "Could not show restart notification: ${e.message}")
        }
    }
}

/** Fires every ~1 minute: restarts the service if the system killed it. */
class WatchdogReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (KeepAlive.wasKilledSilently(context)) KeepAlive.reportSilentKill(context)
        KeepAlive.ensureRunning(context, "watchdog")
        com.jarvis.assistant.remote.TelegramRemoteService.ensure(context)
        com.jarvis.assistant.lifemonitor.ActivityMonitoringEngine.syncIfStaleInBackground(context)
        if (!KeepAlive.isUserStopped(context)) KeepAlive.scheduleWatchdog(context)
    }
}

/** Restarts Panic Mode on Direct Boot and ARKITAK/Telegram after unlock, reboot, or app update. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val unlocked = try {
            (context.getSystemService(Context.USER_SERVICE) as? android.os.UserManager)?.isUserUnlocked ?: true
        } catch (_: Exception) { true }

        when (action) {
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON" -> {
                if (!unlocked) {
                    com.jarvis.assistant.panic.PanicController.restoreOnBoot(context, lockedBoot = true)
                    return
                }
                restoreAfterUnlock(context)
            }
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_USER_UNLOCKED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                if (!unlocked) {
                    com.jarvis.assistant.panic.PanicController.restoreOnBoot(context, lockedBoot = true)
                    return
                }
                restoreAfterUnlock(context)
            }
        }
    }

    private fun restoreAfterUnlock(context: Context) {
        try { com.jarvis.assistant.JarvisApp.instance.ensureInit() } catch (e: Throwable) { com.jarvis.assistant.util.Swallow.log("BootReceiver", e) }
        Thread {
            try { com.jarvis.assistant.data.memory.DeviceKnowledgeStore.reconcileDeltas(context.applicationContext) } catch (_: Throwable) {}
            try {
                val appPrefs = com.jarvis.assistant.JarvisApp.instance.preferences
                com.jarvis.assistant.audio.auth.VoiceCryptoStore.initializeOnStartup(context.applicationContext, appPrefs)
                com.jarvis.assistant.audio.auth.VoiceTrainingSessionManager.isTrainingActive(context.applicationContext)
            } catch (_: Throwable) {}
        }.start()
        com.jarvis.assistant.panic.PanicController.restoreOnBoot(context, lockedBoot = false)
        com.jarvis.assistant.thermal.ThermalGuard.ensureScheduled(context)
        KeepAlive.resumeSnoozeAfterBoot(context)
        com.jarvis.assistant.offline.SleepMode.resumeAfterBoot(context)
        KeepAlive.ensureRunning(context, "boot")
        if (!KeepAlive.isUserStopped(context)) KeepAlive.scheduleWatchdog(context)
        com.jarvis.assistant.remote.TelegramRemoteService.ensure(context)
        Thread {
            try {
                kotlinx.coroutines.runBlocking {
                    com.jarvis.assistant.lifemonitor.SmartRoutineScheduler.rescheduleAllAlarms(context.applicationContext)
                    com.jarvis.assistant.automation.scheduler.ScheduledTaskManager.rescheduleActiveOnBoot(context.applicationContext)
                    com.jarvis.assistant.gaming.GamingModeEngine.getInstance(context.applicationContext).recoverAfterRebootIfNeeded()
                    com.arkitak.guardian.scheduler.GuardianScheduler.rescheduleAll(context.applicationContext)
                }
            } catch (_: Throwable) {}
        }.start()
    }
}

/** The snooze time is over: ARKITAK wakes itself and the 1-minute restart cycle starts again from zero. */
class SnoozeWakeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        KeepAlive.endSnooze(context)
        KeepAlive.activateAfterSnooze(context, "snooze-ended")
        KeepAlive.scheduleWatchdog(context)
    }
}
