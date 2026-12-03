/*
 * Adapted from AmniShield ScreenTimeCalculator
 * Copyright (C) Alhaq Studio / AmniShield Contributors — GPL-3.0
 */
package com.arkitak.guardian.analytics

import android.content.Context
import com.arkitak.guardian.core.AppCategoryClassifier
import com.arkitak.guardian.core.GuardianAuditLogger
import com.arkitak.guardian.core.TimeTools
import com.arkitak.guardian.data.AppUsageStat
import com.arkitak.guardian.data.GuardianAppCategory
import com.arkitak.guardian.data.GuardianKeys
import com.arkitak.guardian.data.GuardianRepository
import com.arkitak.guardian.data.ScreenTimeDay
import java.util.TimeZone

object ScreenTimeCalculator {

    /**
     * Checks whether midnight rollover or device timezone change occurred since last evaluation.
     * Ensures daily strike warnings and counters reset accurately on a new calendar day.
     */
    suspend fun checkAndHandleDayOrTimezoneChange(
        context: Context,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        val repo = GuardianRepository.getInstance(context)
        val ds = repo.dataStore
        val currentDate = TimeTools.getCurrentDate(nowMs)
        val currentTz = TimeZone.getDefault().id
        val lastDate = ds.getLastActiveDateKey()
        val lastTz = ds.getLastTimezoneId()

        val dayChanged = lastDate.isNotBlank() && lastDate != currentDate
        val tzChanged = lastTz.isNotBlank() && lastTz != currentTz

        if (lastDate != currentDate) {
            ds.setLastActiveDateKey(currentDate)
        }
        if (lastTz != currentTz) {
            ds.setLastTimezoneId(currentTz)
        }

        if (dayChanged) {
            ds.update { prefs ->
                prefs[GuardianKeys.STRIKE_WARN_80_DATE] = ""
                prefs[GuardianKeys.STRIKE_WARN_90_DATE] = ""
                prefs[GuardianKeys.STRIKE_ENFORCED_DATE] = ""
            }
            GuardianAuditLogger.logBlocking(
                context = context,
                domainType = "STRIKE_MODE",
                target = currentDate,
                action = "DAILY_RESET",
                source = "SCREEN_TIME_CALCULATOR",
                details = "prevDate=$lastDate, tzChanged=$tzChanged"
            )
        } else if (tzChanged) {
            GuardianAuditLogger.logBlocking(
                context = context,
                domainType = "STRIKE_MODE",
                target = currentTz,
                action = "TIMEZONE_CHANGED",
                source = "SCREEN_TIME_CALCULATOR",
                details = "prevTz=$lastTz -> $currentTz"
            )
        }
        return dayChanged || tzChanged
    }

    fun getTodayScreenTimeMinutes(
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
        preQueriedTodayUsage: Map<String, UsageStatsHelper.RawAppUsage>? = null
    ): Int {
        val map = preQueriedTodayUsage ?: UsageStatsHelper.queryWindowUsage(context, TimeTools.getStartOfDayMs(nowMs), nowMs)
        val totalMs = map.values.sumOf { it.foregroundMs }
        return (totalMs / 60_000L).toInt().coerceAtLeast(0)
    }

    fun getPackageScreenTimeMinutesToday(
        context: Context,
        packageName: String,
        nowMs: Long = System.currentTimeMillis()
    ): Int = UsageStatsHelper.getAppTotalMinutesToday(context, packageName, nowMs)

    fun getTopAppsToday(
        context: Context,
        limit: Int = 20,
        nowMs: Long = System.currentTimeMillis(),
        preQueriedTodayUsage: Map<String, UsageStatsHelper.RawAppUsage>? = null
    ): List<AppUsageStat> {
        val repo = GuardianRepository.getInstance(context)
        val map = preQueriedTodayUsage ?: UsageStatsHelper.queryWindowUsage(context, TimeTools.getStartOfDayMs(nowMs), nowMs)
        return map.values
            .sortedByDescending { it.foregroundMs }
            .take(limit.coerceIn(1, 100))
            .map { raw ->
                val label = repo.resolveAppLabel(raw.packageName)
                val rule = repo.getCachedAppRule(raw.packageName)
                val category = rule?.let { GuardianAppCategory.fromString(it.category) }
                    ?: AppCategoryClassifier.classify(raw.packageName, label)
                val blocked = rule != null && rule.isBlocked && (rule.blockedUntilMs == 0L || rule.blockedUntilMs > nowMs)
                val launches = maxOf(raw.launchCount, repo.dataStore.getPackageLaunchesToday(raw.packageName, nowMs))
                AppUsageStat(
                    packageName = raw.packageName,
                    appLabel = label,
                    category = category,
                    foregroundMinutes = (raw.foregroundMs / 60_000L).toInt(),
                    launchCount = launches,
                    lastUsedMs = raw.lastUsedMs,
                    isBlockedNow = blocked,
                    dailyQuotaMinutes = rule?.dailyLimitMinutes ?: 0,
                    dailyLaunchLimit = rule?.launchLimitPerDay ?: 0
                )
            }
    }

    fun getScreenTimeHistory(
        context: Context,
        days: Int = 7,
        nowMs: Long = System.currentTimeMillis(),
        preQueriedTodayUsage: Map<String, UsageStatsHelper.RawAppUsage>? = null
    ): List<ScreenTimeDay> {
        val count = days.coerceIn(1, 31)
        val out = ArrayList<ScreenTimeDay>(count)
        for (offset in (count - 1) downTo 0) {
            val start = TimeTools.getStartOfDayMs(nowMs, offsetDaysAgo = offset)
            val usage = if (offset == 0 && preQueriedTodayUsage != null) {
                preQueriedTodayUsage
            } else {
                val end = if (offset == 0) nowMs else TimeTools.getEndOfDayMs(nowMs, offsetDaysAgo = offset)
                UsageStatsHelper.queryWindowUsage(context, start, end)
            }
            val mins = (usage.values.sumOf { it.foregroundMs } / 60_000L).toInt()
            out.add(
                ScreenTimeDay(
                    dateKey = TimeTools.getCurrentDate(start),
                    dayOfWeek = TimeTools.formatDayOfWeek(start),
                    minutes = mins
                )
            )
        }
        return out
    }
}
