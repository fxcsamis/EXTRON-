package com.jarvis.assistant.lifemonitor

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Phase 2 — Smart Sleep & Wake-Up Telemetry Intelligence.
 *
 * Infers likely sleep onset & wake-up strictly from multi-signal device telemetry:
 * phone inactivity gap (>= 2-4h overnight), charging patterns, morning first unlock,
 * and user's bedtime target. Strictly refuses to treat Screen-Off alone as confirmed sleep.
 *
 * ZERO hardcoded greeting scripts: gates the verified wake-up trigger and supplies real
 * structured schedule & sleep telemetry so ARKITAK's AI brain speaks naturally.
 */
object SleepIntelligenceEngine {

    const val CONF_HIGH = "HIGH"
    const val CONF_MEDIUM = "MEDIUM"
    const val CONF_LOW = "LOW"
    const val CONF_INSUFFICIENT = "INSUFFICIENT_DATA"

    data class SleepEstimation(
        val estimatedBedtimeMs: Long,
        val estimatedSleepStartMs: Long,
        val estimatedWakeupMs: Long,
        val firstUnlockMs: Long,
        val confidence: String,
        val reason: String,
        val isLikelyAwakeNow: Boolean
    )

    data class MorningWakeGateResult(
        val shouldTriggerNow: Boolean,
        val telemetryContextJson: JSONObject,
        val reason: String
    )

    fun estimateSleepFromSnapshot(
        ctx: Context,
        snap: ActivityMonitoringEngine.UsageSnapshot,
        nowMs: Long = System.currentTimeMillis()
    ): SleepEstimation {
        if (snap.monitoringPaused) {
            return SleepEstimation(0L, 0L, 0L, snap.firstUnlockMs, CONF_INSUFFICIENT, "Monitoring is paused by user.", false)
        }
        if (!snap.usagePermissionGranted) {
            return SleepEstimation(0L, 0L, 0L, snap.firstUnlockMs, CONF_INSUFFICIENT, "Usage Access permission not granted.", false)
        }

        val gapStart = snap.longestNightInactivityStartMs
        val gapEnd = snap.longestNightInactivityEndMs
        val gapHours = if (gapStart > 0L && gapEnd > gapStart) (gapEnd - gapStart) / 3_600_000.0 else 0.0
        val unlock = snap.firstUnlockMs

        if (gapHours >= 4.0 && (unlock > 0L || snap.firstScreenActivityMs > 0L)) {
            val wakeSignal = when {
                unlock > 0L -> unlock
                gapEnd > 0L -> gapEnd
                else -> snap.firstScreenActivityMs
            }
            val sleepStart = gapStart + 10 * 60_000L
            val boostReason = buildString {
                append("${String.format(Locale.US, "%.1f", gapHours)}h overnight inactivity")
                if (snap.chargingAtNightDetected) append(" + night charging")
                if (unlock > 0L) append(" + morning unlock")
            }
            return SleepEstimation(
                estimatedBedtimeMs = gapStart,
                estimatedSleepStartMs = sleepStart,
                estimatedWakeupMs = wakeSignal,
                firstUnlockMs = unlock,
                confidence = if (snap.chargingAtNightDetected && unlock > 0L) CONF_HIGH else CONF_MEDIUM,
                reason = boostReason,
                isLikelyAwakeNow = true
            )
        }

        if (gapHours >= 2.0) {
            return SleepEstimation(
                estimatedBedtimeMs = gapStart,
                estimatedSleepStartMs = gapStart + 10 * 60_000L,
                estimatedWakeupMs = if (unlock > 0L) unlock else gapEnd,
                firstUnlockMs = unlock,
                confidence = CONF_LOW,
                reason = "Short inactivity gap (${String.format(Locale.US, "%.1f", gapHours)}h); tentative estimate only.",
                isLikelyAwakeNow = unlock > 0L || snap.firstScreenActivityMs > 0L
            )
        }

        val reason = if (snap.lastScreenOffMs > 0L) {
            "Screen-Off event without multi-hour inactivity gap; sleep unconfirmed."
        } else {
            "Insufficient overnight inactivity and unlock history."
        }
        return SleepEstimation(
            estimatedBedtimeMs = 0L,
            estimatedSleepStartMs = 0L,
            estimatedWakeupMs = if (unlock > 0L) unlock else 0L,
            firstUnlockMs = unlock,
            confidence = CONF_INSUFFICIENT,
            reason = reason,
            isLikelyAwakeNow = unlock > 0L || snap.firstScreenActivityMs > 0L
        )
    }

    /**
     * Verifies reliable wake-up signals before allowing a Morning Greeting trigger.
     * NEVER triggers solely because the clock reached a fixed morning hour.
     */
    suspend fun evaluateWakeupSignal(
        ctx: Context,
        summary: DailySleepSummaryEntity,
        userUnlockedDeviceNow: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ): MorningWakeGateResult {
        val app = ctx.applicationContext
        if (LifeMonitorPreferences.isMonitoringPaused(app)) {
            return MorningWakeGateResult(false, JSONObject(), "Monitoring is paused.")
        }
        val today = summary.dateKey
        if (summary.morningGreeted || LifeMonitorPreferences.getLastMorningGreetingDate(app) == today) {
            return MorningWakeGateResult(false, JSONObject(), "Already greeted today ($today).")
        }

        val cal = java.util.Calendar.getInstance().apply { timeInMillis = nowMs }
        val hour = cal.get(java.util.Calendar.HOUR_OF_DAY)
        if (hour !in 4..12) {
            return MorningWakeGateResult(false, JSONObject(), "Outside morning wake window (hour=$hour).")
        }

        val hasRealWakeSignal = userUnlockedDeviceNow ||
            summary.firstPhoneUnlockMs > 0L ||
            (summary.estimatedWakeupMs > 0L && summary.confidenceLevel != CONF_INSUFFICIENT)

        if (!hasRealWakeSignal) {
            return MorningWakeGateResult(false, JSONObject(), "No verified wake-up unlock/activity signal yet.")
        }

        val upcomingTasks = LifeMonitorDatabase.getInstance(app).routineTaskDao().getAll()
            .filter { it.enabled && it.lastCompletedDateKey != today }
            .sortedBy { it.startMinuteOfDay }
        val firstTask = upcomingTasks.firstOrNull { it.category != "SLEEP" }

        LifeMonitorPreferences.markMorningGreetingSent(app, today)
        val tf = SimpleDateFormat("hh:mm a", Locale.US)

        val telemetryJson = JSONObject().apply {
            put("dateKey", today)
            put("firstUnlockTime", if (summary.firstPhoneUnlockMs > 0L) tf.format(Date(summary.firstPhoneUnlockMs)) else tf.format(Date(nowMs)))
            put("estimatedSleepTime", if (summary.estimatedSleepStartMs > 0L) tf.format(Date(summary.estimatedSleepStartMs)) else "Unconfirmed")
            put("sleepConfidence", summary.confidenceLevel)
            put("routineDriftMinutes", summary.routineDriftMinutes)
            put("firstTaskTitle", firstTask?.title.orEmpty())
            put("firstTaskTime", firstTask?.let { SmartRoutineScheduler.formatMin(it.startMinuteOfDay) }.orEmpty())
            put("pendingTaskCount", upcomingTasks.size)
            put("upcomingTasks", JSONArray().apply {
                upcomingTasks.take(5).forEach {
                    put("${it.title} (${SmartRoutineScheduler.formatMin(it.startMinuteOfDay)})")
                }
            })
        }

        LifeMonitorDatabase.getInstance(app).dailySleepSummaryDao().upsert(
            summary.copy(morningGreeted = true, morningGreetingText = "TRIGGERED", updatedAtMs = nowMs)
        )
        LifeMonitorDatabase.getInstance(app).disciplineEventDao().insert(
            DisciplineEventEntity(
                timestampMs = nowMs,
                dateKey = today,
                eventType = "MORNING_WAKE_VERIFIED",
                title = "Verified Morning Wake-Up Signal",
                details = telemetryJson.toString()
            )
        )
        return MorningWakeGateResult(true, telemetryJson, "Verified morning wake signal detected.")
    }

    suspend fun compareWeeklySleep(ctx: Context): JSONObject {
        val recent = LifeMonitorDatabase.getInstance(ctx.applicationContext).dailySleepSummaryDao().getRecent(14)
        val thisWeek = recent.take(7)
        val prevWeek = recent.drop(7).take(7)

        fun avgNightMin(list: List<DailySleepSummaryEntity>): Int =
            if (list.isEmpty()) 0 else (list.sumOf { it.nightScreenTimeMs } / list.size / 60_000L).toInt()

        fun avgConsistency(list: List<DailySleepSummaryEntity>): Int {
            val valid = list.filter { it.consistencyScore > 0 }
            return if (valid.isEmpty()) 0 else valid.map { it.consistencyScore }.average().toInt()
        }

        val thisNight = avgNightMin(thisWeek)
        val prevNight = avgNightMin(prevWeek)
        val thisCons = avgConsistency(thisWeek)
        val prevCons = avgConsistency(prevWeek)
        val lateNights = thisWeek.count { it.routineDriftMinutes >= 45 }

        val timeFmt = SimpleDateFormat("hh:mm a", Locale.US)
        val latest = thisWeek.firstOrNull()

        return JSONObject().apply {
            put("daysTrackedThisWeek", thisWeek.size)
            put("daysTrackedPreviousWeek", prevWeek.size)
            put("avgNightUsageMinThisWeek", thisNight)
            put("avgNightUsageMinPrevWeek", prevNight)
            put("consistencyThisWeek", thisCons)
            put("consistencyPrevWeek", prevCons)
            put("lateSleepDaysThisWeek", lateNights)
            put("latestConfidence", latest?.confidenceLevel ?: CONF_INSUFFICIENT)
            put("latestEstimatedSleep", latest?.estimatedSleepStartMs?.takeIf { it > 0 }?.let { timeFmt.format(Date(it)) } ?: "Unconfirmed")
            put("latestEstimatedWakeup", latest?.estimatedWakeupMs?.takeIf { it > 0 }?.let { timeFmt.format(Date(it)) } ?: "Unconfirmed")
        }
    }
}
