package com.jarvis.assistant.offline

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.jarvis.assistant.background.JarvisConversationService
import com.jarvis.assistant.background.KeepAlive
import com.jarvis.assistant.remote.TelegramRemoteService
import com.jarvis.assistant.util.PermissionHelper
import com.jarvis.assistant.util.Swallow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Low-power interactive Sleep Mode:
 * - Shuts down ONLY microphone, Vosk wake listener, floating avatar overlay, and high-power locks/loops
 *   (PARTIAL_WAKE_LOCK, WiFi lock, thermal polling loop, active screen capture, gaming monitor overlay).
 * - Keeps all core background engines online and warm (Telegram remote, Accessibility/Guardian,
 *   Life Monitor, Scheduled Tasks, SMS remote, TerminalHub, Shizuku, LongMemory) so Telegram
 *   commands run immediately and super-fast without waking mic or avatar.
 *
 * Distinct from [OfflineMode], which turns off ARKITAK completely via [KeepAlive.startSnooze].
 */
object SleepMode {

    private const val TAG = "SleepMode"
    private const val PREFS = "arkitak_sleep"
    private const val K_SLEEPING = "sleep_active"
    private const val K_UNTIL = "sleep_until"
    private const val REQ_WAKE = 7351

    private val _isSleepingFlow = MutableStateFlow(false)
    val isSleepingFlow: StateFlow<Boolean> = _isSleepingFlow.asStateFlow()

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun until(c: Context): Long = if (isSleeping(c)) prefs(c).getLong(K_UNTIL, 0L) else 0L

    fun isSleeping(c: Context): Boolean {
        val sp = prefs(c)
        val active = sp.getBoolean(K_SLEEPING, false)
        if (!active) {
            if (_isSleepingFlow.value) _isSleepingFlow.value = false
            return false
        }
        val until = sp.getLong(K_UNTIL, 0L)
        if (until > 0L && until <= System.currentTimeMillis()) {
            endSilent(c)
            return false
        }
        if (!_isSleepingFlow.value) _isSleepingFlow.value = true
        return true
    }

    fun refreshFlow(c: Context): Boolean = isSleeping(c)

    fun untilText(c: Context): String {
        val u = until(c)
        return if (u > 0L) {
            SimpleDateFormat("hh:mm a", Locale.getDefault()).format(Date(u))
        } else {
            "আবার জাগানো না পর্যন্ত"
        }
    }

    /**
     * Persists Sleep Mode state, clears [OfflineMode] silently if active (mutually exclusive),
     * and schedules timed auto-wake if [durationMs] > 0.
     * Returns the scheduled wake timestamp (epoch ms), or 0L for indefinite sleep.
     */
    fun markSleepState(c: Context, durationMs: Long = 0L): Long {
        val app = c.applicationContext
        OfflineMode.endSilent(app)
        KeepAlive.setUserStopped(app, false)
        val clamped = durationMs.coerceAtLeast(0L)
        val until = if (clamped > 0L) System.currentTimeMillis() + clamped else 0L
        prefs(app).edit()
            .putBoolean(K_SLEEPING, true)
            .putLong(K_UNTIL, until)
            .apply()
        _isSleepingFlow.value = true
        if (clamped > 0L) {
            scheduleWakeAlarm(app, clamped)
        } else {
            cancelWakeAlarm(app)
        }
        return until
    }

    /**
     * Enters Sleep Mode cleanly: marks state, keeps [JarvisConversationService] in low-power
     * Sleep Mode (mic/avatar/locks OFF, background engines ON), and ensures Telegram bridge stays warm.
     */
    fun enter(c: Context, durationMs: Long = 0L): Long {
        val app = c.applicationContext
        val until = markSleepState(app, durationMs)
        val intent = Intent(app, JarvisConversationService::class.java)
            .setAction(JarvisConversationService.ACTION_ENTER_SLEEP)
            .putExtra(JarvisConversationService.EXTRA_SLEEP_DURATION_MS, durationMs.coerceAtLeast(0L))
        try {
            ContextCompat.startForegroundService(app, intent)
        } catch (e: Exception) {
            Log.w(TAG, "startForegroundService for ACTION_ENTER_SLEEP failed: ${e.message}")
            try {
                app.startService(intent)
            } catch (e2: Exception) {
                Log.w(TAG, "startService fallback for ACTION_ENTER_SLEEP failed: ${e2.message}")
            }
        }
        try {
            TelegramRemoteService.ensure(app)
        } catch (e: Exception) {
            Swallow.log(TAG, e)
        }
        KeepAlive.scheduleWatchdog(app)
        return until
    }

    /** Exits Sleep Mode and wakes ARKITAK (active conversation if [startVoice], else wake standby). */
    fun wake(c: Context, startVoice: Boolean = true) {
        val app = c.applicationContext
        endSilent(app)
        KeepAlive.setUserStopped(app, false)
        val wakeToVoice = startVoice && PermissionHelper.hasRecordAudioPermission(app)
        val intent = Intent(app, JarvisConversationService::class.java)
            .setAction(JarvisConversationService.ACTION_EXIT_SLEEP)
            .putExtra(JarvisConversationService.EXTRA_WAKE_TO_VOICE, wakeToVoice)
        try {
            if (wakeToVoice || PermissionHelper.hasRecordAudioPermission(app)) {
                ContextCompat.startForegroundService(app, intent)
            } else {
                app.startService(intent)
            }
        } catch (e: Exception) {
            Log.w(TAG, "wake startForegroundService failed: ${e.message}")
            try {
                app.startService(intent)
            } catch (e2: Exception) {
                Swallow.log(TAG, e2)
            }
        }
        KeepAlive.scheduleWatchdog(app)
    }

    /** Clears persisted Sleep Mode flags & alarms silently without starting voice. */
    fun endSilent(c: Context) {
        val app = c.applicationContext
        prefs(app).edit()
            .remove(K_SLEEPING)
            .remove(K_UNTIL)
            .apply()
        _isSleepingFlow.value = false
        cancelWakeAlarm(app)
    }

    /** Restores timed sleep alarm or handles expired sleep timer across device reboots. */
    fun resumeAfterBoot(c: Context) {
        val app = c.applicationContext
        val sp = prefs(app)
        if (!sp.getBoolean(K_SLEEPING, false)) {
            _isSleepingFlow.value = false
            return
        }
        val until = sp.getLong(K_UNTIL, 0L)
        if (until == 0L) {
            _isSleepingFlow.value = true
            return
        }
        val left = until - System.currentTimeMillis()
        if (left > 0L) {
            _isSleepingFlow.value = true
            scheduleWakeAlarm(app, left)
        } else {
            endSilent(app)
        }
    }

    private fun wakeIntent(c: Context): PendingIntent =
        PendingIntent.getBroadcast(
            c.applicationContext,
            REQ_WAKE,
            Intent(c.applicationContext, SleepWakeReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun scheduleWakeAlarm(c: Context, delayMs: Long) {
        try {
            val am = c.applicationContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val trigger = SystemClock.elapsedRealtime() + delayMs.coerceAtLeast(1_000L)
            val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()
            if (canExact) {
                am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, trigger, wakeIntent(c))
            } else {
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, trigger, wakeIntent(c))
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not schedule Sleep Mode auto-wake alarm: ${e.message}")
        }
    }

    private fun cancelWakeAlarm(c: Context) {
        try {
            (c.applicationContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager)
                ?.cancel(wakeIntent(c))
        } catch (e: Exception) {
            Swallow.log(TAG, e)
        }
    }
}

/** Alarm receiver fired when a timed Sleep Mode duration finishes. */
class SleepWakeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        SleepMode.wake(context, startVoice = PermissionHelper.hasRecordAudioPermission(context))
    }
}
