package com.jarvis.assistant.lifemonitor

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Phases 6, 7 & 8 — Guardian & Enforcement Controller for Focus, Strike Levels,
 * Temporary High-Focus Panic Mode, Notification Filtering, and Respectful Excuses.
 *
 * ZERO hardcoded coaching lectures or static plans:
 * Exposes real device/system guard controls + factual strike/distraction telemetry so
 * ARKITAK's AI brain crafts personalized coaching, missions, and recovery plans itself.
 *
 * SAFETY & HONESTY GUARANTEES:
 * - Temporary High-Focus Panic Mode NEVER permanently locks the phone or bypasses Android security.
 * - Emergency calls & Emergency Override remain accessible at all times.
 */
object FocusAndDisciplineController {

    const val MODE_NONE = "NONE"
    const val MODE_CLASS = "CLASS"
    const val MODE_OFFICE = "OFFICE"
    const val MODE_STUDY = "STUDY"
    const val MODE_PANIC_FOCUS = "PANIC_FOCUS"

    private val SAFE_EMERGENCY_PREFIXES = listOf(
        "com.android.dialer",
        "com.google.android.dialer",
        "com.samsung.android.dialer",
        "com.android.phone",
        "com.android.server.telecom",
        "com.android.emergency",
        "com.android.systemui"
    )

    @Volatile
    private var lastBlockerLaunchMs = 0L

    fun isEmergencyOrSystemApp(pkg: String, selfPkg: String): Boolean {
        if (pkg.isBlank() || pkg == selfPkg) return true
        val lower = pkg.lowercase(Locale.US)
        if ("inputmethod" in lower || "keyboard" in lower || "launcher" in lower) return true
        return SAFE_EMERGENCY_PREFIXES.any { lower.startsWith(it) }
    }

    suspend fun startFocusSession(
        ctx: Context,
        mode: String,
        title: String,
        durationMinutes: Int,
        taskId: Long = 0L,
        requireEndConfirmation: Boolean = (mode == MODE_CLASS),
        nowMs: Long = System.currentTimeMillis()
    ): JSONObject {
        val app = ctx.applicationContext
        val normMode = when (mode.uppercase(Locale.US)) {
            MODE_CLASS, MODE_OFFICE, MODE_STUDY, MODE_PANIC_FOCUS -> mode.uppercase(Locale.US)
            else -> MODE_PANIC_FOCUS
        }
        val cleanDur = durationMinutes.coerceIn(5, 480)
        val endMs = nowMs + cleanDur * 60_000L

        LifeMonitorPreferences.setActiveFocusState(
            app,
            LifeMonitorPreferences.ActiveFocusState(
                mode = normMode,
                title = title.ifBlank { "$normMode Focus Session" },
                taskId = taskId,
                startedAtMs = nowMs,
                scheduledEndMs = endMs,
                awaitingEndConfirmation = requireEndConfirmation
            )
        )

        val dndEnabled = trySetPriorityDnd(app, enable = true)

        LifeMonitorDatabase.getInstance(app).disciplineEventDao().insert(
            DisciplineEventEntity(
                timestampMs = nowMs,
                dateKey = LifeMonitorPreferences.dateKey(nowMs),
                eventType = "FOCUS_${normMode}_START",
                title = "${normMode}: ${title.ifBlank { "Focus Session" }}",
                details = "Duration ${cleanDur}m, DND priority=$dndEnabled"
            )
        )

        return JSONObject()
            .put("success", true)
            .put("mode", normMode)
            .put("title", title.ifBlank { "$normMode Focus Session" })
            .put("durationMinutes", cleanDur)
            .put("dndPriorityApplied", dndEnabled)
            .put("emergencyOverrideSupported", true)
            .put("message", "$normMode active ($cleanDur min, priorityDnd=$dndEnabled).")
    }

    suspend fun endFocusSession(
        ctx: Context,
        confirmedByUser: Boolean,
        isEmergencyOverride: Boolean = false,
        overrideReason: String = "",
        nowMs: Long = System.currentTimeMillis()
    ): JSONObject {
        val app = ctx.applicationContext
        val state = LifeMonitorPreferences.getActiveFocusState(app)
        if (!state.isActive) {
            return JSONObject().put("success", false).put("message", "No active Focus or Panic Focus session.")
        }

        if (!confirmedByUser && !isEmergencyOverride && state.mode == MODE_CLASS && state.awaitingEndConfirmation) {
            return JSONObject()
                .put("success", false)
                .put("awaiting_confirmation", true)
                .put("mode", state.mode)
                .put("title", state.title)
                .put("message", "Scheduled class duration elapsed; user confirmation required before ending Class Mode.")
        }

        val elapsedMinutes = (((nowMs - state.startedAtMs).coerceAtLeast(60_000L)) / 60_000L).toInt()
        LifeMonitorPreferences.clearActiveFocusState(app)
        trySetPriorityDnd(app, enable = false)

        if (isEmergencyOverride && overrideReason.isNotBlank()) {
            LifeMonitorPreferences.setExcuse(app, overrideReason, nowMs + 4 * 3_600_000L)
        }

        val eventType = if (isEmergencyOverride) "FOCUS_PANIC_OVERRIDE" else "FOCUS_${state.mode}_END"
        val details = if (isEmergencyOverride) {
            "Emergency Override after ${elapsedMinutes}m. Reason: ${overrideReason.ifBlank { "Owner emergency" }}"
        } else {
            "Completed ${elapsedMinutes}m of ${state.title}."
        }

        LifeMonitorDatabase.getInstance(app).disciplineEventDao().insert(
            DisciplineEventEntity(
                timestampMs = nowMs,
                dateKey = LifeMonitorPreferences.dateKey(nowMs),
                eventType = eventType,
                title = "${state.mode} Ended",
                details = details,
                reason = overrideReason,
                focusMinutes = elapsedMinutes
            )
        )

        if (!isEmergencyOverride && state.taskId > 0L) {
            val taskDao = LifeMonitorDatabase.getInstance(app).routineTaskDao()
            taskDao.getById(state.taskId)?.let { t ->
                taskDao.upsert(
                    t.copy(
                        lastCompletedDateKey = LifeMonitorPreferences.dateKey(nowMs),
                        completedCount = t.completedCount + 1
                    )
                )
            }
        }

        return JSONObject()
            .put("success", true)
            .put("mode", state.mode)
            .put("focusMinutes", elapsedMinutes)
            .put("emergencyOverride", isEmergencyOverride)
            .put("message", details)
    }

    fun shouldSuppressNotification(ctx: Context, packageName: String): Boolean {
        val state = LifeMonitorPreferences.getActiveFocusState(ctx)
        if (!state.isActive) return false
        if (isEmergencyOrSystemApp(packageName, ctx.packageName)) return false
        return packageName in LifeMonitorPreferences.getDistractionPackages(ctx)
    }

    fun onForegroundAppChanged(ctx: Context, pkg: String) {
        val app = ctx.applicationContext
        if (isEmergencyOrSystemApp(pkg, app.packageName)) return
        val distractions = LifeMonitorPreferences.getDistractionPackages(app)
        if (pkg !in distractions) return

        val focus = LifeMonitorPreferences.getActiveFocusState(app)
        val strikeLevel = LifeMonitorPreferences.getStrikeLevel(app)
        val excuseActive = LifeMonitorPreferences.getActiveExcuse(app) != null
        val shouldGuard = focus.isActive || (strikeLevel >= 3 && !excuseActive)
        if (!shouldGuard) return

        val now = System.currentTimeMillis()
        if (now - lastBlockerLaunchMs < 3500L) return
        lastBlockerLaunchMs = now

        try {
            val intent = Intent(app, FocusBlockerActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra(FocusBlockerActivity.EXTRA_BLOCKED_PKG, pkg)
                putExtra(FocusBlockerActivity.EXTRA_FOCUS_MODE, if (focus.isActive) focus.mode else "STRIKE_LIMIT")
                putExtra(FocusBlockerActivity.EXTRA_FOCUS_TITLE, if (focus.isActive) focus.title else "Digital Discipline Guard")
                putExtra(FocusBlockerActivity.EXTRA_END_MS, focus.scheduledEndMs)
            }
            app.startActivity(intent)
        } catch (_: Throwable) {
        }
    }

    /**
     * Computes factual Strike telemetry (Level 0..4) from missed routine records & distraction minutes.
     * Lets ARKITAK's AI brain choose any custom guidance, adaptation, or explicit strike override.
     */
    suspend fun evaluateStrikeDiscipline(
        ctx: Context,
        explicitLevel: Int? = null,
        nowMs: Long = System.currentTimeMillis()
    ): JSONObject {
        val app = ctx.applicationContext
        val excuse = LifeMonitorPreferences.getActiveExcuse(app, nowMs)
        if (excuse != null && explicitLevel == null) {
            return JSONObject()
                .put("success", true)
                .put("strikeLevel", LifeMonitorPreferences.getStrikeLevel(app))
                .put("excused", true)
                .put("excuseReason", excuse)
                .put("message", "Excused ($excuse); no strike escalation applied.")
        }

        val today = LifeMonitorPreferences.dateKey(nowMs)
        val db = LifeMonitorDatabase.getInstance(app)
        val tasks = db.routineTaskDao().getAll()
        val recentMissed = tasks.sumOf { it.missCount }
        val missedList = JSONArray().apply {
            tasks.filter { it.missCount > 0 }.forEach {
                put("${it.title} (missed=${it.missCount}, reason=${it.missReason})")
            }
        }
        val summary = db.dailySleepSummaryDao().getByDate(today)
        val distractionMin = (summary?.socialMinutes ?: 0) + (summary?.reelsMinutes ?: 0) + (summary?.gamingMinutes ?: 0)
        val limitMin = LifeMonitorPreferences.getDailyDistractionLimitMinutes(app)
        val overLimit = distractionMin > limitMin

        val computedLevel = explicitLevel?.coerceIn(0, 4) ?: when {
            recentMissed >= 5 || (overLimit && recentMissed >= 3) -> 4
            recentMissed >= 3 || overLimit -> 3
            recentMissed >= 2 || (distractionMin >= (limitMin * 0.85).toInt()) -> 2
            recentMissed >= 1 -> 1
            else -> 0
        }

        LifeMonitorPreferences.setStrikeLevel(app, computedLevel)
        if (computedLevel > 0) {
            db.disciplineEventDao().insert(
                DisciplineEventEntity(
                    timestampMs = nowMs,
                    dateKey = today,
                    eventType = "STRIKE_LEVEL_$computedLevel",
                    title = "Strike Level $computedLevel",
                    details = "missedTotal=$recentMissed, distraction=${distractionMin}m/${limitMin}m"
                )
            )
        }

        return JSONObject().apply {
            put("success", true)
            put("strikeLevel", computedLevel)
            put("missedTotal", recentMissed)
            put("missedTasks", missedList)
            put("distractionMinutes", distractionMin)
            put("dailyLimitMinutes", limitMin)
            put("overLimit", overLimit)
            put("excused", false)
            put("message", "Strike telemetry level=$computedLevel (missed=$recentMissed, distraction=${distractionMin}m/${limitMin}m).")
        }
    }

    suspend fun grantExcuse(ctx: Context, reason: String, hours: Int = 12, nowMs: Long = System.currentTimeMillis()): JSONObject {
        val app = ctx.applicationContext
        val cleanReason = reason.trim().ifBlank { "Owner valid excuse / rest" }
        val h = hours.coerceIn(1, 72)
        LifeMonitorPreferences.setExcuse(app, cleanReason, nowMs + h * 3_600_000L)
        if (LifeMonitorPreferences.getStrikeLevel(app) > 0) {
            LifeMonitorPreferences.setStrikeLevel(app, 0)
        }
        LifeMonitorDatabase.getInstance(app).disciplineEventDao().insert(
            DisciplineEventEntity(
                timestampMs = nowMs,
                dateKey = LifeMonitorPreferences.dateKey(nowMs),
                eventType = "EXCUSE_GRANTED",
                title = "Excuse Recorded (${h}h)",
                details = cleanReason,
                reason = cleanReason
            )
        )
        return JSONObject()
            .put("success", true)
            .put("excuseReason", cleanReason)
            .put("hours", h)
            .put("message", "Excuse recorded for ${h}h ($cleanReason); strike level cleared.")
    }

    private fun trySetPriorityDnd(ctx: Context, enable: Boolean): Boolean {
        return try {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return false
            if (!nm.isNotificationPolicyAccessGranted) return false
            nm.setInterruptionFilter(
                if (enable) NotificationManager.INTERRUPTION_FILTER_PRIORITY
                else NotificationManager.INTERRUPTION_FILTER_ALL
            )
            true
        } catch (_: Throwable) {
            false
        }
    }
}
