package com.arkitak.guardian

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.arkitak.guardian.core.GuardianConstants
import com.arkitak.guardian.core.ScheduleUtils
import com.arkitak.guardian.data.GuardianRepository
import com.arkitak.guardian.data.ScheduleRecurrence
import com.arkitak.guardian.data.ScheduleRuleEntity
import com.arkitak.guardian.focus.FocusEngine
import com.arkitak.guardian.security.StrictModeController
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
class FocusEngineAndScheduleTest {

    private lateinit var context: Context

    @Before
    fun setUp() = runBlocking {
        context = ApplicationProvider.getApplicationContext()
        StrictModeController.clearUnlockRequest(context)
        GuardianRepository.resetAllForTest(context)
    }

    @After
    fun tearDown() = runBlocking {
        StrictModeController.clearUnlockRequest(context)
        GuardianRepository.resetAllForTest(context)
    }

    @Test
    fun focusEngineSupportsPresetsAllowedAppsAndStrictPinLock() = runBlocking {
        val now = 1_760_000_000_000L
        StrictModeController.setPin(context, "2468")
        // Expire session PIN verification so Strict check enforces PIN
        GuardianRepository.getInstance(context).dataStore.markPinVerifiedForSession(durationMs = -10_000L, nowMs = now)
        val res = FocusEngine.startFocus(
            context = context,
            profile = GuardianConstants.FOCUS_PROFILE_DEEP_WORK_50,
            durationMinutes = 50,
            breakMinutes = 10,
            allowedPackages = setOf("com.slack"),
            isStrict = true,
            nowMs = now
        )
        assertTrue(res.success)
        assertTrue(res.state.isActive)
        assertEquals(50, res.state.remainingMinutes(now))

        // Essential Dialer and allowed Slack remain open; Instagram is blocked
        assertFalse(FocusEngine.isPackageBlockedByFocusHot(context, "com.slack", now + 60_000L))
        assertFalse(FocusEngine.isPackageBlockedByFocusHot(context, "com.google.android.dialer", now + 60_000L))
        assertTrue(FocusEngine.isPackageBlockedByFocusHot(context, "com.instagram.android", now + 60_000L))

        // Early end blocked without confirmation, then blocked without PIN, then allowed with PIN
        val noConfirm = FocusEngine.endFocus(context, confirmed = false, nowMs = now + 120_000L)
        assertFalse(noConfirm.success)
        assertTrue(noConfirm.requiresConfirmation)

        val badPin = FocusEngine.endFocus(context, confirmed = true, pin = "0000", nowMs = now + 120_000L)
        assertFalse(badPin.success)
        assertTrue(badPin.requiresPin)

        val okEnd = FocusEngine.endFocus(context, confirmed = true, pin = "2468", nowMs = now + 120_000L)
        assertTrue(okEnd.success)
        assertFalse(okEnd.state.isActive)

        val history = GuardianRepository.getInstance(context).db.focusSessionDao().getRecent(5)
        assertEquals(1, history.size)
        assertEquals(GuardianConstants.FOCUS_PROFILE_DEEP_WORK_50, history[0].profileName)
    }

    @Test
    fun scheduleUtilsHandlesSameDayMidnightCrossingAndWeeklyRecurrences() {
        val tz = TimeZone.getTimeZone("UTC")
        fun utcMs(year: Int, monthZero: Int, day: Int, hour: Int, min: Int): Long =
            Calendar.getInstance(tz).apply {
                set(year, monthZero, day, hour, min, 0)
                set(Calendar.MILLISECOND, 0)
            }.timeInMillis

        // Tuesday Dec 1, 2026 at 14:30 UTC
        val tuesday1430 = utcMs(2026, Calendar.DECEMBER, 1, 14, 30)
        assertTrue(ScheduleUtils.isDailyWindowActive(9 * 60, 17 * 60, tuesday1430, tz))
        assertFalse(ScheduleUtils.isDailyWindowActive(18 * 60, 20 * 60, tuesday1430, tz))

        // Overnight window 22:00 -> 06:00 tested at 23:15 and 02:30
        val night2315 = utcMs(2026, Calendar.DECEMBER, 1, 23, 15)
        val night0230 = utcMs(2026, Calendar.DECEMBER, 2, 2, 30)
        val morning0730 = utcMs(2026, Calendar.DECEMBER, 2, 7, 30)
        assertTrue(ScheduleUtils.isDailyWindowActive(22 * 60, 6 * 60, night2315, tz))
        assertTrue(ScheduleUtils.isDailyWindowActive(22 * 60, 6 * 60, night0230, tz))
        assertFalse(ScheduleUtils.isDailyWindowActive(22 * 60, 6 * 60, morning0730, tz))

        // Weekly overnight: started Tuesday 22:00 -> still active Wednesday 02:30!
        val tuesdayOnly = setOf(Calendar.TUESDAY)
        assertTrue(ScheduleUtils.isWeeklyWindowActive(22 * 60, 6 * 60, tuesdayOnly, night0230, tz))
        assertFalse(ScheduleUtils.isWeeklyWindowActive(22 * 60, 6 * 60, setOf(Calendar.FRIDAY), night0230, tz))

        val rule = ScheduleRuleEntity(
            id = "sch_1",
            title = "Night Focus",
            domainType = "APP",
            recurrence = ScheduleRecurrence.DAILY.name,
            startMinute = 22 * 60,
            endMinute = 6 * 60,
            isEnabled = true
        )
        assertTrue(ScheduleUtils.isRuleActiveNow(rule, night2315, tz))
        assertFalse(ScheduleUtils.isRuleActiveNow(rule.copy(isEnabled = false), night2315, tz))
    }
}
