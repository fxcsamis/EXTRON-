package com.jarvis.assistant.lifemonitor

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Phase 10 — Daily Activity & Weekly Trend Telemetry Compiler.
 * Compiles strictly factual local Room + UsageStats telemetry for ARKITAK's AI brain to analyze.
 * Zero hardcoded diagnostic conclusions or static coaching advice.
 */
object DailyWeeklyReportEngine {

    suspend fun buildDailyReport(ctx: Context, nowMs: Long = System.currentTimeMillis()): JSONObject {
        val app = ctx.applicationContext
        val summary = ActivityMonitoringEngine.syncTodayAndPersist(app, nowMs)
        val db = LifeMonitorDatabase.getInstance(app)
        val today = summary.dateKey
        val tasks = db.routineTaskDao().getAll()
        val missed = tasks.filter { it.lastMissedDateKey == today }
        val completed = tasks.filter { it.lastCompletedDateKey == today }
        val events = db.disciplineEventDao().getForDate(today)
        val english = EnglishTutorEngine.getProgressReport(app)
        val focusMin = events.sumOf { it.focusMinutes }
        val strikesToday = events.filter { it.eventType.startsWith("STRIKE_LEVEL_") }
        val focusEventsToday = events.filter { it.eventType.startsWith("FOCUS_") }

        val tf = SimpleDateFormat("hh:mm a", Locale.US)
        fun fmtTs(ts: Long): String = if (ts > 0L) tf.format(Date(ts)) else "Unconfirmed"

        val totalMin = (summary.totalScreenTimeMs / 60_000L).toInt()
        val nightMin = (summary.nightScreenTimeMs / 60_000L).toInt()
        val normalBaselineMin = LifeMonitorPreferences.getNormalDailyScreenTimeMinutes(app)
        val overBaselineMin = (totalMin - normalBaselineMin).coerceAtLeast(0)
        val postBaselineDeepAnalysis = totalMin > normalBaselineMin
        val topApps = try { JSONArray(summary.topAppsJson) } catch (_: Exception) { JSONArray() }

        val metricsSummary = buildString {
            append("Daily Telemetry ($today) | ")
            append("Sleep: ${fmtTs(summary.estimatedSleepStartMs)} [${summary.confidenceLevel}] | ")
            append("Wake: ${fmtTs(summary.estimatedWakeupMs)} | ")
            append("First Unlock: ${fmtTs(summary.firstPhoneUnlockMs)} | ")
            append("Screen Time: ${totalMin}m/${normalBaselineMin}m baseline")
            if (postBaselineDeepAnalysis) append(" (+${overBaselineMin}m Post-5h Deep Analysis)")
            append(" (Night: ${nightMin}m) | ")
            append("Peak Hour: ${if (summary.peakHour >= 0) "${summary.peakHour}:00" else "Unknown"} | ")
            append("Social: ${summary.socialMinutes}m, Reels/Video: ${summary.reelsMinutes}m, Gaming: ${summary.gamingMinutes}m | ")
            append("Study: ${summary.studyMinutes}m, Focus: ${focusMin}m | ")
            append("English Words: ${english.optInt("totalWordsLearned")} (${english.optInt("quizAccuracyPercent")}%) | ")
            append("Tasks: ${completed.size} completed, ${missed.size} missed | ")
            append("Strike Level: ${LifeMonitorPreferences.getStrikeLevel(app)}")
        }

        return JSONObject().apply {
            put("success", true)
            put("dateKey", today)
            put("monitoringPaused", LifeMonitorPreferences.isMonitoringPaused(app))
            put("usageAccessGranted", ActivityMonitoringEngine.hasUsageAccessPermission(app))
            put("estimatedSleepTime", fmtTs(summary.estimatedSleepStartMs))
            put("estimatedWakeupTime", fmtTs(summary.estimatedWakeupMs))
            put("sleepConfidence", summary.confidenceLevel)
            put("confidenceReason", summary.confidenceReason)
            put("firstPhoneUnlockTime", fmtTs(summary.firstPhoneUnlockMs))
            put("lastScreenOffTime", fmtTs(summary.lastScreenOffMs))
            put("totalScreenTimeMinutes", totalMin)
            put("normalBaselineMinutes", normalBaselineMin)
            put("overNormalBaselineMinutes", overBaselineMin)
            put("postBaselineDeepAnalysis", postBaselineDeepAnalysis)
            put("nightScreenTimeMinutes", nightMin)
            put("peakUsageHour", summary.peakHour)
            put("routineDriftMinutes", summary.routineDriftMinutes)
            put("socialMinutes", summary.socialMinutes)
            put("reelsMinutes", summary.reelsMinutes)
            put("gamingMinutes", summary.gamingMinutes)
            put("studyMinutes", summary.studyMinutes)
            put("focusMinutes", focusMin)
            put("topApps", topApps)
            put("englishProgress", english)
            put("completedTasksCount", completed.size)
            put("missedTasks", JSONArray(missed.map { "${it.title} (${it.missReason.ifBlank { "no reason recorded" }})" }))
            put("strikeLevel", LifeMonitorPreferences.getStrikeLevel(app))
            put("strikeHistoryToday", JSONArray(strikesToday.map { "${it.title}: ${it.details}" }))
            put("focusHistoryToday", JSONArray(focusEventsToday.map { "${it.title}: ${it.details}" }))
            put("message", metricsSummary)
        }
    }

    suspend fun buildWeeklyReport(ctx: Context): JSONObject {
        val app = ctx.applicationContext
        val db = LifeMonitorDatabase.getInstance(app)
        val recent = db.dailySleepSummaryDao().getRecent(14)
        val thisWeek = recent.take(7)
        val prevWeek = recent.drop(7).take(7)

        val thisScreenMin = thisWeek.sumOf { (it.totalScreenTimeMs / 60_000L).toInt() }
        val prevScreenMin = prevWeek.sumOf { (it.totalScreenTimeMs / 60_000L).toInt() }
        val screenDelta = thisScreenMin - prevScreenMin

        val sleepCompare = SleepIntelligenceEngine.compareWeeklySleep(app)
        val english = EnglishTutorEngine.getProgressReport(app)
        val tasks = db.routineTaskDao().getAll()
        val totalCompleted = tasks.sumOf { it.completedCount }
        val totalMissed = tasks.sumOf { it.missCount }
        val events = db.disciplineEventDao().getRecent(100)
        val totalFocusMin = events.sumOf { it.focusMinutes }
        val socialReelsThisWeek = thisWeek.sumOf { it.socialMinutes + it.reelsMinutes }

        val metricsSummary = "Weekly Analysis Telemetry (${thisWeek.size}d vs prev ${prevWeek.size}d) | " +
            "Screen: ${thisScreenMin}m (delta ${if (screenDelta >= 0) "+$screenDelta" else "$screenDelta"}m) | " +
            "Social+Reels: ${socialReelsThisWeek}m | " +
            "Sleep Consistency: ${sleepCompare.optInt("consistencyThisWeek")}/100 (prev ${sleepCompare.optInt("consistencyPrevWeek")}/100) | " +
            "English: ${english.optInt("totalWordsLearned")} words (${english.optInt("quizAccuracyPercent")}%) | " +
            "Tasks: $totalCompleted completed / $totalMissed missed | " +
            "Focus: ${totalFocusMin}m"

        return JSONObject().apply {
            put("success", true)
            put("daysThisWeek", thisWeek.size)
            put("daysPreviousWeek", prevWeek.size)
            put("totalScreenTimeMinThisWeek", thisScreenMin)
            put("totalScreenTimeMinPrevWeek", prevScreenMin)
            put("screenTimeDeltaMinutes", screenDelta)
            put("socialAndReelsMinThisWeek", socialReelsThisWeek)
            put("sleepComparison", sleepCompare)
            put("englishProgress", english)
            put("totalTasksCompleted", totalCompleted)
            put("totalTasksMissed", totalMissed)
            put("totalFocusMinutes", totalFocusMin)
            put("message", metricsSummary)
        }
    }
}
