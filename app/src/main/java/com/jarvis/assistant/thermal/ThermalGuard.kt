package com.jarvis.assistant.thermal

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.jarvis.assistant.background.JarvisConversationService
import com.jarvis.assistant.background.KeepAlive
import com.jarvis.assistant.thermal.ThermalMonitor.Level
import com.jarvis.assistant.util.PowerSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The cooling system. It is checked every ~15 s while ARKITAK runs and every ~1 min by an alarm even when
 * ARKITAK is not running (as long as the app was not force-stopped).
 *
 * Flow: phone gets hot -> alert popup + voice -> user answers within 30 s (cool / wait / clean everything
 * else / switch off) -> if there is no answer ARKITAK decides on its own -> cooling mode runs until the
 * phone has cooled down; if it stays dangerously hot, ARKITAK escalates and may switch the phone off.
 */
object ThermalGuard {

    private const val TAG = "ThermalGuard"
    private const val PREFS = "thermal_guard"
    private const val K_STATE = "state"
    private const val K_UNTIL = "until"
    private const val K_SINCE = "cooling_since"
    private const val K_COOLDOWN = "cooldown_until"
    private const val K_ESCALATED = "escalated"
    private const val REQ_ALARM = 7101

    const val ALERT_WINDOW_MS = 30_000L
    private const val WAIT_MS = 10 * 60_000L
    private const val COOLDOWN_MS = 5 * 60_000L
    private const val ESCALATE_AFTER_MS = 2 * 60_000L
    private const val SHUTDOWN_AFTER_MS = 90_000L
    private const val COOLING_MAX_MS = 20 * 60_000L

    private enum class State { IDLE, ALERTING, WAITING, COOLING, PROTECTING }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val busy = AtomicBoolean(false)

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun getState(c: Context): State = try {
        State.valueOf(prefs(c).getString(K_STATE, null) ?: "IDLE")
    } catch (_: Exception) {
        State.IDLE
    }

    private fun setState(c: Context, s: State, until: Long = 0L, escalated: Boolean = false, cooldownUntil: Long? = null) {
        val e = prefs(c).edit()
        e.putString(K_STATE, s.name)
        e.putLong(K_UNTIL, until)
        if (s == State.COOLING) {
            e.putLong(K_SINCE, System.currentTimeMillis())
            e.putBoolean(K_ESCALATED, escalated)
        }
        if (cooldownUntil != null) e.putLong(K_COOLDOWN, cooldownUntil)
        e.apply()
    }

    // ------------------------------------------------------------------ alarm chain (works without the service)

    private fun alarmIntent(c: Context, flags: Int): PendingIntent? =
        PendingIntent.getBroadcast(
            c.applicationContext, REQ_ALARM,
            Intent(c.applicationContext, ThermalReceiver::class.java),
            flags or PendingIntent.FLAG_IMMUTABLE
        )

    fun scheduleNext(context: Context, delayMs: Long = 60_000L) {
        try {
            val am = context.applicationContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            am.setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + delayMs,
                alarmIntent(context, PendingIntent.FLAG_UPDATE_CURRENT) ?: return
            )
        } catch (e: Exception) {
            Log.w(TAG, "could not schedule: ${e.message}")
        }
    }

    /** Starts the alarm chain if it is not already running. */
    fun ensureScheduled(context: Context) {
        if (alarmIntent(context, PendingIntent.FLAG_NO_CREATE) == null) scheduleNext(context)
    }

    // ------------------------------------------------------------------ main check

    fun check(context: Context, onDone: (() -> Unit)? = null) {
        val app = context.applicationContext
        if (!busy.compareAndSet(false, true)) {
            onDone?.invoke()
            return
        }
        scope.launch {
            try {
                evaluate(app)
            } catch (e: Exception) {
                Log.w(TAG, "check failed: ${e.message}")
            } finally {
                busy.set(false)
                onDone?.invoke()
            }
        }
    }

    private suspend fun evaluate(app: Context) {
        val snap = ThermalMonitor.snapshot(app)
        val level = ThermalMonitor.levelOf(snap)
        val now = System.currentTimeMillis()
        val p = prefs(app)
        try {
            if (level >= Level.HOT) {
                com.jarvis.assistant.gaming.thermal.SmartCoolingEngine.recordSnapshotIfElevated(
                    app, snap, level, "ThermalGuard=${getState(app).name}"
                )
            }
        } catch (_: Throwable) {}

        when (getState(app)) {
            State.IDLE -> {
                if (level >= Level.HOT && now >= p.getLong(K_COOLDOWN, 0L)) raiseAlert(app, snap, level)
            }
            State.ALERTING -> {
                if (level == Level.NORMAL && snap.tempC in 0f..ThermalMonitor.RECOVERED_C) {
                    ThermalAlertUi.dismiss(app)
                    setState(app, State.IDLE, cooldownUntil = now + COOLDOWN_MS)
                } else if (now >= p.getLong(K_UNTIL, 0L)) {
                    ThermalAlertUi.dismiss(app)
                    autoDecide(app, level)
                }
            }
            State.WAITING -> {
                if (level >= Level.CRITICAL) {
                    raiseAlert(app, snap, level)
                } else if (now >= p.getLong(K_UNTIL, 0L)) {
                    setState(app, State.IDLE)
                }
            }
            State.COOLING -> monitorCooling(app, snap, level, now)
            State.PROTECTING -> monitorProtection(app, snap, level, now)
        }
    }

    private suspend fun raiseAlert(app: Context, snap: ThermalMonitor.Snapshot, level: Level) {
        val heat = ThermalMonitor.heatApps(app)
        val deadline = System.currentTimeMillis() + ALERT_WINDOW_MS
        setState(app, State.ALERTING, until = deadline)
        ThermalAlertUi.show(app, "⚠ ফোন অতিরিক্ত গরম হচ্ছে", ThermalMonitor.summaryBn(snap, level, heat), deadline)
        if (!KeepAlive.isSnoozed(app)) sendToAssistant(app, buildAlertPrompt(snap, level, heat))
        // Make the 30-second decision happen on time, not at the next periodic check.
        scope.launch {
            delay(ALERT_WINDOW_MS + 500L)
            check(app)
        }
    }

    private fun buildAlertPrompt(snap: ThermalMonitor.Snapshot, level: Level, heat: List<ThermalMonitor.HeatApp>): String =
        "[SYSTEM THERMAL ALERT - this message is from the phone, not spoken by the user] The phone is overheating. " +
            "Facts: ${ThermalMonitor.factsEn(snap, level, heat)}. " +
            "Say this aloud in the user's language, in at most three short sentences: the phone is overheating, the temperature, " +
            "the likely heat-source app and whether it is charging or discharging, that you will move it to the cooling system " +
            "unless told otherwise, and that the user has 30 seconds to answer. Then wait for the user's answer and call " +
            "cooling_decision: decision=cooling_mode if they agree or tell you to cool it; decision=wait if they say wait or no; " +
            "decision=clean_others (keep_app = the app they name, if any) if they tell you to close or force-stop everything else; " +
            "decision=shutdown only if they tell you to switch the phone off. If the user says nothing, do not call anything: " +
            "ARKITAK cools the phone automatically after 30 seconds."

    private fun sendToAssistant(app: Context, text: String) {
        try {
            ContextCompat.startForegroundService(
                app,
                Intent(app, JarvisConversationService::class.java)
                    .setAction(JarvisConversationService.ACTION_THERMAL_ALERT)
                    .putExtra(JarvisConversationService.EXTRA_ALERT_TEXT, text)
            )
        } catch (e: Exception) {
            Log.w(TAG, "could not reach the assistant (popup and notification are still shown): ${e.message}")
        }
    }

    /** 30 seconds without an answer: protect the phone. */
    private suspend fun autoDecide(app: Context, level: Level) {
        val summary = startCooling(app, clean = false, keep = emptyList(), aggressive = level >= Level.SEVERE)
        JarvisConversationService.sendSystemNote(
            "[SYSTEM] The user did not answer within 30 seconds, so ARKITAK cooled the phone on its own. $summary " +
                "Tell the user briefly what was done."
        )
        ThermalAlertUi.notifyStatus(app, "ARKITAK ফোন ঠান্ডা করছে", summary)
    }

    private suspend fun startCooling(app: Context, clean: Boolean, keep: List<String>, aggressive: Boolean): String {
        setState(app, State.COOLING, escalated = aggressive)
        val done = mutableListOf<String>()
        done += CoolingActions.lightCooling(app)
        if (clean) done += CoolingActions.cleanOthers(app, keep)
        if (aggressive) done += CoolingActions.aggressiveCooling(app, ThermalMonitor.heatApps(app))
        try {
            val gPrefs = com.jarvis.assistant.gaming.data.GamingPreferencesStore.getInstance(app)
            if (gPrefs.thermalOverrideEnabled.value) {
                com.jarvis.assistant.gaming.privilege.PrivilegeBridge.getInstance(app).exec("cmd thermalservice reset", 3_000L)
                gPrefs.setThermalOverrideActive(false)
                done += "reset thermal override to stock"
            }
            if (gPrefs.activeRunMode.value == com.jarvis.assistant.gaming.data.GamingRunMode.GAMING) {
                com.jarvis.assistant.gaming.privilege.PrivilegeBridge.getInstance(app)
                    .exec("cmd power set-fixed-performance-mode-enabled false", 3_000L)
                gPrefs.setActiveRunMode(com.jarvis.assistant.gaming.data.GamingRunMode.COOLING, gPrefs.activeGamePackage.value)
                done += "stepped down Gaming Mode to Cooling"
            }
            com.jarvis.assistant.gaming.thermal.SmartCoolingEngine.recordSnapshotIfElevated(
                app, ThermalMonitor.snapshot(app), if (aggressive) Level.SEVERE else Level.HOT, done.joinToString("; ")
            )
        } catch (_: Throwable) {}
        if (ThermalMonitor.snapshot(app).charging) {
            done += "the phone is charging: tell the user to unplug the charger and take off the case"
        }
        var text = "Cooling mode is ON: " + done.joinToString("; ") + "."
        if (PowerSettings.protectionEnabled(app) && !CoolingActions.isCallActive(app)) {
            val mins = PowerSettings.protectionMinutes(app)
            enterProtection(app, firstTime = true)
            text += " Self-protection mode: ARKITAK switches itself completely off for about $mins minutes in about 20 seconds so it adds no heat, " +
                "then wakes up, checks the temperature, and cools and sleeps again if the phone is still hot. Say one short goodbye now."
        }
        return text
    }

    // ------------------------------------------------------------------ self-protection mode

    /** Goes to sleep: ARKITAK stops everything for N minutes; the alarm chain keeps watching the temperature. */
    private fun enterProtection(app: Context, firstTime: Boolean) {
        val ms = PowerSettings.protectionMinutes(app) * 60_000L
        val now = System.currentTimeMillis()
        // 20 s to say goodbye the first time, so the voice is not cut off
        val sleepAt = now + if (firstTime) 20_000L else 0L
        val until = sleepAt + ms
        setState(app, State.PROTECTING, until = until)
        prefs(app).edit().putLong(K_SINCE, now).apply()
        // our own check runs at 'until'; the snooze alarm is set a few minutes later so the temperature is checked BEFORE waking
        KeepAlive.startSnooze(app, until - now + 4 * 60_000L)
        val at = java.text.SimpleDateFormat("hh:mm a", java.util.Locale.getDefault()).format(java.util.Date(until))
        ThermalAlertUi.notifyStatus(app, "ARKITAK ঘুমাচ্ছে (ফোন ঠান্ডা রাখতে)", "$at পর্যন্ত বন্ধ থাকবে। জেগে আগে তাপমাত্রা দেখবে, গরম থাকলে আবার ঠান্ডা করে ঘুমাবে।")
        scope.launch {
            delay(if (firstTime) 20_000L else 0L)
            try {
                // only reaches ARKITAK if it is running; otherwise Android refuses, which is fine
                app.startService(Intent(app, JarvisConversationService::class.java).setAction(JarvisConversationService.ACTION_STOP_ALL))
            } catch (e: Exception) {
                Log.i(TAG, "ARKITAK was not running, nothing to stop: ${e.message}")
            }
        }
        scheduleNext(app, nextDelayMs(app))
    }

    /** How long until the next temperature check: a calm 5 min while resting, 1 min otherwise. */
    fun nextDelayMs(app: Context): Long {
        if (getState(app) != State.PROTECTING) return 60_000L
        val left = prefs(app).getLong(K_UNTIL, 0L) - System.currentTimeMillis()
        return if (left <= 0L) 20_000L else minOf(left + 5_000L, 5 * 60_000L)
    }

    private suspend fun monitorProtection(app: Context, snap: ThermalMonitor.Snapshot, level: Level, now: Long) {
        val until = prefs(app).getLong(K_UNTIL, 0L)
        val recovered = level == Level.NORMAL && (snap.tempC < 0f || snap.tempC <= ThermalMonitor.RECOVERED_C)
        // a dangerously hot phone is switched off even while ARKITAK sleeps (same safety rule as cooling mode)
        if (level >= Level.EMERGENCY && !CoolingActions.isCallActive(app)) {
            ThermalAlertUi.notifyStatus(app, "ARKITAK ফোন বন্ধ করছে", "ফোন বিপজ্জনক রকম গরম, তাই বন্ধ করা হচ্ছে।")
            delay(6_000L)
            CoolingActions.shutdown(app)
            return
        }
        if (now < until) return
        if (recovered) {
            CoolingActions.restore(app)
            setState(app, State.IDLE, cooldownUntil = now + COOLDOWN_MS)
            KeepAlive.endSnooze(app)
            KeepAlive.activateAfterSnooze(app, "cooled-down")
            KeepAlive.scheduleWatchdog(app)
            ThermalAlertUi.notifyStatus(app, "ARKITAK: ফোন ঠান্ডা", "ফোন ঠান্ডা হয়েছে, ARKITAK আবার চালু হচ্ছে।")
        } else {
            val done = mutableListOf<String>()
            done += CoolingActions.lightCooling(app)
            if (level >= Level.SEVERE) done += CoolingActions.aggressiveCooling(app, ThermalMonitor.heatApps(app))
            ThermalAlertUi.notifyStatus(app, "ARKITAK: ফোন এখনও গরম", "আবার ঠান্ডা করা হচ্ছে: ${done.joinToString("; ")}")
            enterProtection(app, firstTime = false)
        }
    }


    private suspend fun monitorCooling(app: Context, snap: ThermalMonitor.Snapshot, level: Level, now: Long) {
        val p = prefs(app)
        val since = p.getLong(K_SINCE, now)
        val escalated = p.getBoolean(K_ESCALATED, false)
        val recovered = level == Level.NORMAL && (snap.tempC < 0f || snap.tempC <= ThermalMonitor.RECOVERED_C)
        when {
            recovered -> {
                CoolingActions.restore(app)
                setState(app, State.IDLE, cooldownUntil = now + COOLDOWN_MS)
                val msg = "ফোন ঠান্ডা হয়েছে, ব্রাইটনেস আগের অবস্থায় ফিরিয়েছি।"
                ThermalAlertUi.notifyStatus(app, "ARKITAK: ফোন ঠান্ডা", msg)
                JarvisConversationService.sendSystemNote("[SYSTEM] The phone has cooled down and brightness was restored. Tell the user in one short sentence.")
            }
            level >= Level.EMERGENCY && now - since >= SHUTDOWN_AFTER_MS && !CoolingActions.isCallActive(app) -> {
                ThermalAlertUi.notifyStatus(app, "ARKITAK ফোন বন্ধ করছে", "ফোন বিপজ্জনক রকম গরম থেকে গেছে, তাই বন্ধ করা হচ্ছে।")
                JarvisConversationService.sendSystemNote("[SYSTEM] The phone is dangerously hot and is being switched off now. Say a very short goodbye.")
                delay(6_000L)
                CoolingActions.shutdown(app)
            }
            level >= Level.SEVERE && !escalated && now - since >= ESCALATE_AFTER_MS -> {
                prefs(app).edit().putBoolean(K_ESCALATED, true).apply()
                val done = CoolingActions.aggressiveCooling(app, ThermalMonitor.heatApps(app))
                ThermalAlertUi.notifyStatus(app, "ARKITAK আরও কড়াভাবে ঠান্ডা করছে", done.joinToString("; "))
            }
            now - since >= COOLING_MAX_MS -> {
                CoolingActions.restore(app)
                setState(app, State.IDLE, cooldownUntil = 0L)
            }
        }
    }

    // ------------------------------------------------------------------ decisions (voice tool or buttons)

    fun onDecision(context: Context, decision: String, keepApp: String?, onDone: (() -> Unit)? = null) {
        val app = context.applicationContext
        scope.launch {
            try {
                val summary = applyDecision(app, decision, keepApp)
                ThermalAlertUi.notifyStatus(app, "ARKITAK", summary)
                JarvisConversationService.sendSystemNote("[SYSTEM] The user chose this from the popup: $summary Tell the user briefly.")
            } catch (e: Exception) {
                Log.w(TAG, "decision failed: ${e.message}")
            } finally {
                onDone?.invoke()
            }
        }
    }

    /** Returns a short English summary the AI model can read out. */
    suspend fun applyDecision(context: Context, decisionRaw: String, keepApp: String?): String {
        val app = context.applicationContext
        ThermalAlertUi.dismiss(app)
        return when (decisionRaw.trim().lowercase()) {
            "wait" -> {
                setState(app, State.WAITING, until = System.currentTimeMillis() + WAIT_MS)
                "OK, waiting. ARKITAK will leave the phone alone for 10 minutes unless it becomes critical."
            }
            "clean_others" -> startCooling(app, clean = true, keep = listOfNotNull(keepApp?.takeIf { it.isNotBlank() }), aggressive = false)
            "shutdown" -> {
                if (CoolingActions.isCallActive(app)) {
                    "Not switching off because a call is active. Cooling mode was started instead."
                        .also { startCooling(app, clean = false, keep = emptyList(), aggressive = false) }
                } else {
                    scope.launch {
                        delay(6_000L)
                        CoolingActions.shutdown(app)
                    }
                    "The phone will switch off in about 6 seconds. Say a very short goodbye now."
                }
            }
            else -> startCooling(app, clean = false, keep = emptyList(), aggressive = false)
        }
    }
}
