package com.arkitak.guardian

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.arkitak.guardian.analytics.ScreenTimeCalculator
import com.arkitak.guardian.analytics.UsageStatsHelper
import com.arkitak.guardian.core.TimeTools
import com.arkitak.guardian.data.GuardianKeys
import com.arkitak.guardian.data.GuardianRepository
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Calendar
import java.util.TimeZone

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ScreenTimeCalculatorAndResetTest {

    private lateinit var context: Context
    private var origTz: TimeZone? = null

    @Before
    fun setUp() = runBlocking {
        context = ApplicationProvider.getApplicationContext()
        origTz = TimeZone.getDefault()
        UsageStatsHelper.syntheticEventsOverride = null
        GuardianRepository.resetAllForTest(context)
    }

    @After
    fun tearDown() = runBlocking {
        UsageStatsHelper.syntheticEventsOverride = null
        origTz?.let { TimeZone.setDefault(it) }
        GuardianRepository.resetAllForTest(context)
    }

    @Test
    fun syntheticUsageEventsAggregateMinutesLaunchesAndExcludeSelfAndSystem() {
        val base = Calendar.getInstance().apply {
            set(2026, Calendar.DECEMBER, 1, 10, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

        UsageStatsHelper.syntheticEventsOverride = { startMs, endMs ->
            listOf(
                // Instagram: 25 minutes across 2 launches
                UsageStatsHelper.SyntheticUsageEvent("com.instagram.android", 1, base),
                UsageStatsHelper.SyntheticUsageEvent("com.instagram.android", 2, base + 15 * 60_000L),
                UsageStatsHelper.SyntheticUsageEvent("com.instagram.android", 1, base + 20 * 60_000L),
                UsageStatsHelper.SyntheticUsageEvent("com.instagram.android", 2, base + 30 * 60_000L),
                // Self package & android system must be excluded
                UsageStatsHelper.SyntheticUsageEvent(context.packageName, 1, base + 31 * 60_000L),
                UsageStatsHelper.SyntheticUsageEvent(context.packageName, 2, base + 50 * 60_000L),
                UsageStatsHelper.SyntheticUsageEvent("android", 1, base + 51 * 60_000L),
                UsageStatsHelper.SyntheticUsageEvent("android", 2, base + 59 * 60_000L)
            ).filter { it.timestampMs in startMs..endMs }
        }

        val now = base + 60 * 60_000L
        val totalMin = ScreenTimeCalculator.getTodayScreenTimeMinutes(context, now)
        assertEquals(25, totalMin)

        val top = ScreenTimeCalculator.getTopAppsToday(context, limit = 10, nowMs = now)
        assertEquals(1, top.size)
        assertEquals("com.instagram.android", top[0].packageName)
        assertEquals(25, top[0].foregroundMinutes)
        assertEquals(2, top[0].launchCount)

        val history = ScreenTimeCalculator.getScreenTimeHistory(context, days = 7, nowMs = now)
        assertEquals(7, history.size)
        assertEquals(TimeTools.getCurrentDate(now), history.last().dateKey)
        assertEquals(25, history.last().minutes)
    }

    @Test
    fun midnightRolloverAndTimezoneChangeResetDailyStrikeFlagsAndAuditLog() = runBlocking {
        val repo = GuardianRepository.getInstance(context)
        val day1 = Calendar.getInstance().apply {
            set(2026, Calendar.DECEMBER, 1, 23, 50, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val day1Key = TimeTools.getCurrentDate(day1)

        repo.dataStore.update { prefs ->
            prefs[GuardianKeys.STRIKE_WARN_80_DATE] = day1Key
            prefs[GuardianKeys.STRIKE_WARN_90_DATE] = day1Key
            prefs[GuardianKeys.STRIKE_ENFORCED_DATE] = day1Key
        }
        assertFalse(ScreenTimeCalculator.checkAndHandleDayOrTimezoneChange(context, day1))

        // Roll across midnight to Dec 2
        val day2 = day1 + 20 * 60_000L
        assertTrue(ScreenTimeCalculator.checkAndHandleDayOrTimezoneChange(context, day2))
        val afterDay2 = repo.dataStore.getSnapshot()
        assertEquals("", afterDay2.strikeWarn80Date)
        assertEquals("", afterDay2.strikeWarn90Date)
        assertEquals("", afterDay2.strikeEnforcedDate)

        // Timezone shift
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Dhaka"))
        assertTrue(ScreenTimeCalculator.checkAndHandleDayOrTimezoneChange(context, day2 + 60_000L))

        val audits = repo.db.auditDao().getRecent(10)
        assertTrue(audits.any { it.action == "DAILY_RESET" })
        assertTrue(audits.any { it.action == "TIMEZONE_CHANGED" })
    }
}
