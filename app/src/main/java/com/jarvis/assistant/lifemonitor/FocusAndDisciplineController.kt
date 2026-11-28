package com.jarvis.assistant.lifemonitor

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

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

    enum class LiveScreenDecision {
        ALLOW,
        EXIT_SUB_ACTIVITY,
        BLOCK_FULL_APP
    }

    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cacheLoaded = AtomicBoolean(false)
    private val activeInterventionsById = ConcurrentHashMap<String, BehavioralInterventionEntity>()

    @Volatile
    private var lastBlockerLaunchMs = 0L

    @Volatile
    private var lastBackBlockMs = 0L

    fun isEmergencyOrSystemApp(pkg: String, selfPkg: String): Boolean {
        if (pkg.isBlank() || pkg == selfPkg) return true
        val lower = pkg.lowercase(Locale.US)
        if ("inputmethod" in lower || "keyboard" in lower || "launcher" in lower) return true
        return SAFE_EMERGENCY_PREFIXES.any { lower.startsWith(it) }
    }

    fun refreshActiveInterventionsCache(interventions: List<BehavioralInterventionEntity>) {
        activeInterventionsById.clear()
        interventions
            .filter { it.status in setOf("ACTIVE", "ESCALATED") && it.interventionType != "NONE" }
            .forEach { activeInterventionsById[it.id] = it }
        cacheLoaded.set(true)
    }

    fun ensureCacheLoadedAsync(ctx: Context) {
        if (cacheLoaded.get()) return
        val app = ctx.applicationContext
        bgScope.launch {
            runCatching {
                val active = LifeMonitorDatabase.getInstance(app).behavioralInterventionDao().getActive()
                refreshActiveInterventionsCache(active)
            }
        }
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
        evaluateLiveScreen(ctx, pkg, InAppActivityClassifier.SUB_ALL, backPerformer = { false })
    }

    /**
     * Evaluates the live foreground package and detected in-app sub-activity against Focus Mode,
     * Strike Level >= 3, and active multi-day Behavioral Interventions:
     * - Returns [LiveScreenDecision.BLOCK_FULL_APP] and shows [FocusBlockerActivity] for Focus/Strike or `FULL_APP_RESTRICT`.
     * - Returns [LiveScreenDecision.EXIT_SUB_ACTIVITY] and invokes [backPerformer] (`GLOBAL_ACTION_BACK`)
     *   ONLY on targeted sub-activities (e.g. Reels/Shorts/Stories) while keeping parent app Feed/DMs open.
     */
    fun evaluateLiveScreen(
        ctx: Context,
        pkg: String,
        subActivity: String,
        backPerformer: () -> Boolean,
        nowMs: Long = System.currentTimeMillis()
    ): LiveScreenDecision {
        val app = ctx.applicationContext
        if (isEmergencyOrSystemApp(pkg, app.packageName)) return LiveScreenDecision.ALLOW
        ensureCacheLoadedAsync(app)

        val focus = LifeMonitorPreferences.getActiveFocusState(app)
        val strikeLevel = LifeMonitorPreferences.getStrikeLevel(app)
        val excuseActive = LifeMonitorPreferences.getActiveExcuse(app, nowMs) != null
        val distractions = LifeMonitorPreferences.getDistractionPackages(app)
        val isDistractionPkg = pkg in distractions

        // 1. Focus Mode or Strike >= 3 always guards whole distraction package
        if (isDistractionPkg && (focus.isActive || (strikeLevel >= 3 && !excuseActive))) {
            val blockMode = if (focus.isActive) focus.mode else "STRIKE_LIMIT"
            val blockTitle = if (focus.isActive) focus.title else "Digital Discipline Guard"
            val blockReason = if (focus.isActive) {
                "Active ${focus.mode} focus session (${focus.title}) is protecting your attention right now."
            } else {
                "Strike Level $strikeLevel/4 reached due to missed routine tasks and/or daily distraction excess."
            }
            launchBlockerThrottled(
                app = app,
                pkg = pkg,
                mode = blockMode,
                title = blockTitle,
                reason = blockReason,
                endMs = focus.scheduledEndMs,
                interventionId = "",
                subActivity = subActivity,
                nowMs = nowMs
            )
            return LiveScreenDecision.BLOCK_FULL_APP
        }

        if (excuseActive) return LiveScreenDecision.ALLOW

        // 2. Check whole-app behavioral restriction
        val fullAppRule = activeInterventionsById.values.firstOrNull {
            it.targetPackage == pkg &&
                it.interventionType == "FULL_APP_RESTRICT" &&
                (it.subActivity == InAppActivityClassifier.SUB_ALL || it.subActivity == subActivity)
        }
        if (fullAppRule != null) {
            launchBlockerThrottled(
                app = app,
                pkg = pkg,
                mode = "BEHAVIOR_GUARD",
                title = "${fullAppRule.targetLabel} • Multi-Day Behavior Guard",
                reason = fullAppRule.reason,
                endMs = fullAppRule.nextEvaluationMs,
                interventionId = fullAppRule.id,
                subActivity = fullAppRule.subActivity,
                nowMs = nowMs
            )
            return LiveScreenDecision.BLOCK_FULL_APP
        }

        // 3. Check targeted sub-activity Back-navigation guard (closes Reels/Shorts/Stories only)
        if (subActivity != InAppActivityClassifier.SUB_ALL) {
            val subRule = activeInterventionsById["$pkg|$subActivity"]
            if (subRule != null && subRule.interventionType == "ACTIVITY_BACK_BLOCK") {
                if (nowMs - lastBackBlockMs >= 1200L) {
                    lastBackBlockMs = nowMs
                    runCatching { backPerformer() }
                    SubActivityTracker.recordBlockedBounceAsync(app, pkg, subActivity, nowMs)
                }
                return LiveScreenDecision.EXIT_SUB_ACTIVITY
            }
        }

        return LiveScreenDecision.ALLOW
    }

    private fun resolveAppLabel(app: Context, pkg: String): String {
        return try {
            val pm = app.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        } catch (_: Throwable) {
            pkg.substringAfterLast('.').replaceFirstChar { c ->
                if (c.isLowerCase()) c.titlecase(Locale.US) else c.toString()
            }.ifBlank { pkg }
        }
    }

    private fun launchBlockerThrottled(
        app: Context,
        pkg: String,
        mode: String,
        title: String,
        reason: String,
        endMs: Long,
        interventionId: String = "",
        subActivity: String = "",
        nowMs: Long
    ) {
        if (nowMs - lastBlockerLaunchMs < 3500L) return
        lastBlockerLaunchMs = nowMs
        val appLabel = resolveAppLabel(app, pkg)
        LifeMonitorPreferences.recordLastBlockContext(
            ctx = app,
            packageName = pkg,
            appLabel = appLabel,
            mode = mode,
            title = title,
            reason = reason,
            endMs = endMs,
            interventionId = interventionId,
            subActivity = subActivity,
            recordedAtMs = nowMs
        )
        try {
            val intent = Intent(app, FocusBlockerActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra(FocusBlockerActivity.EXTRA_BLOCKED_PKG, pkg)
                putExtra(FocusBlockerActivity.EXTRA_BLOCKED_APP_LABEL, appLabel)
                putExtra(FocusBlockerActivity.EXTRA_FOCUS_MODE, mode)
                putExtra(FocusBlockerActivity.EXTRA_FOCUS_TITLE, title)
                putExtra(FocusBlockerActivity.EXTRA_BLOCK_REASON, reason)
                putExtra(FocusBlockerActivity.EXTRA_END_MS, endMs)
                putExtra(FocusBlockerActivity.EXTRA_INTERVENTION_ID, interventionId)
                putExtra(FocusBlockerActivity.EXTRA_SUB_ACTIVITY, subActivity)
            }
            app.startActivity(intent)
        } catch (_: Throwable) {
        }
    }

    /**
     * Computes factual Strike telemetry (Level 0..4) from missed routine records, distraction minutes,
     * and whether total daily screen time exceeded the user's 5-hour (300m) normal baseline.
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
        val totalScreenMin = ((summary?.totalScreenTimeMs ?: 0L) / 60_000L).toInt()
        val normalBaselineMin = LifeMonitorPreferences.getNormalDailyScreenTimeMinutes(app)
        val overNormalBaseline = totalScreenMin > normalBaselineMin
        val excessOverBaselineMin = (totalScreenMin - normalBaselineMin).coerceAtLeast(0)

        val distractionMin = (summary?.socialMinutes ?: 0) + (summary?.reelsMinutes ?: 0) + (summary?.gamingMinutes ?: 0)
        val limitMin = LifeMonitorPreferences.getDailyDistractionLimitMinutes(app)
        val overLimit = distractionMin > limitMin
        val post5hDistractionSpike = overNormalBaseline &&
            (excessOverBaselineMin >= 90 && distractionMin >= 60 || distractionMin >= (limitMin * 0.75).toInt())

        val computedLevel = explicitLevel?.coerceIn(0, 4) ?: when {
            recentMissed >= 5 || (overLimit && recentMissed >= 3) || (post5hDistractionSpike && recentMissed >= 2) -> 4
            recentMissed >= 3 || overLimit || post5hDistractionSpike -> 3
            recentMissed >= 2 || (distractionMin >= (limitMin * 0.85).toInt()) || (overNormalBaseline && distractionMin >= 45) -> 2
            recentMissed >= 1 || overNormalBaseline -> 1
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
                    details = "missedTotal=$recentMissed, distraction=${distractionMin}m/${limitMin}m, totalScreen=${totalScreenMin}m/${normalBaselineMin}m"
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
            put("totalScreenTimeMinutes", totalScreenMin)
            put("normalBaselineMinutes", normalBaselineMin)
            put("overNormalBaseline", overNormalBaseline)
            put("excessOverBaselineMinutes", excessOverBaselineMin)
            put("postBaselineDeepAnalysis", overNormalBaseline)
            put("excused", false)
            put(
                "message",
                "Strike telemetry level=$computedLevel (missed=$recentMissed, distraction=${distractionMin}m/${limitMin}m, screen=${totalScreenMin}m/${normalBaselineMin}m${if (overNormalBaseline) " +${excessOverBaselineMin}m post-5h" else ""})."
            )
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
