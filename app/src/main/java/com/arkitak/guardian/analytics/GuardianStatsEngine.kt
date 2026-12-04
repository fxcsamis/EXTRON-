/*
 * Adapted from AmniShield GuardianStatsEngine & ShieldScore patterns
 * Copyright (C) Alhaq Studio / AmniShield Contributors — GPL-3.0
 */
package com.arkitak.guardian.analytics

import android.content.Context
import com.arkitak.guardian.core.TimeTools
import com.arkitak.guardian.data.AppUsageStat
import com.arkitak.guardian.data.FocusSessionState
import com.arkitak.guardian.data.GuardianAppCategory
import com.arkitak.guardian.data.GuardianDashboardSummary
import com.arkitak.guardian.data.GuardianRepository
import com.arkitak.guardian.data.ReelsBlockerConfig
import com.arkitak.guardian.data.ScreenTimeDay
import com.arkitak.guardian.data.StrikeModeStatus
import com.arkitak.guardian.data.StrikeStage
import com.arkitak.guardian.security.PermissionHelper
import org.json.JSONArray
import org.json.JSONObject

object GuardianStatsEngine {

    fun calculateShieldScore(
        todayMinutes: Int,
        dailyLimitMinutes: Int,
        accessibilityEnabled: Boolean,
        usageGranted: Boolean,
        reelsEnabled: Boolean,
        websiteEnabled: Boolean,
        strictModeEnabled: Boolean,
        focusActive: Boolean
    ): Int {
        var score = 50
        if (accessibilityEnabled) score += 15
        if (usageGranted) score += 10
        if (reelsEnabled) score += 8
        if (websiteEnabled) score += 7
        if (strictModeEnabled) score += 5
        if (focusActive) score += 5

        val ratio = if (dailyLimitMinutes > 0) todayMinutes.toFloat() / dailyLimitMinutes.toFloat() else 0f
        when {
            ratio > 1.2f -> score -= 25
            ratio >= 1.0f -> score -= 15
            ratio >= 0.9f -> score -= 8
            ratio >= 0.8f -> score -= 3
        }
        return score.coerceIn(0, 100)
    }

    suspend fun computeFocusStreakDays(context: Context, nowMs: Long = System.currentTimeMillis()): Int {
        val repo = GuardianRepository.getInstance(context)
        val sessions = repo.db.focusSessionDao().getRecent(90).filter { it.completed }
        if (sessions.isEmpty()) return 0
        val sessionDates = sessions.map { TimeTools.getCurrentDate(it.startedAtMs) }.toSet()
        var streak = 0
        for (offset in 0..30) {
            val dateKey = TimeTools.getCurrentDate(TimeTools.getStartOfDayMs(nowMs, offset))
            if (dateKey in sessionDates) {
                streak++
            } else if (offset > 0) {
                break
            }
        }
        return streak
    }

    suspend fun buildDashboardSummary(
        context: Context,
        nowMs: Long = System.currentTimeMillis()
    ): GuardianDashboardSummary {
        val app = context.applicationContext
        val repo = GuardianRepository.getInstance(app)
        val snap = repo.dataStore.getSnapshot()
        val dateKey = TimeTools.getCurrentDate(nowMs)
        val todayUsage = UsageStatsHelper.queryWindowUsage(app, TimeTools.getStartOfDayMs(nowMs), nowMs)
        val todayMinutes = ScreenTimeCalculator.getTodayScreenTimeMinutes(app, nowMs, preQueriedTodayUsage = todayUsage)
        val topApps = ScreenTimeCalculator.getTopAppsToday(app, limit = 15, nowMs = nowMs, preQueriedTodayUsage = todayUsage)
        val weeklyTrend = ScreenTimeCalculator.getScreenTimeHistory(app, days = 7, nowMs = nowMs, preQueriedTodayUsage = todayUsage)
        val sec = PermissionHelper.getSecurityStatus(app)

        val focusState = com.arkitak.guardian.focus.FocusEngine.getStatus(app, nowMs)
        val focusActive = focusState.isActive

        val limit = snap.strikeDailyLimitMinutes.coerceAtLeast(30)
        val usagePct = ((todayMinutes * 100.0) / limit).toInt().coerceAtLeast(0)
        val exceptionActive = snap.strikeExceptionUntilMs > nowMs
        val stage = when {
            !snap.strikeModeEnabled -> StrikeStage.NORMAL
            usagePct >= 100 || snap.strikeEnforcedDate == dateKey -> StrikeStage.STRIKE_ENFORCED_100
            usagePct >= 90 -> StrikeStage.WARNING_90
            usagePct >= 80 -> StrikeStage.WARNING_80
            else -> StrikeStage.NORMAL
        }
        val shieldScore = calculateShieldScore(
            todayMinutes = todayMinutes,
            dailyLimitMinutes = limit,
            accessibilityEnabled = sec.accessibilityEnabled,
            usageGranted = sec.usageAccessGranted,
            reelsEnabled = snap.reelsBlockerEnabled,
            websiteEnabled = snap.websiteBlockerEnabled,
            strictModeEnabled = snap.strictModeEnabled,
            focusActive = focusActive
        )

        val appRules = repo.db.appRuleDao().getAll()
        val activeAddictionRules = appRules.filter {
            it.isBlocked &&
                it.addictionLocked &&
                it.unbypassableUntilMs > nowMs &&
                (it.blockedUntilMs == 0L || it.blockedUntilMs > nowMs)
        }

        val strikeStatus = StrikeModeStatus(
            enabled = snap.strikeModeEnabled,
            todayScreenTimeMinutes = todayMinutes,
            dailyLimitMinutes = limit,
            usagePercent = usagePct,
            stage = stage,
            enforcedNow = snap.strikeModeEnabled && stage == StrikeStage.STRIKE_ENFORCED_100 && !exceptionActive,
            emergencyExceptionActive = exceptionActive,
            exceptionReason = if (exceptionActive) snap.strikeExceptionReason else "",
            exceptionUntilMs = snap.strikeExceptionUntilMs,
            restrictedCategories = snap.strikeRestrictedCategories.map { GuardianAppCategory.fromString(it) }.toSet(),
            shieldScore = shieldScore,
            activeAddictionLocksCount = activeAddictionRules.size,
            addictedAppsDetected = activeAddictionRules.map { "${it.appLabel} (${it.packageName})" },
            addictionMonitoringEnabled = snap.strikeAddictionMonitoringEnabled,
            perAppAddictionMinutes = snap.strikePerAppAddictionMinutes,
            perAppLockHours = snap.strikePerAppLockHours
        )

        val reelsConfig = ReelsBlockerConfig(
            enabled = snap.reelsBlockerEnabled,
            responseMode = snap.reelsResponseMode,
            instagramEnabled = snap.reelsInstagramEnabled,
            youtubeShortsEnabled = snap.reelsYoutubeEnabled,
            tiktokEnabled = snap.reelsTiktokEnabled,
            facebookReelsEnabled = snap.reelsFacebookEnabled,
            snapchatSpotlightEnabled = snap.reelsSnapchatEnabled,
            browserShortsEnabled = snap.reelsBrowserShortsEnabled,
            allowInstagramInbox = snap.reelsAllowIgInbox,
            dailyLimit = snap.reelsDailyLimit,
            interceptedToday = repo.dataStore.getTodayCounter("reels_intercepted", nowMs)
        )

        val blockedToday = repo.db.auditDao().countInterceptionsForDate(dateKey)
        val blockedAppsCount = appRules.count { it.isBlocked && (it.blockedUntilMs == 0L || it.blockedUntilMs > nowMs) }
        val webRulesCount = repo.db.websiteRuleDao().getAll().count { it.isEnabled }
        val kwRulesCount = repo.db.keywordRuleDao().getAll().count { it.isEnabled }
        val streak = computeFocusStreakDays(app, nowMs)

        return GuardianDashboardSummary(
            dateKey = dateKey,
            todayScreenTimeMinutes = todayMinutes,
            dailyLimitMinutes = limit,
            remainingMinutes = (limit - todayMinutes).coerceAtLeast(0),
            shieldScore = shieldScore,
            focusStreakDays = streak,
            blockedTodayCount = blockedToday,
            reelsBlockedToday = reelsConfig.interceptedToday,
            blockedAppsCount = blockedAppsCount,
            websiteRulesCount = webRulesCount,
            keywordRulesCount = kwRulesCount,
            focusStatus = focusState,
            strikeStatus = strikeStatus,
            reelsConfig = reelsConfig,
            securityStatus = sec,
            topApps = topApps,
            weeklyTrend = weeklyTrend
        )
    }

    suspend fun buildUsageReportJson(
        context: Context,
        period: String = "weekly",
        nowMs: Long = System.currentTimeMillis()
    ): JSONObject {
        val days = when (period.lowercase()) {
            "daily", "today" -> 1
            "monthly", "month" -> 30
            else -> 7
        }
        val todayUsage = UsageStatsHelper.queryWindowUsage(context, TimeTools.getStartOfDayMs(nowMs), nowMs)
        val history = ScreenTimeCalculator.getScreenTimeHistory(context, days, nowMs, preQueriedTodayUsage = todayUsage)
        val topApps = ScreenTimeCalculator.getTopAppsToday(context, limit = 20, nowMs = nowMs, preQueriedTodayUsage = todayUsage)
        val categoryTotals = LinkedHashMap<String, Int>()
        topApps.forEach { app ->
            categoryTotals[app.category.name] = (categoryTotals[app.category.name] ?: 0) + app.foregroundMinutes
        }
        val totalPeriodMin = history.sumOf { it.minutes }
        val avgMin = if (history.isNotEmpty()) totalPeriodMin / history.size else 0

        val daysJson = JSONArray()
        history.forEach { d: ScreenTimeDay ->
            daysJson.put(
                JSONObject()
                    .put("date", d.dateKey)
                    .put("day", d.dayOfWeek)
                    .put("minutes", d.minutes)
            )
        }
        val appsJson = JSONArray()
        topApps.forEach { a: AppUsageStat ->
            appsJson.put(
                JSONObject()
                    .put("packageName", a.packageName)
                    .put("appLabel", a.appLabel)
                    .put("category", a.category.name)
                    .put("minutesToday", a.foregroundMinutes)
                    .put("launchCount", a.launchCount)
                    .put("blocked", a.isBlockedNow)
            )
        }
        val catJson = JSONObject()
        categoryTotals.forEach { (k, v) -> catJson.put(k, v) }

        return JSONObject()
            .put("success", true)
            .put("period", period)
            .put("daysCount", history.size)
            .put("totalMinutes", totalPeriodMin)
            .put("averageDailyMinutes", avgMin)
            .put("history", daysJson)
            .put("topAppsToday", appsJson)
            .put("categoryBreakdownToday", catJson)
            .put("message", "${period.replaceFirstChar { it.uppercase() }} report: total=${totalPeriodMin}m, avg=${avgMin}m/day across ${history.size} day(s).")
    }
}
