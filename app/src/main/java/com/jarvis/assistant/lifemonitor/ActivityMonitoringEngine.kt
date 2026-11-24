package com.jarvis.assistant.lifemonitor

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.BatteryManager
import android.os.Process
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import kotlin.math.abs

/**
 * Phase 1 — 24/7 Personal Digital Activity Monitor.
 *
 * Uses REAL Android UsageStatsManager + system screen/unlock/charging signals when permitted.
 * Respects user pause toggle and missing-permission boundaries strictly (never fabricates usage).
 */
object ActivityMonitoringEngine {

    const val CAT_SOCIAL = "SOCIAL_MEDIA"
    const val CAT_REELS = "REELS_SHORTS_VIDEO"
    const val CAT_GAMING = "GAMING"
    const val CAT_STUDY = "STUDY_PRODUCTIVITY"
    const val CAT_COMMUNICATION = "COMMUNICATION"
    const val CAT_OTHER = "OTHER"

    data class UsageAppRecord(
        val packageName: String,
        val appLabel: String,
        val category: String,
        val totalForegroundMs: Long,
        val nightForegroundMs: Long,
        val lastTimeUsedMs: Long,
        val hourlyBucketsMs: LongArray = LongArray(24)
    )

    data class UsageSnapshot(
        val dateKey: String,
        val usagePermissionGranted: Boolean,
        val monitoringPaused: Boolean,
        val apps: List<UsageAppRecord>,
        val firstScreenActivityMs: Long,
        val firstUnlockMs: Long,
        val lastScreenActivityMs: Long,
        val lastScreenOffMs: Long,
        val longestNightInactivityStartMs: Long,
        val longestNightInactivityEndMs: Long,
        val chargingAtNightDetected: Boolean,
        val hourlyTotalMs: LongArray
    )

    @Volatile
    internal var usageSnapshotOverride: ((Context, Long) -> UsageSnapshot)? = null

    fun resetForTest() {
        usageSnapshotOverride = null
    }

    @Suppress("DEPRECATION")
    fun hasUsageAccessPermission(ctx: Context): Boolean = try {
        val ops = ctx.applicationContext.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager
        ops?.checkOpNoThrow(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(),
            ctx.packageName
        ) == AppOpsManager.MODE_ALLOWED
    } catch (_: Throwable) {
        false
    }

    fun isBatteryChargingNow(ctx: Context): Boolean {
        if (LifeMonitorPreferences.isChargingNow(ctx)) return true
        return try {
            val bm = ctx.applicationContext.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
            bm?.isCharging == true
        } catch (_: Throwable) {
            false
        }
    }

    fun classifyPackage(packageName: String, appLabel: String = ""): String {
        val p = packageName.lowercase()
        val l = appLabel.lowercase()
        return when {
            "tiktok" in p || "musically" in p || "trill" in p || "youtube" in p || "likee" in p || "kwai" in p ||
                "reels" in l || "shorts" in l -> CAT_REELS
            "instagram" in p || "facebook" in p || "twitter" in p || "reddit" in p || "snapchat" in p ||
                "threads" in p || "pinterest" in p -> CAT_SOCIAL
            "tencent.ig" in p || "pubg" in p || "freefire" in p || "supercell" in p || "mobile.legends" in p ||
                "roblox" in p || "minecraft" in p || "callofduty" in p || "game" in p || "gaming" in l -> CAT_GAMING
            "whatsapp" in p || "telegram" in p || "messenger" in p || "orca" in p || "signal" in p ||
                "dialer" in p || "messaging" in p -> CAT_COMMUNICATION
            "docs" in p || "notion" in p || "anki" in p || "duolingo" in p || "coursera" in p ||
                "khanacademy" in p || "classroom" in p || "calendar" in p || "termux" in p ||
                "chatgpt" in p || "openai" in p || "obsidian" in p || "pdf" in p || "study" in l -> CAT_STUDY
            else -> CAT_OTHER
        }
    }

    fun isNightHour(hour: Int): Boolean = hour >= 22 || hour < 5

    fun collectUsageSnapshot(ctx: Context, nowMs: Long = System.currentTimeMillis()): UsageSnapshot {
        usageSnapshotOverride?.let { return it(ctx, nowMs) }
        val app = ctx.applicationContext
        val dateKey = LifeMonitorPreferences.dateKey(nowMs)
        val paused = LifeMonitorPreferences.isMonitoringPaused(app)
        val granted = hasUsageAccessPermission(app)
        val hourlyTotals = LongArray(24)

        val storedFirstUnlock = LifeMonitorPreferences.firstUnlockTodayMs(app, dateKey) ?: 0L
        val lastScreenOff = LifeMonitorPreferences.lastScreenOffAtMs(app)
        val chargeAtNight = isBatteryChargingNow(app) || run {
            val cMs = LifeMonitorPreferences.lastChargeConnectedAtMs(app)
            cMs > 0L && (nowMs - cMs) <= 14 * 3_600_000L && isTimestampNight(cMs)
        }

        if (paused || !granted) {
            return UsageSnapshot(
                dateKey = dateKey,
                usagePermissionGranted = granted,
                monitoringPaused = paused,
                apps = emptyList(),
                firstScreenActivityMs = 0L,
                firstUnlockMs = storedFirstUnlock,
                lastScreenActivityMs = 0L,
                lastScreenOffMs = lastScreenOff,
                longestNightInactivityStartMs = 0L,
                longestNightInactivityEndMs = 0L,
                chargingAtNightDetected = chargeAtNight,
                hourlyTotalMs = hourlyTotals
            )
        }

        val cal = Calendar.getInstance().apply {
            timeInMillis = nowMs
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val todayStartMs = cal.timeInMillis
        val lookbackStartMs = todayStartMs - 10 * 3_600_000L // from 14:00 yesterday for night sleep gap

        val usm = app.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
        if (usm == null) {
            return UsageSnapshot(
                dateKey, granted, paused, emptyList(),
                0L, storedFirstUnlock, 0L, lastScreenOff, 0L, 0L, chargeAtNight, hourlyTotals
            )
        }

        val pm = app.packageManager
        val activeStartByPkg = HashMap<String, Long>()
        val perPkgToday = HashMap<String, Long>()
        val perPkgNight = HashMap<String, Long>()
        val perPkgLastUsed = HashMap<String, Long>()
        val perPkgHourly = HashMap<String, LongArray>()
        val activityTimestamps = ArrayList<Long>()
        var detectedFirstUnlock = storedFirstUnlock

        try {
            val events = usm.queryEvents(lookbackStartMs, nowMs)
            val ev = UsageEvents.Event()
            while (events.hasNextEvent()) {
                events.getNextEvent(ev)
                val pkg = ev.packageName.orEmpty()
                val ts = ev.timeStamp
                val type = ev.eventType

                if (type == UsageEvents.Event.KEYGUARD_HIDDEN && ts >= todayStartMs) {
                    val h = hourOf(ts)
                    if (h >= 4 && (detectedFirstUnlock == 0L || ts < detectedFirstUnlock)) {
                        detectedFirstUnlock = ts
                    }
                }

                if (pkg.isEmpty() || pkg == app.packageName) continue

                if (type == UsageEvents.Event.ACTIVITY_RESUMED) {
                    activityTimestamps += ts
                    activeStartByPkg[pkg] = ts
                    perPkgLastUsed[pkg] = maxOf(perPkgLastUsed[pkg] ?: 0L, ts)
                } else if (type == UsageEvents.Event.ACTIVITY_PAUSED) {
                    val started = activeStartByPkg.remove(pkg) ?: continue
                    val clippedStart = maxOf(started, todayStartMs)
                    if (ts > clippedStart) {
                        val delta = (ts - clippedStart).coerceAtMost(6 * 3_600_000L)
                        val hour = hourOf(clippedStart)
                        perPkgToday[pkg] = (perPkgToday[pkg] ?: 0L) + delta
                        hourlyTotals[hour] += delta
                        val bucket = perPkgHourly.getOrPut(pkg) { LongArray(24) }
                        bucket[hour] += delta
                        if (isNightHour(hour)) {
                            perPkgNight[pkg] = (perPkgNight[pkg] ?: 0L) + delta
                        }
                    }
                    activityTimestamps += ts
                }
            }
        } catch (_: Throwable) {
        }

        // Fallback/supplement with aggregated stats for today when event stream was sparse
        if (perPkgToday.isEmpty()) {
            try {
                val agg = usm.queryAndAggregateUsageStats(todayStartMs, nowMs)
                agg.values.forEach { st ->
                    if (st.totalTimeInForeground > 15_000L && st.packageName != app.packageName) {
                        perPkgToday[st.packageName] = st.totalTimeInForeground
                        perPkgLastUsed[st.packageName] = maxOf(perPkgLastUsed[st.packageName] ?: 0L, st.lastTimeUsed)
                        val h = hourOf(st.lastTimeUsed.takeIf { it >= todayStartMs } ?: nowMs)
                        val b = perPkgHourly.getOrPut(st.packageName) { LongArray(24) }
                        b[h] += st.totalTimeInForeground
                        hourlyTotals[h] += st.totalTimeInForeground
                        if (isNightHour(h)) {
                            perPkgNight[st.packageName] = (perPkgNight[st.packageName] ?: 0L) + st.totalTimeInForeground
                        }
                    }
                }
            } catch (_: Throwable) {
            }
        }

        val sortedTs = activityTimestamps.sorted()
        var gapStart = 0L
        var gapEnd = 0L
        var maxGap = 0L
        for (i in 1 until sortedTs.size) {
            val prev = sortedTs[i - 1]
            val next = sortedTs[i]
            val gap = next - prev
            val prevHour = hourOf(prev)
            val nextHour = hourOf(next)
            // Focus on probable overnight inactivity window (start 20:00..04:59, resume 04:00..13:00)
            val nightAnchored = prevHour >= 20 || prevHour <= 4
            val morningResume = nextHour in 4..13
            if (gap > maxGap && gap >= 2 * 3_600_000L && (nightAnchored || morningResume)) {
                maxGap = gap
                gapStart = prev
                gapEnd = next
            }
        }

        val firstActivityToday = sortedTs.firstOrNull { it >= todayStartMs && hourOf(it) >= 4 } ?: 0L
        val lastActivityAny = sortedTs.lastOrNull() ?: 0L

        val records = perPkgToday.entries
            .filter { it.value >= 15_000L }
            .sortedByDescending { it.value }
            .take(30)
            .map { (pkg, totalMs) ->
                val label = try {
                    pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
                } catch (_: Throwable) {
                    pkg.substringAfterLast('.')
                }
                UsageAppRecord(
                    packageName = pkg,
                    appLabel = label,
                    category = classifyPackage(pkg, label),
                    totalForegroundMs = totalMs,
                    nightForegroundMs = perPkgNight[pkg] ?: 0L,
                    lastTimeUsedMs = perPkgLastUsed[pkg] ?: 0L,
                    hourlyBucketsMs = perPkgHourly[pkg] ?: LongArray(24)
                )
            }

        return UsageSnapshot(
            dateKey = dateKey,
            usagePermissionGranted = granted,
            monitoringPaused = paused,
            apps = records,
            firstScreenActivityMs = firstActivityToday,
            firstUnlockMs = detectedFirstUnlock,
            lastScreenActivityMs = lastActivityAny,
            lastScreenOffMs = lastScreenOff,
            longestNightInactivityStartMs = gapStart,
            longestNightInactivityEndMs = gapEnd,
            chargingAtNightDetected = chargeAtNight,
            hourlyTotalMs = hourlyTotals
        )
    }

    /**
     * Collects today's real digital activity, calculates Sleep & Routine metrics,
     * and persists into Room (`ActivitySessionEntity` + `DailySleepSummaryEntity`).
     */
    suspend fun syncTodayAndPersist(ctx: Context, nowMs: Long = System.currentTimeMillis()): DailySleepSummaryEntity {
        val app = ctx.applicationContext
        val snapshot = collectUsageSnapshot(app, nowMs)
        val db = LifeMonitorDatabase.getInstance(app)

        if (!snapshot.monitoringPaused && snapshot.usagePermissionGranted) {
            db.activitySessionDao().deleteForDate(snapshot.dateKey)
            val sessions = snapshot.apps.map { rec ->
                var peakAppHour = 12
                var peakAppMs = -1L
                for (h in 0..23) {
                    if (rec.hourlyBucketsMs[h] > peakAppMs) {
                        peakAppMs = rec.hourlyBucketsMs[h]
                        peakAppHour = h
                    }
                }
                ActivitySessionEntity(
                    dateKey = snapshot.dateKey,
                    packageName = rec.packageName,
                    appLabel = rec.appLabel,
                    category = rec.category,
                    startTimeMs = (rec.lastTimeUsedMs - rec.totalForegroundMs).coerceAtLeast(0L),
                    endTimeMs = rec.lastTimeUsedMs,
                    durationMs = rec.totalForegroundMs,
                    hourOfDay = peakAppHour,
                    isNightUsage = rec.nightForegroundMs > 0L
                )
            }
            if (sessions.isNotEmpty()) {
                db.activitySessionDao().insertAll(sessions)
            }
        }

        val totalMs = snapshot.apps.sumOf { it.totalForegroundMs }
        val nightMs = snapshot.apps.sumOf { it.nightForegroundMs }
        val socialMin = (snapshot.apps.filter { it.category == CAT_SOCIAL }.sumOf { it.totalForegroundMs } / 60_000L).toInt()
        val reelsMin = (snapshot.apps.filter { it.category == CAT_REELS }.sumOf { it.totalForegroundMs } / 60_000L).toInt()
        val gamingMin = (snapshot.apps.filter { it.category == CAT_GAMING }.sumOf { it.totalForegroundMs } / 60_000L).toInt()
        val completedTasks = db.routineTaskDao().getAll().filter {
            it.category == "STUDY" && it.lastCompletedDateKey == snapshot.dateKey
        }
        val studyMin = completedTasks.sumOf { it.durationMinutes }

        var peakHour = -1
        var peakMs = 0L
        for (h in 0..23) {
            if (snapshot.hourlyTotalMs[h] > peakMs) {
                peakMs = snapshot.hourlyTotalMs[h]
                peakHour = h
            }
        }

        val topAppsArr = JSONArray().apply {
            snapshot.apps.take(8).forEach {
                put(
                    JSONObject()
                        .put("app", it.appLabel)
                        .put("package", it.packageName)
                        .put("category", it.category)
                        .put("minutes", it.totalForegroundMs / 60_000L)
                )
            }
        }

        val sleepEstimate = SleepIntelligenceEngine.estimateSleepFromSnapshot(app, snapshot, nowMs)
        val recent = db.dailySleepSummaryDao().getRecent(7).filter { it.dateKey != snapshot.dateKey }
        val driftMinutes = computeRoutineDriftMinutes(app, sleepEstimate, recent)
        val consistencyScore = (100 - (abs(driftMinutes) / 2)).coerceIn(25, 100)

        val existing = db.dailySleepSummaryDao().getByDate(snapshot.dateKey)
        val entity = DailySleepSummaryEntity(
            dateKey = snapshot.dateKey,
            estimatedBedtimeMs = sleepEstimate.estimatedBedtimeMs,
            estimatedSleepStartMs = sleepEstimate.estimatedSleepStartMs,
            estimatedWakeupMs = sleepEstimate.estimatedWakeupMs,
            firstPhoneUnlockMs = sleepEstimate.firstUnlockMs,
            lastScreenOffMs = snapshot.lastScreenOffMs,
            totalScreenTimeMs = totalMs,
            nightScreenTimeMs = nightMs,
            socialMinutes = socialMin,
            reelsMinutes = reelsMin,
            gamingMinutes = gamingMin,
            studyMinutes = studyMin,
            peakHour = peakHour,
            topAppsJson = topAppsArr.toString(),
            routineDriftMinutes = driftMinutes,
            consistencyScore = if (snapshot.monitoringPaused || !snapshot.usagePermissionGranted) 0 else consistencyScore,
            confidenceLevel = sleepEstimate.confidence,
            confidenceReason = sleepEstimate.reason,
            morningGreeted = existing?.morningGreeted ?: false,
            morningGreetingText = existing?.morningGreetingText.orEmpty(),
            updatedAtMs = nowMs
        )
        db.dailySleepSummaryDao().upsert(entity)
        return entity
    }

    private fun computeRoutineDriftMinutes(
        ctx: Context,
        estimate: SleepIntelligenceEngine.SleepEstimation,
        priorDays: List<DailySleepSummaryEntity>
    ): Int {
        if (estimate.estimatedSleepStartMs <= 0L) return 0
        val sleepMin = minuteOfDay(estimate.estimatedSleepStartMs)
        val normalizedSleepMin = if (sleepMin < 360) sleepMin + 1440 else sleepMin
        val targetMin = LifeMonitorPreferences.getTargetBedtimeMinute(ctx).let {
            if (it < 360) it + 1440 else it
        }
        val baseline = if (priorDays.any { it.estimatedSleepStartMs > 0L }) {
            priorDays.filter { it.estimatedSleepStartMs > 0L }
                .map {
                    val m = minuteOfDay(it.estimatedSleepStartMs)
                    if (m < 360) m + 1440 else m
                }.average().toInt()
        } else {
            targetMin
        }
        return normalizedSleepMin - baseline
    }

    internal fun hourOf(timeMs: Long): Int = Calendar.getInstance().apply {
        timeInMillis = timeMs
    }.get(Calendar.HOUR_OF_DAY)

    internal fun minuteOfDay(timeMs: Long): Int = Calendar.getInstance().apply {
        timeInMillis = timeMs
    }.let { it.get(Calendar.HOUR_OF_DAY) * 60 + it.get(Calendar.MINUTE) }

    private fun isTimestampNight(timeMs: Long): Boolean = isNightHour(hourOf(timeMs))

    fun syncIfStaleInBackground(ctx: Context, minIntervalMs: Long = 30 * 60_000L) {
        val app = ctx.applicationContext
        if (LifeMonitorPreferences.isMonitoringPaused(app) || !hasUsageAccessPermission(app)) return
        val now = System.currentTimeMillis()
        if (now - LifeMonitorPreferences.getLastAutoSyncMs(app) < minIntervalMs) return
        LifeMonitorPreferences.setLastAutoSyncMs(app, now)
        Thread {
            try {
                kotlinx.coroutines.runBlocking {
                    syncTodayAndPersist(app, now)
                }
            } catch (_: Throwable) {
            }
        }.start()
    }
}
