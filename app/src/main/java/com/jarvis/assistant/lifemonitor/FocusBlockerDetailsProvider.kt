package com.jarvis.assistant.lifemonitor

import android.content.Context
import android.content.Intent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Compiles strictly factual, live Room + Preferences telemetry for [FocusBlockerActivity]
 * quick-question pills ("What analyzed?", "Why blocked?", "How long?") and the embedded
 * "Chat with ARKITAK" assistant.
 */
object FocusBlockerDetailsProvider {

    enum class QuickQuestion {
        ANALYZED,
        WHY_BLOCKED,
        HOW_LONG
    }

    data class SubSliceStat(
        val subActivity: String,
        val minutes: Int,
        val nightMinutes: Int,
        val bounces: Int
    )

    data class BlockTelemetrySnapshot(
        val blockedPackage: String,
        val appLabel: String,
        val mode: String,
        val title: String,
        val explicitReason: String,
        val endMs: Long,
        val interventionId: String,
        val subActivity: String,
        val nowMs: Long,
        val normalBaselineMinutes: Int,
        val todayTotalScreenMinutes: Int,
        val todayAppMinutes: Int,
        val todaySocialMinutes: Int,
        val todayReelsMinutes: Int,
        val todayGamingMinutes: Int,
        val todayNightMinutes: Int,
        val peakHour: Int,
        val post5hDeepAnalysisActive: Boolean,
        val strikeLevel: Int,
        val dailyDistractionLimitMinutes: Int,
        val missedTasksCount: Int,
        val activeFocus: LifeMonitorPreferences.ActiveFocusState,
        val intervention: BehavioralInterventionEntity?,
        val todaySubSlices: List<SubSliceStat>,
        val recentDaysObserved: Int
    )

    suspend fun loadSnapshot(
        ctx: Context,
        intent: Intent?,
        nowMs: Long = System.currentTimeMillis()
    ): BlockTelemetrySnapshot = withContext(Dispatchers.IO) {
        val app = ctx.applicationContext
        val lastCtx = LifeMonitorPreferences.getLastBlockContext(app)

        val pkg = intent?.getStringExtra(FocusBlockerActivity.EXTRA_BLOCKED_PKG)
            ?.takeIf { it.isNotBlank() }
            ?: lastCtx?.packageName.orEmpty()
        val labelExtra = intent?.getStringExtra(FocusBlockerActivity.EXTRA_BLOCKED_APP_LABEL)
            ?.takeIf { it.isNotBlank() }
            ?: lastCtx?.appLabel
        val resolvedLabel = labelExtra ?: resolveAppLabel(app, pkg)

        val focus = LifeMonitorPreferences.getActiveFocusState(app)
        val mode = intent?.getStringExtra(FocusBlockerActivity.EXTRA_FOCUS_MODE)
            ?.takeIf { it.isNotBlank() }
            ?: lastCtx?.mode?.takeIf { it.isNotBlank() }
            ?: if (focus.isActive) focus.mode else "FOCUS"

        val title = intent?.getStringExtra(FocusBlockerActivity.EXTRA_FOCUS_TITLE)
            ?.takeIf { it.isNotBlank() }
            ?: lastCtx?.title?.takeIf { it.isNotBlank() }
            ?: focus.title.ifBlank { "Active Focus Guard" }

        val reason = intent?.getStringExtra(FocusBlockerActivity.EXTRA_BLOCK_REASON)
            ?.takeIf { it.isNotBlank() }
            ?: lastCtx?.reason.orEmpty()

        val endMsExtra = intent?.getLongExtra(FocusBlockerActivity.EXTRA_END_MS, -1L) ?: -1L
        val endMs = when {
            endMsExtra >= 0L -> endMsExtra
            lastCtx != null && lastCtx.endMs > 0L -> lastCtx.endMs
            focus.isActive -> focus.scheduledEndMs
            else -> 0L
        }

        val interventionId = intent?.getStringExtra(FocusBlockerActivity.EXTRA_INTERVENTION_ID)
            ?.takeIf { it.isNotBlank() }
            ?: lastCtx?.interventionId.orEmpty()

        val subActivity = intent?.getStringExtra(FocusBlockerActivity.EXTRA_SUB_ACTIVITY)
            ?.takeIf { it.isNotBlank() }
            ?: lastCtx?.subActivity.orEmpty()

        val db = LifeMonitorDatabase.getInstance(app)
        val todayKey = LifeMonitorPreferences.dateKey(nowMs)
        val summary = db.dailySleepSummaryDao().getByDate(todayKey)
        val recentSummaries = db.dailySleepSummaryDao().getRecent(14)
        val sessionsToday = db.activitySessionDao().getForDate(todayKey)
        val subToday = db.inAppActivityDailyDao().getForDate(todayKey)
        val interventionsForPkg = if (pkg.isNotBlank()) db.behavioralInterventionDao().getForPackage(pkg) else emptyList()
        val matchedIntervention = interventionsForPkg.firstOrNull { it.id == interventionId }
            ?: interventionsForPkg.firstOrNull { it.status in setOf("ACTIVE", "ESCALATED") && it.interventionType == "FULL_APP_RESTRICT" }
            ?: interventionsForPkg.firstOrNull { it.status in setOf("ACTIVE", "ESCALATED") }

        val tasks = db.routineTaskDao().getAll()
        val missedCount = tasks.sumOf { it.missCount }

        val normalBaselineMin = LifeMonitorPreferences.getNormalDailyScreenTimeMinutes(app)
        val sessionsTotalMin = (sessionsToday.sumOf { it.durationMs } / 60_000L).toInt()
        val summaryTotalMin = ((summary?.totalScreenTimeMs ?: 0L) / 60_000L).toInt()
        val todayTotalMin = maxOf(summaryTotalMin, sessionsTotalMin)
        val todayAppMin = ((sessionsToday.filter { it.packageName == pkg }.sumOf { it.durationMs }) / 60_000L).toInt()

        val appSubSlices = subToday
            .filter { it.packageName == pkg }
            .sortedByDescending { it.durationMs }
            .take(4)
            .map {
                SubSliceStat(
                    subActivity = it.subActivity,
                    minutes = (it.durationMs / 60_000L).toInt(),
                    nightMinutes = (it.nightDurationMs / 60_000L).toInt(),
                    bounces = it.blockedBounceCount
                )
            }

        val allDaysSet = LinkedHashSet<String>()
        recentSummaries.forEach { allDaysSet += it.dateKey }
        if (matchedIntervention != null && matchedIntervention.windowDaysAnalyzed > 0) {
            repeat(matchedIntervention.windowDaysAnalyzed) { idx -> allDaysSet += "w$idx" }
        }

        BlockTelemetrySnapshot(
            blockedPackage = pkg,
            appLabel = resolvedLabel,
            mode = mode,
            title = title,
            explicitReason = reason,
            endMs = if (endMs == 0L && matchedIntervention != null) matchedIntervention.nextEvaluationMs else endMs,
            interventionId = interventionId.ifBlank { matchedIntervention?.id.orEmpty() },
            subActivity = subActivity.ifBlank { matchedIntervention?.subActivity.orEmpty() },
            nowMs = nowMs,
            normalBaselineMinutes = normalBaselineMin,
            todayTotalScreenMinutes = todayTotalMin,
            todayAppMinutes = todayAppMin,
            todaySocialMinutes = summary?.socialMinutes ?: 0,
            todayReelsMinutes = summary?.reelsMinutes ?: 0,
            todayGamingMinutes = summary?.gamingMinutes ?: 0,
            todayNightMinutes = ((summary?.nightScreenTimeMs ?: 0L) / 60_000L).toInt(),
            peakHour = summary?.peakHour ?: -1,
            post5hDeepAnalysisActive = todayTotalMin > normalBaselineMin,
            strikeLevel = LifeMonitorPreferences.getStrikeLevel(app),
            dailyDistractionLimitMinutes = LifeMonitorPreferences.getDailyDistractionLimitMinutes(app),
            missedTasksCount = missedCount,
            activeFocus = focus,
            intervention = matchedIntervention,
            todaySubSlices = appSubSlices,
            recentDaysObserved = maxOf(recentSummaries.size, matchedIntervention?.windowDaysAnalyzed ?: 0)
        )
    }

    fun formatDurationMin(mins: Int): String {
        val h = mins / 60
        val m = mins % 60
        return when {
            h > 0 && m > 0 -> "${h}h ${m}m"
            h > 0 -> "${h}h"
            else -> "${m}m"
        }
    }

    fun answerQuickQuestion(snap: BlockTelemetrySnapshot, question: QuickQuestion): String {
        return when (question) {
            QuickQuestion.ANALYZED -> buildAnalyzedAnswer(snap)
            QuickQuestion.WHY_BLOCKED -> buildWhyBlockedAnswer(snap)
            QuickQuestion.HOW_LONG -> buildHowLongAnswer(snap)
        }
    }

    fun buildAnalyzedAnswer(snap: BlockTelemetrySnapshot): String = buildString {
        val baselineStr = formatDurationMin(snap.normalBaselineMinutes)
        val totalStr = formatDurationMin(snap.todayTotalScreenMinutes)
        append("ARKITAK Monitoring Analysis:\n")
        append("• Normal Baseline: $baselineStr/day | Today Screen Time: $totalStr")
        if (snap.post5hDeepAnalysisActive) {
            val over = (snap.todayTotalScreenMinutes - snap.normalBaselineMinutes).coerceAtLeast(0)
            append(" (+${formatDurationMin(over)} over 5h -> Deep Post-5h Analysis ACTIVE)")
        } else {
            append(" (Within 5h normal baseline)")
        }
        append("\n")

        if (snap.todayAppMinutes > 0 || snap.blockedPackage.isNotBlank()) {
            append("• ${snap.appLabel} today: ${formatDurationMin(snap.todayAppMinutes)}")
            if (snap.todayNightMinutes > 0) {
                append(" | Late-night total: ${formatDurationMin(snap.todayNightMinutes)}")
            }
            if (snap.peakHour in 0..23) {
                append(" | Peak hour: ${String.format(Locale.US, "%02d:00", snap.peakHour)}")
            }
            append("\n")
        }

        if (snap.todaySocialMinutes + snap.todayReelsMinutes + snap.todayGamingMinutes > 0) {
            append("• Category Breakdown: Social ${snap.todaySocialMinutes}m, Reels/Video ${snap.todayReelsMinutes}m, Gaming ${snap.todayGamingMinutes}m\n")
        }

        val rule = snap.intervention
        if (rule != null) {
            append(
                "• Multi-Day Trend (${rule.windowDaysAnalyzed}d): ${rule.baselineAvgMinutes.roundToInt()}m -> " +
                    "${rule.recentAvgMinutes.roundToInt()}m/day (${if (rule.trendSlopePercent >= 0) "+" else ""}${rule.trendSlopePercent.roundToInt()}%)"
            )
            append("\n")
        }

        if (snap.todaySubSlices.isNotEmpty()) {
            append("• Inside ${snap.appLabel}: ")
            append(snap.todaySubSlices.joinToString(", ") { "${it.subActivity} ${it.minutes}m" })
            append("\n")
        }

        append("• Discipline State: Strike ${snap.strikeLevel}/4 | Missed Tasks: ${snap.missedTasksCount}")
    }.trim()

    fun buildWhyBlockedAnswer(snap: BlockTelemetrySnapshot): String = buildString {
        append("Why ${snap.appLabel} Was Blocked:\n")
        when (snap.mode) {
            "APP_LOCK" -> {
                append("• Rule: Targeted App Lock (${snap.appLabel} only)\n")
                val reason = snap.explicitReason.takeIf { it.isNotBlank() }
                    ?: "Locked by ARKITAK per-app restriction without affecting your other apps."
                append("• Findings: $reason")
            }
            "BEHAVIOR_GUARD" -> {
                append("• Rule: Multi-Day Behavior Guard (${snap.intervention?.interventionType ?: "FULL_APP_RESTRICT"})\n")
                val reason = snap.intervention?.reason?.takeIf { it.isNotBlank() }
                    ?: snap.explicitReason.takeIf { it.isNotBlank() }
                    ?: "Sustained multi-day distracting usage climbed past safe thresholds."
                append("• Findings: $reason\n")
                if (snap.post5hDeepAnalysisActive) {
                    append("• Today's screen time (${formatDurationMin(snap.todayTotalScreenMinutes)}) also crossed your ${formatDurationMin(snap.normalBaselineMinutes)} normal baseline, triggering stricter post-5h protection.")
                }
            }
            "STRIKE_LIMIT" -> {
                val distractionToday = snap.todaySocialMinutes + snap.todayReelsMinutes + snap.todayGamingMinutes
                append("• Rule: Digital Discipline Strike Limit (Level ${snap.strikeLevel}/4)\n")
                append("• Findings: Missed routine tasks = ${snap.missedTasksCount}, Distraction today = ${distractionToday}m (limit ${snap.dailyDistractionLimitMinutes}m)")
                if (snap.post5hDeepAnalysisActive) {
                    append(", Total screen time = ${formatDurationMin(snap.todayTotalScreenMinutes)} (+${formatDurationMin(snap.todayTotalScreenMinutes - snap.normalBaselineMinutes)} over 5h baseline)")
                }
                append(".")
            }
            else -> {
                append("• Rule: Active ${snap.mode} Focus Session — \"${snap.title}\"\n")
                val reason = snap.explicitReason.takeIf { it.isNotBlank() }
                    ?: "${snap.appLabel} is in your distraction guard list and is paused during this active focus window."
                append("• Findings: $reason")
            }
        }
    }.trim()

    fun buildHowLongAnswer(snap: BlockTelemetrySnapshot): String = buildString {
        append("Block Duration & Unlock Condition:\n")
        val tf = SimpleDateFormat("hh:mm a, MMM d", Locale.US)
        when (snap.mode) {
            "APP_LOCK" -> {
                val endMs = snap.endMs
                if (endMs > snap.nowMs) {
                    val remSec = ((endMs - snap.nowMs) + 999L) / 1000L
                    val h = remSec / 3600L
                    val m = (remSec % 3600L) / 60L
                    val s = remSec % 60L
                    val remFormatted = if (h > 0L) "${h}h ${m}m" else "${m}m ${s}s"
                    append("• Targeted Lock remaining: $remFormatted (unlocks at ${tf.format(Date(endMs))}).\n")
                } else {
                    append("• Targeted Lock stays active for ${snap.appLabel} until you tell ARKITAK to unblock it.\n")
                }
                append("• Need urgent access? Tap 'Override' above to unlock immediately.")
            }
            "BEHAVIOR_GUARD" -> {
                val nextEval = snap.endMs
                if (nextEval > snap.nowMs) {
                    val remHours = ((nextEval - snap.nowMs) / 3_600_000L).coerceAtLeast(1L)
                    append("• Multi-Day Guard stays active until the next evaluation in ~${remHours}h (${tf.format(Date(nextEval))}).\n")
                } else {
                    append("• Multi-Day Behavior Guard re-evaluates automatically every 48 hours.\n")
                }
                append("• Auto-Relax: Automatically relaxes when sustained usage drops by 30%+ across 2+ days.\n")
                append("• Need urgent access? Tap 'Override' above for a 2-hour emergency excuse.")
            }
            "STRIKE_LIMIT" -> {
                append("• Active while Strike Level is ${snap.strikeLevel}/4 (distraction/task discipline guard).\n")
                append("• Clears when routine tasks are caught up, daily cycle resets, or you tap 'Override' for an urgent 2h excuse.")
            }
            else -> {
                val endMs = if (snap.endMs > 0L) snap.endMs else snap.activeFocus.scheduledEndMs
                if (endMs > snap.nowMs) {
                    val remSec = ((endMs - snap.nowMs) + 999L) / 1000L
                    val h = remSec / 3600L
                    val m = (remSec % 3600L) / 60L
                    val s = remSec % 60L
                    val remFormatted = if (h > 0L) "${h}h ${m}m" else "${m}m ${s}s"
                    append("• Focus Block remaining: $remFormatted (scheduled end ${tf.format(Date(endMs))}).\n")
                    if (snap.activeFocus.awaitingEndConfirmation) {
                        append("• Note: Class Mode requires confirmation when timer finishes.\n")
                    }
                } else {
                    append("• Active Focus Session until you finish or end '${snap.title}'.\n")
                }
                append("• Emergency Call & Emergency Override remain unlocked at all times.")
            }
        }
    }.trim()

    fun buildLlmSystemPrompt(
        snap: BlockTelemetrySnapshot,
        ctx: Context? = null
    ): String {
        val emotionBlock = ctx?.let {
            runCatching {
                val reading = com.jarvis.assistant.data.preferences.CommanderProfile.currentEmotionReading(it)
                com.jarvis.assistant.data.preferences.CommanderProfile.emotionalAttunementNote(reading)
            }.getOrNull().orEmpty()
        }.orEmpty()
        return """
        You are ARKITAK — intelligent companion and Discipline Guardian speaking inside the Fullscreen App Block Notice.
        Be warm, intelligent, respectful, concise (2-5 short lines), and answer in the same language the user writes in (use natural "তুমি" / Tumi in Bengali rather than stiff "আপনি", unless requested otherwise).
        Carry subtle genuine human emotion (steady care and empathy when the user sounds stressed or tired, never preachy or melodramatic).
        AUTONOMOUS TOOL ACCESS: If the user asks you to unlock/unblock this app, remove the blocking overlay, check usage, adjust focus sessions, pause monitoring, recall saved memories, or save a note/routine (in English, Bengali, or Banglish such as "unblock koro", "overlay sorao", "off koro"), IMMEDIATELY invoke your real tools (`focus_discipline_mode` with `action="unblock_app"` / `"unblock_apps"` / `"dismiss_overlay"` / `"end_panic_focus"`, `life_activity_monitor`, `routine_scheduler`, `app_usage`, `device_status`, `memory_recall`, `remember_fact`).
        STRICT HONESTY: Cite ONLY real telemetry or actual verified tool outputs. NEVER claim an app is unblocked or an overlay was removed unless `focus_discipline_mode` returned `"success": true` AND `"overlayDismissed": true` (or `"overlayShowing": false`).
        ${if (emotionBlock.isNotBlank()) "\n$emotionBlock" else ""}

        LIVE TELEMETRY:
        - Blocked App: ${snap.appLabel} (${snap.blockedPackage})
        - Block Mode: ${snap.mode} | Title: ${snap.title}
        - Analyzed Summary:
        ${buildAnalyzedAnswer(snap)}
        - Block Cause:
        ${buildWhyBlockedAnswer(snap)}
        - Duration & Release:
        ${buildHowLongAnswer(snap)}
    """.trimIndent()
    }

    fun buildOfflineFallbackReply(snap: BlockTelemetrySnapshot, userMessage: String): String {
        val q = userMessage.lowercase(Locale.US)
        return when {
            listOf("why", "keno", "kiser", "reason", "kisher").any { it in q } ->
                buildWhyBlockedAnswer(snap)
            listOf("how long", "kotokhon", "time", "kobe", "unlock", "release", "sesh", "duration").any { it in q } ->
                buildHowLongAnswer(snap)
            listOf("analy", "anyl", "data", "stat", "screen", "5h", "hour", "report").any { it in q } ->
                buildAnalyzedAnswer(snap)
            else ->
                "${buildWhyBlockedAnswer(snap)}\n\n${buildHowLongAnswer(snap)}"
        }
    }

    private fun resolveAppLabel(ctx: Context, pkg: String): String {
        if (pkg.isBlank()) return "App"
        return try {
            val pm = ctx.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        } catch (_: Throwable) {
            pkg.substringAfterLast('.').replaceFirstChar { c ->
                if (c.isLowerCase()) c.titlecase(Locale.US) else c.toString()
            }.ifBlank { "App" }
        }
    }
}
