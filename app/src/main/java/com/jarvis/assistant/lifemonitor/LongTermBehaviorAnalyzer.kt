package com.jarvis.assistant.lifemonitor

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Multi-day & multi-week behavioral trend analyzer + post-intervention adaptive feedback engine.
 *
 * KEY INVARIANTS:
 * 1. NEVER makes restrictive blocking decisions from a single day (or 2 days) of elevated usage.
 *    Requires multi-day longitudinal evidence (`effectiveMinDays = minDaysForDecision.coerceAtLeast(3)`,
 *    production default = 5 active days). Short spikes are logged strictly as `OBSERVING`.
 * 2. Distinguishes sub-activity addiction (e.g. Instagram Reels / Facebook Stories / YouTube Shorts)
 *    from general app use so it applies targeted `ACTIVITY_BACK_BLOCK` (closing only that feed/reel)
 *    while leaving the parent app / messaging usable, reserving `FULL_APP_RESTRICT` for whole-app
 *    compulsive overuse (e.g. Messenger or unmanaged games/apps).
 * 3. Re-evaluates active interventions over subsequent days and automatically RELAXES restrictions
 *    when sustained usage drops (>= 30%), or ESCALATES persistent unheeded nudges.
 */
object LongTermBehaviorAnalyzer {

    const val DEFAULT_WINDOW_DAYS = 14
    const val DEFAULT_MIN_DAYS_FOR_DECISION = 5
    const val MIN_CONFIGURABLE_DAYS = 3
    const val EVALUATION_INTERVAL_MS = 48L * 3_600_000L

    private const val SUB_STUDY = "STUDY"
    private const val SUB_CALLS = "CALLS"
    private const val SUB_ALL = "ALL_APP"
    private val TARGETABLE_SUB_ACTIVITIES = setOf("REELS", "SHORTS", "STORIES", "EXPLORE", "WATCH")

    data class BehaviorTrendItem(
        val id: String,
        val targetPackage: String,
        val targetLabel: String,
        val subActivity: String,
        val daysObserved: Int,
        val baselineAvgMinutes: Double,
        val recentAvgMinutes: Double,
        val trendSlopePercent: Double,
        val nightAvgMinutes: Double,
        val interventionType: String,
        val status: String,
        val reason: String
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("id", id)
            .put("packageName", targetPackage)
            .put("appLabel", targetLabel)
            .put("subActivity", subActivity)
            .put("daysObserved", daysObserved)
            .put("baselineAvgMinutes", (baselineAvgMinutes * 10).roundToInt() / 10.0)
            .put("recentAvgMinutes", (recentAvgMinutes * 10).roundToInt() / 10.0)
            .put("trendSlopePercent", (trendSlopePercent * 10).roundToInt() / 10.0)
            .put("nightAvgMinutes", (nightAvgMinutes * 10).roundToInt() / 10.0)
            .put("interventionType", interventionType)
            .put("status", status)
            .put("reason", reason)
    }

    data class BehaviorAnalysisReport(
        val windowDays: Int,
        val minDaysRequired: Int,
        val distinctDaysObserved: Int,
        val trends: List<BehaviorTrendItem>,
        val activeInterventions: List<BehavioralInterventionEntity>,
        val relaxedCount: Int,
        val escalatedCount: Int,
        val summaryMessage: String,
        val normalBaselineMinutes: Int = LifeMonitorPreferences.DEFAULT_NORMAL_SCREENTIME_MINUTES,
        val avgDailyScreenTimeMinutes: Double = 0.0,
        val latestDailyScreenTimeMinutes: Int = 0,
        val daysOverNormalBaseline: Int = 0,
        val postBaselineDeepAnalysisActive: Boolean = false
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("success", true)
            .put("windowDays", windowDays)
            .put("minDaysRequired", minDaysRequired)
            .put("distinctDaysObserved", distinctDaysObserved)
            .put("normalBaselineMinutes", normalBaselineMinutes)
            .put("avgDailyScreenTimeMinutes", (avgDailyScreenTimeMinutes * 10).roundToInt() / 10.0)
            .put("latestDailyScreenTimeMinutes", latestDailyScreenTimeMinutes)
            .put("daysOverNormalBaseline", daysOverNormalBaseline)
            .put("postBaselineDeepAnalysisActive", postBaselineDeepAnalysisActive)
            .put("relaxedCount", relaxedCount)
            .put("escalatedCount", escalatedCount)
            .put("trends", JSONArray().apply { trends.forEach { put(it.toJson()) } })
            .put("activeInterventions", JSONArray().apply { activeInterventions.forEach { put(interventionToJson(it)) } })
            .put("message", summaryMessage)
    }

    fun interventionToJson(item: BehavioralInterventionEntity): JSONObject = JSONObject()
        .put("id", item.id)
        .put("packageName", item.targetPackage)
        .put("appLabel", item.targetLabel)
        .put("subActivity", item.subActivity)
        .put("interventionType", item.interventionType)
        .put("status", item.status)
        .put("windowDaysAnalyzed", item.windowDaysAnalyzed)
        .put("baselineAvgMinutes", (item.baselineAvgMinutes * 10).roundToInt() / 10.0)
        .put("recentAvgMinutes", (item.recentAvgMinutes * 10).roundToInt() / 10.0)
        .put("trendSlopePercent", (item.trendSlopePercent * 10).roundToInt() / 10.0)
        .put("currentAvgMinutesAfter", (item.currentAvgMinutesAfter * 10).roundToInt() / 10.0)
        .put("reason", item.reason)
        .put("lastEvaluatedMs", item.lastEvaluatedMs)

    suspend fun runAnalysisAndUpdateInterventions(
        ctx: Context,
        windowDays: Int = DEFAULT_WINDOW_DAYS,
        minDaysForDecision: Int = DEFAULT_MIN_DAYS_FOR_DECISION,
        nowMs: Long = System.currentTimeMillis()
    ): BehaviorAnalysisReport {
        val app = ctx.applicationContext
        val cleanWindow = windowDays.coerceIn(7, 30)
        val effectiveMinDays = minDaysForDecision.coerceAtLeast(MIN_CONFIGURABLE_DAYS)
        val fromMs = nowMs - (cleanWindow.toLong() * 86_400_000L)
        val fromDateKey = LifeMonitorPreferences.dateKey(fromMs)

        val db = LifeMonitorDatabase.getInstance(app)
        val sessions = db.activitySessionDao().getFromDate(fromDateKey)
        val subActivities = db.inAppActivityDailyDao().getFromDate(fromDateKey)
        val sleepSummaries = db.dailySleepSummaryDao().getRecent(cleanWindow)
        val interventionDao = db.behavioralInterventionDao()
        val existingById = interventionDao.getAll().associateBy { it.id }

        val normalBaselineMin = LifeMonitorPreferences.getNormalDailyScreenTimeMinutes(app)
        val todayDateKey = LifeMonitorPreferences.dateKey(nowMs)

        // Aggregate TOTAL screen time across all non-self apps per dateKey to track 5h normal baseline crossings
        val totalScreenTimeMsByDate = HashMap<String, Long>()
        sessions.forEach { s ->
            if (s.packageName == app.packageName) return@forEach
            totalScreenTimeMsByDate.merge(s.dateKey, s.durationMs, Long::plus)
        }
        sleepSummaries.forEach { ds ->
            if (ds.dateKey >= fromDateKey) {
                val existingMs = totalScreenTimeMsByDate[ds.dateKey] ?: 0L
                if (ds.totalScreenTimeMs > existingMs) {
                    totalScreenTimeMsByDate[ds.dateKey] = ds.totalScreenTimeMs
                }
            }
        }

        val allDates = (sessions.map { it.dateKey } + subActivities.map { it.dateKey } + totalScreenTimeMsByDate.keys)
            .distinct()
            .sorted()
        val screenTimeMinsList = allDates.mapNotNull { d ->
            totalScreenTimeMsByDate[d]?.let { it / 60_000.0 }
        }
        val avgDailyScreenMin = if (screenTimeMinsList.isNotEmpty()) screenTimeMinsList.average() else 0.0
        val latestDateKey = allDates.lastOrNull() ?: todayDateKey
        val latestDailyScreenMin = ((totalScreenTimeMsByDate[todayDateKey]
            ?: totalScreenTimeMsByDate[latestDateKey]
            ?: 0L) / 60_000L).toInt()
        val daysOverNormalBaseline = screenTimeMinsList.count { it > normalBaselineMin.toDouble() }
        val postBaselineDeepAnalysis = daysOverNormalBaseline > 0 || avgDailyScreenMin > normalBaselineMin.toDouble()

        val labelByPkg = HashMap<String, String>()
        sessions.forEach { if (it.appLabel.isNotBlank()) labelByPkg[it.packageName] = it.appLabel }
        subActivities.forEach { if (it.appLabel.isNotBlank()) labelByPkg[it.packageName] = it.appLabel }

        // Aggregate daily app totals (minutes per dateKey per pkg)
        val appDailyMs = HashMap<String, MutableMap<String, Long>>()
        val appNightMs = HashMap<String, MutableMap<String, Long>>()
        sessions.forEach { s ->
            if (s.packageName == app.packageName) return@forEach
            val cat = s.category
            if (cat == ActivityMonitoringEngine.CAT_STUDY) return@forEach
            appDailyMs.getOrPut(s.packageName) { HashMap() }
                .merge(s.dateKey, s.durationMs, Long::plus)
            if (s.isNightUsage) {
                appNightMs.getOrPut(s.packageName) { HashMap() }
                    .merge(s.dateKey, s.durationMs, Long::plus)
            }
        }

        // Aggregate daily sub-activity totals per (pkg, subActivity)
        val subDailyMs = HashMap<Pair<String, String>, MutableMap<String, Long>>()
        val subNightMs = HashMap<Pair<String, String>, MutableMap<String, Long>>()
        subActivities.forEach { sa ->
            if (sa.packageName == app.packageName) return@forEach
            if (sa.subActivity == SUB_STUDY || sa.subActivity == SUB_CALLS) {
                return@forEach
            }
            val key = sa.packageName to sa.subActivity
            subDailyMs.getOrPut(key) { HashMap() }.merge(sa.dateKey, sa.durationMs, Long::plus)
            if (sa.nightDurationMs > 0L) {
                subNightMs.getOrPut(key) { HashMap() }.merge(sa.dateKey, sa.nightDurationMs, Long::plus)
            }
        }

        val trends = ArrayList<BehaviorTrendItem>()
        var relaxedCount = 0
        var escalatedCount = 0

        // 1. Evaluate sub-activity streams first (Reels, Stories, Shorts, Explore, Watch)
        val packagesWithSubBlocking = HashSet<String>()
        for ((pkgAndSub, dailyMap) in subDailyMs) {
            val (pkg, sub) = pkgAndSub
            if (sub !in TARGETABLE_SUB_ACTIVITIES) continue
            val label = labelByPkg[pkg] ?: pkg.substringAfterLast('.')
            val item = evaluateSeries(
                pkg = pkg,
                label = label,
                subActivity = sub,
                dailyMap = dailyMap,
                nightMap = subNightMs[pkgAndSub].orEmpty(),
                parentDailyMap = appDailyMs[pkg].orEmpty(),
                effectiveMinDays = effectiveMinDays,
                existing = existingById["$pkg|$sub"],
                nowMs = nowMs,
                isSubActivity = true,
                normalBaselineMin = normalBaselineMin,
                daysOverNormalBaseline = daysOverNormalBaseline,
                postBaselineDeepAnalysis = postBaselineDeepAnalysis
            )
            trends += item
            val saved = persistTrendDecision(
                dao = interventionDao,
                existing = existingById[item.id],
                item = item,
                windowDays = allDates.size.coerceAtLeast(item.daysObserved),
                nowMs = nowMs
            )
            if (saved.status == "RELAXED" && existingById[item.id]?.status in setOf("ACTIVE", "ESCALATED")) {
                relaxedCount++
            }
            if (saved.status == "ESCALATED" && existingById[item.id]?.status != "ESCALATED") {
                escalatedCount++
            }
            if (saved.status in setOf("ACTIVE", "ESCALATED") && saved.interventionType == "ACTIVITY_BACK_BLOCK") {
                packagesWithSubBlocking += pkg
            }
        }

        // 2. Evaluate whole-app series (e.g., Messenger, TikTok, games, or apps where distraction spans the whole app)
        for ((pkg, dailyMap) in appDailyMs) {
            val label = labelByPkg[pkg] ?: pkg.substringAfterLast('.')
            val cat = ActivityMonitoringEngine.classifyPackage(pkg, label)
            val isEligibleApp = cat in setOf(
                ActivityMonitoringEngine.CAT_SOCIAL,
                ActivityMonitoringEngine.CAT_REELS,
                ActivityMonitoringEngine.CAT_GAMING,
                ActivityMonitoringEngine.CAT_COMMUNICATION
            )
            if (!isEligibleApp) continue

            // If we already enforce sub-activity blocking on Instagram/YouTube/Facebook, only restrict the whole app
            // if overall non-messaging usage still explodes separately; messaging-heavy apps use SUB_ALL.
            val subKey = SUB_ALL
            val item = evaluateSeries(
                pkg = pkg,
                label = label,
                subActivity = subKey,
                dailyMap = dailyMap,
                nightMap = appNightMs[pkg].orEmpty(),
                parentDailyMap = dailyMap,
                effectiveMinDays = effectiveMinDays,
                existing = existingById["$pkg|$subKey"],
                nowMs = nowMs,
                isSubActivity = false,
                suppressFullBlockBecauseSubTargeted = pkg in packagesWithSubBlocking,
                normalBaselineMin = normalBaselineMin,
                daysOverNormalBaseline = daysOverNormalBaseline,
                postBaselineDeepAnalysis = postBaselineDeepAnalysis
            )
            trends += item
            val saved = persistTrendDecision(
                dao = interventionDao,
                existing = existingById[item.id],
                item = item,
                windowDays = allDates.size.coerceAtLeast(item.daysObserved),
                nowMs = nowMs
            )
            if (saved.status == "RELAXED" && existingById[item.id]?.status in setOf("ACTIVE", "ESCALATED")) {
                relaxedCount++
            }
            if (saved.status == "ESCALATED" && existingById[item.id]?.status != "ESCALATED") {
                escalatedCount++
            }
        }

        val activeList = interventionDao.getActive()
        com.arkitak.guardian.data.GuardianRepository.getInstance(app).warmCaches()

        val summary = buildSummaryMessage(
            distinctDays = allDates.size,
            minDays = effectiveMinDays,
            trends = trends,
            active = activeList,
            relaxed = relaxedCount,
            escalated = escalatedCount,
            normalBaselineMin = normalBaselineMin,
            latestDailyScreenMin = latestDailyScreenMin,
            daysOverBaseline = daysOverNormalBaseline,
            postBaselineDeepAnalysis = postBaselineDeepAnalysis
        )
        return BehaviorAnalysisReport(
            windowDays = cleanWindow,
            minDaysRequired = effectiveMinDays,
            distinctDaysObserved = allDates.size,
            trends = trends.sortedByDescending { it.recentAvgMinutes },
            activeInterventions = activeList,
            relaxedCount = relaxedCount,
            escalatedCount = escalatedCount,
            summaryMessage = summary,
            normalBaselineMinutes = normalBaselineMin,
            avgDailyScreenTimeMinutes = avgDailyScreenMin,
            latestDailyScreenTimeMinutes = latestDailyScreenMin,
            daysOverNormalBaseline = daysOverNormalBaseline,
            postBaselineDeepAnalysisActive = postBaselineDeepAnalysis
        )
    }

    private fun evaluateSeries(
        pkg: String,
        label: String,
        subActivity: String,
        dailyMap: Map<String, Long>,
        nightMap: Map<String, Long>,
        parentDailyMap: Map<String, Long>,
        effectiveMinDays: Int,
        existing: BehavioralInterventionEntity?,
        nowMs: Long,
        isSubActivity: Boolean,
        suppressFullBlockBecauseSubTargeted: Boolean = false,
        normalBaselineMin: Int = LifeMonitorPreferences.DEFAULT_NORMAL_SCREENTIME_MINUTES,
        daysOverNormalBaseline: Int = 0,
        postBaselineDeepAnalysis: Boolean = false
    ): BehaviorTrendItem {
        val id = "$pkg|$subActivity"
        val sortedDates = dailyMap.keys.sorted()
        val daysObserved = sortedDates.size

        if (daysObserved == 0) {
            return BehaviorTrendItem(
                id, pkg, label, subActivity, 0, 0.0, 0.0, 0.0, 0.0,
                "NONE", "OBSERVING", "No recorded activity yet."
            )
        }

        val minutesByDate = sortedDates.map { d -> (dailyMap[d] ?: 0L) / 60_000.0 }
        val nightAvgMin = sortedDates.sumOf { d -> (nightMap[d] ?: 0L) / 60_000.0 } / daysObserved.toDouble()

        // Split into baseline half & recent half (at least 2 days in recent when >= 3 days exist)
        val recentCount = when {
            daysObserved <= 2 -> daysObserved
            daysObserved <= 4 -> 2
            else -> (daysObserved / 2).coerceAtLeast(2)
        }
        val splitIdx = (daysObserved - recentCount).coerceAtLeast(0)
        val baselineSlice = if (splitIdx > 0) minutesByDate.subList(0, splitIdx) else minutesByDate
        val recentSlice = minutesByDate.subList(splitIdx, daysObserved)

        val baselineAvg = baselineSlice.average().takeIf { !it.isNaN() } ?: 0.0
        val recentAvg = recentSlice.average().takeIf { !it.isNaN() } ?: 0.0
        val slopePercent = when {
            baselineAvg >= 5.0 -> ((recentAvg - baselineAvg) / baselineAvg) * 100.0
            recentAvg >= 15.0 -> 100.0
            else -> 0.0
        }

        // Strict single-day / short-window safeguard
        if (daysObserved < effectiveMinDays) {
            return BehaviorTrendItem(
                id = id,
                targetPackage = pkg,
                targetLabel = label,
                subActivity = subActivity,
                daysObserved = daysObserved,
                baselineAvgMinutes = baselineAvg,
                recentAvgMinutes = recentAvg,
                trendSlopePercent = slopePercent,
                nightAvgMinutes = nightAvgMin,
                interventionType = "NONE",
                status = "OBSERVING",
                reason = "Multi-day evidence insufficient ($daysObserved/$effectiveMinDays days); single-day usage never triggers restrictions."
            )
        }

        // Respect manual owner dismissal for this target
        if (existing != null && existing.status == "DISMISSED" && nowMs < existing.nextEvaluationMs) {
            return BehaviorTrendItem(
                id, pkg, label, subActivity, daysObserved, baselineAvg, recentAvg, slopePercent, nightAvgMin,
                "NONE", "DISMISSED", existing.reason
            )
        }

        // Post-intervention evaluation: automatically relax if sustained reduction achieved
        if (existing != null && existing.status in setOf("ACTIVE", "ESCALATED") && existing.interventionType != "NONE") {
            val createdDate = LifeMonitorPreferences.dateKey(existing.createdAtMs)
            val postDates = sortedDates.filter { it > createdDate }
            val postAvg = if (postDates.isNotEmpty()) {
                postDates.map { (dailyMap[it] ?: 0L) / 60_000.0 }.average()
            } else {
                recentAvg
            }
            val reducedEnough = postDates.size >= 2 && (postAvg <= existing.recentAvgMinutes * 0.65 || postAvg <= existing.baselineAvgMinutes * 0.75)
            val windowElapsed = nowMs >= existing.nextEvaluationMs
            if (reducedEnough && (windowElapsed || postDates.size >= 2)) {
                return BehaviorTrendItem(
                    id = id,
                    targetPackage = pkg,
                    targetLabel = label,
                    subActivity = subActivity,
                    daysObserved = daysObserved,
                    baselineAvgMinutes = existing.baselineAvgMinutes,
                    recentAvgMinutes = postAvg,
                    trendSlopePercent = slopePercent,
                    nightAvgMinutes = nightAvgMin,
                    interventionType = "NONE",
                    status = "RELAXED",
                    reason = "Sustained improvement over ${postDates.size} days (${postAvg.roundToInt()}m/day vs prior ${existing.recentAvgMinutes.roundToInt()}m/day); restriction automatically relaxed."
                )
            }
            if (existing.interventionType == "NUDGE" && windowElapsed && postAvg > existing.recentAvgMinutes * 1.15) {
                val escalatedType = if (isSubActivity) "ACTIVITY_BACK_BLOCK" else "FULL_APP_RESTRICT"
                return BehaviorTrendItem(
                    id = id,
                    targetPackage = pkg,
                    targetLabel = label,
                    subActivity = subActivity,
                    daysObserved = daysObserved,
                    baselineAvgMinutes = baselineAvg,
                    recentAvgMinutes = postAvg,
                    trendSlopePercent = slopePercent,
                    nightAvgMinutes = nightAvgMin,
                    interventionType = escalatedType,
                    status = "ESCALATED",
                    reason = "Nudge was insufficient (${postAvg.roundToInt()}m/day kept climbing); escalated to $escalatedType."
                )
            }
            return BehaviorTrendItem(
                id = id,
                targetPackage = pkg,
                targetLabel = label,
                subActivity = subActivity,
                daysObserved = daysObserved,
                baselineAvgMinutes = existing.baselineAvgMinutes,
                recentAvgMinutes = postAvg,
                trendSlopePercent = slopePercent,
                nightAvgMinutes = nightAvgMin,
                interventionType = existing.interventionType,
                status = existing.status,
                reason = existing.reason
            )
        }

        // Fresh decision based on multi-day sustained pattern
        val totalAppMinRecent = recentSlice.indices.sumOf { idx ->
            val d = sortedDates[splitIdx + idx]
            (parentDailyMap[d] ?: 0L) / 60_000.0
        } / recentSlice.size.toDouble()
        val subShareOfApp = if (totalAppMinRecent > 1.0) (recentAvg / totalAppMinRecent).coerceIn(0.0, 1.0) else 1.0

        val isRisingSignificantly = slopePercent >= 25.0 && recentAvg >= 25.0
        val isSustainedHigh = recentAvg >= 45.0 && (slopePercent >= 10.0 || nightAvgMin >= 12.0)
        // Post-5h deep analysis: once user crosses their 5h/day normal screentime baseline repeatedly, monitor rising loops more strictly
        val deepPost5hSubTrigger = postBaselineDeepAnalysis &&
            daysOverNormalBaseline >= 2 &&
            recentAvg >= 30.0 &&
            (slopePercent >= 10.0 || nightAvgMin >= 8.0)

        val baselineTag = if (postBaselineDeepAnalysis) {
            " | Post-${normalBaselineMin / 60}h baseline deep analysis ($daysOverNormalBaseline day(s) > ${normalBaselineMin}m)"
        } else {
            ""
        }

        return if (isSubActivity) {
            when {
                isRisingSignificantly || isSustainedHigh || deepPost5hSubTrigger -> {
                    val sharePct = (subShareOfApp * 100).roundToInt()
                    BehaviorTrendItem(
                        id = id,
                        targetPackage = pkg,
                        targetLabel = label,
                        subActivity = subActivity,
                        daysObserved = daysObserved,
                        baselineAvgMinutes = baselineAvg,
                        recentAvgMinutes = recentAvg,
                        trendSlopePercent = slopePercent,
                        nightAvgMinutes = nightAvgMin,
                        interventionType = "ACTIVITY_BACK_BLOCK",
                        status = "ACTIVE",
                        reason = "$label $subActivity rose +${slopePercent.roundToInt()}% across $daysObserved days (${baselineAvg.roundToInt()}m -> ${recentAvg.roundToInt()}m/day, $sharePct% of app use)$baselineTag; blocking only $subActivity via Back while keeping $label usable."
                    )
                }
                (slopePercent >= 15.0 && recentAvg >= 15.0) || (postBaselineDeepAnalysis && recentAvg >= 20.0 && slopePercent >= 8.0) -> {
                    BehaviorTrendItem(
                        id = id,
                        targetPackage = pkg,
                        targetLabel = label,
                        subActivity = subActivity,
                        daysObserved = daysObserved,
                        baselineAvgMinutes = baselineAvg,
                        recentAvgMinutes = recentAvg,
                        trendSlopePercent = slopePercent,
                        nightAvgMinutes = nightAvgMin,
                        interventionType = "NUDGE",
                        status = "ACTIVE",
                        reason = "$label $subActivity drifting up (+${slopePercent.roundToInt()}% over $daysObserved days)$baselineTag; monitoring with early nudge."
                    )
                }
                else -> BehaviorTrendItem(
                    id, pkg, label, subActivity, daysObserved, baselineAvg, recentAvg, slopePercent, nightAvgMin,
                    "NONE", "OBSERVING", "Usage stable over $daysObserved days (${recentAvg.roundToInt()}m/day)."
                )
            }
        } else {
            val deepPost5hWholeTrigger = postBaselineDeepAnalysis &&
                daysOverNormalBaseline >= 2 &&
                recentAvg >= 55.0 &&
                (slopePercent >= 15.0 || nightAvgMin >= 10.0)
            val wholeAppThresholdHigh = (recentAvg >= 70.0 && (slopePercent >= 25.0 || nightAvgMin >= 18.0)) ||
                (recentAvg >= 95.0 && daysObserved >= effectiveMinDays) ||
                deepPost5hWholeTrigger
            when {
                suppressFullBlockBecauseSubTargeted -> BehaviorTrendItem(
                    id, pkg, label, subActivity, daysObserved, baselineAvg, recentAvg, slopePercent, nightAvgMin,
                    "NONE", "OBSERVING", "Targeted sub-activity guard active on $label; whole app kept open."
                )
                wholeAppThresholdHigh -> BehaviorTrendItem(
                    id = id,
                    targetPackage = pkg,
                    targetLabel = label,
                    subActivity = subActivity,
                    daysObserved = daysObserved,
                    baselineAvgMinutes = baselineAvg,
                    recentAvgMinutes = recentAvg,
                    trendSlopePercent = slopePercent,
                    nightAvgMinutes = nightAvgMin,
                    interventionType = "FULL_APP_RESTRICT",
                    status = "ACTIVE",
                    reason = "$label general/messaging usage averaged ${recentAvg.roundToInt()}m/day (+${slopePercent.roundToInt()}% across $daysObserved days, night ${nightAvgMin.roundToInt()}m/day)$baselineTag; applying temporary app guard."
                )
                (slopePercent >= 20.0 && recentAvg >= 30.0) || (postBaselineDeepAnalysis && recentAvg >= 20.0 && slopePercent >= 12.0) -> BehaviorTrendItem(
                    id, pkg, label, subActivity, daysObserved, baselineAvg, recentAvg, slopePercent, nightAvgMin,
                    "NUDGE", "ACTIVE", "$label usage climbing (+${slopePercent.roundToInt()}% over $daysObserved days)$baselineTag; early nudge active."
                )
                else -> BehaviorTrendItem(
                    id, pkg, label, subActivity, daysObserved, baselineAvg, recentAvg, slopePercent, nightAvgMin,
                    "NONE", "OBSERVING", "Usage balanced over $daysObserved days (${recentAvg.roundToInt()}m/day)."
                )
            }
        }
    }

    private suspend fun persistTrendDecision(
        dao: BehavioralInterventionDao,
        existing: BehavioralInterventionEntity?,
        item: BehaviorTrendItem,
        windowDays: Int,
        nowMs: Long
    ): BehavioralInterventionEntity {
        val created = if (existing != null && existing.status == item.status && existing.interventionType == item.interventionType) {
            existing.createdAtMs
        } else {
            nowMs
        }
        val nextEval = if (existing != null && existing.status == item.status && existing.interventionType == item.interventionType) {
            existing.nextEvaluationMs
        } else {
            nowMs + EVALUATION_INTERVAL_MS
        }
        val entity = BehavioralInterventionEntity(
            id = item.id,
            targetPackage = item.targetPackage,
            targetLabel = item.targetLabel,
            subActivity = item.subActivity,
            interventionType = item.interventionType,
            status = item.status,
            windowDaysAnalyzed = windowDays,
            baselineAvgMinutes = item.baselineAvgMinutes,
            recentAvgMinutes = item.recentAvgMinutes,
            trendSlopePercent = item.trendSlopePercent,
            currentAvgMinutesAfter = if (item.status in setOf("ACTIVE", "ESCALATED", "RELAXED")) item.recentAvgMinutes else 0.0,
            reason = item.reason,
            createdAtMs = created,
            lastEvaluatedMs = nowMs,
            nextEvaluationMs = nextEval
        )
        dao.upsert(entity)
        return entity
    }

    suspend fun relaxOrDismissIntervention(
        ctx: Context,
        idOrPackage: String,
        dismiss: Boolean = false,
        reason: String = "",
        nowMs: Long = System.currentTimeMillis()
    ): JSONObject {
        val app = ctx.applicationContext
        val dao = LifeMonitorDatabase.getInstance(app).behavioralInterventionDao()
        val all = dao.getAll()
        val targets = all.filter {
            it.id.equals(idOrPackage, ignoreCase = true) ||
                it.targetPackage.equals(idOrPackage, ignoreCase = true) ||
                it.targetLabel.equals(idOrPackage, ignoreCase = true)
        }
        if (targets.isEmpty()) {
            return JSONObject().put("success", false).put("message", "No intervention found matching '$idOrPackage'.")
        }
        val nextStatus = if (dismiss) "DISMISSED" else "RELAXED"
        val cleanReason = reason.trim().ifBlank {
            if (dismiss) "Owner dismissed restriction" else "Manually relaxed"
        }
        for (item in targets) {
            dao.upsert(
                item.copy(
                    status = nextStatus,
                    interventionType = "NONE",
                    reason = cleanReason,
                    lastEvaluatedMs = nowMs,
                    nextEvaluationMs = nowMs + 7L * 86_400_000L
                )
            )
        }
        com.arkitak.guardian.data.GuardianRepository.getInstance(app).warmCaches()
        return JSONObject()
            .put("success", true)
            .put("updatedCount", targets.size)
            .put("status", nextStatus)
            .put("message", "Updated ${targets.size} intervention(s) for '$idOrPackage' -> $nextStatus.")
    }

    private fun buildSummaryMessage(
        distinctDays: Int,
        minDays: Int,
        trends: List<BehaviorTrendItem>,
        active: List<BehavioralInterventionEntity>,
        relaxed: Int,
        escalated: Int,
        normalBaselineMin: Int,
        latestDailyScreenMin: Int,
        daysOverBaseline: Int,
        postBaselineDeepAnalysis: Boolean
    ): String {
        val baselineNote = buildString {
            append("Baseline: ${normalBaselineMin / 60}h (${normalBaselineMin}m/day)")
            if (latestDailyScreenMin > 0) {
                append(", latest=${latestDailyScreenMin}m")
                if (latestDailyScreenMin > normalBaselineMin) {
                    append(" (+${latestDailyScreenMin - normalBaselineMin}m over 5h -> Deep Analysis ACTIVE)")
                } else {
                    append(" (within normal baseline)")
                }
            }
            if (daysOverBaseline > 0) {
                append(", daysOverBaseline=$daysOverBaseline")
            }
            if (postBaselineDeepAnalysis) {
                append(" [Post-${normalBaselineMin / 60}h Deep Monitoring ON]")
            }
        }
        if (distinctDays < minDays) {
            return "Observed $distinctDays/$minDays days so far ($baselineNote). No restrictions activated yet — ARKITAK requires multi-day evidence before intervening."
        }
        val activeBlocking = active.filter { it.interventionType in setOf("ACTIVITY_BACK_BLOCK", "FULL_APP_RESTRICT") }
        return buildString {
            append("Analyzed $distinctDays day(s) (${trends.size} streams) | $baselineNote. ")
            if (activeBlocking.isEmpty()) {
                append("No active app/sub-activity restrictions right now.")
            } else {
                append("Active guards (${activeBlocking.size}): ")
                append(activeBlocking.joinToString("; ") { "${it.targetLabel} [${it.subActivity}] -> ${it.interventionType}" })
                append(".")
            }
            if (relaxed > 0) append(" Auto-relaxed $relaxed restriction(s) after sustained drop.")
            if (escalated > 0) append(" Escalated $escalated persistent trend(s).")
        }
    }
}
