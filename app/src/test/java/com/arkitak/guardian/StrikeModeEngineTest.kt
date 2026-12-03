package com.arkitak.guardian

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.arkitak.guardian.analytics.GuardianStatsEngine
import com.arkitak.guardian.core.GuardianConstants
import com.arkitak.guardian.data.GuardianAppCategory
import com.arkitak.guardian.data.GuardianRepository
import com.arkitak.guardian.data.StrikeStage
import com.arkitak.guardian.strike.StrikeModeEngine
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StrikeModeEngineTest {

    private lateinit var context: Context

    @Before
    fun setUp() = runBlocking {
        context = ApplicationProvider.getApplicationContext()
        StrikeModeEngine.todayMinutesOverrideForTest = null
        StrikeModeEngine.setTodayMinutesCache(0)
        GuardianRepository.resetAllForTest(context)
    }

    @After
    fun tearDown() = runBlocking {
        StrikeModeEngine.todayMinutesOverrideForTest = null
        StrikeModeEngine.setTodayMinutesCache(0)
        GuardianRepository.resetAllForTest(context)
    }

    @Test
    fun strikeProgressionTriggers80Warning90Alert100EnforcementAndPreservesEssentials() = runBlocking {
        val now = 1_760_000_000_000L
        val repo = GuardianRepository.getInstance(context)

        // Default limit is 5 hours (300 minutes)
        assertEquals(GuardianConstants.DEFAULT_STRIKE_LIMIT_MINUTES, repo.dataStore.getSnapshot().strikeDailyLimitMinutes)

        // < 80% (180m = 60%) -> NORMAL
        StrikeModeEngine.todayMinutesOverrideForTest = 180
        val normal = StrikeModeEngine.evaluateStrike(context, now)
        assertEquals(StrikeStage.NORMAL, normal.stage)
        assertFalse(normal.enforcedNow)
        assertFalse(StrikeModeEngine.isPackageBlockedByStrikeHot(context, "com.instagram.android", now))

        // 80% (240m) -> WARNING_80 (logged once per day)
        StrikeModeEngine.todayMinutesOverrideForTest = 240
        val warn80 = StrikeModeEngine.evaluateStrike(context, now)
        assertEquals(StrikeStage.WARNING_80, warn80.stage)
        assertFalse(warn80.enforcedNow)
        assertEquals(1, repo.db.strikeEventDao().getRecent(10).count { it.actionTaken == "WARNING_80" })

        // Re-evaluating at 82% does not duplicate WARNING_80 event
        StrikeModeEngine.todayMinutesOverrideForTest = 246
        StrikeModeEngine.evaluateStrike(context, now + 60_000L)
        assertEquals(1, repo.db.strikeEventDao().getRecent(10).count { it.actionTaken == "WARNING_80" })

        // 90% (270m) -> WARNING_90
        StrikeModeEngine.todayMinutesOverrideForTest = 270
        val warn90 = StrikeModeEngine.evaluateStrike(context, now + 120_000L)
        assertEquals(StrikeStage.WARNING_90, warn90.stage)
        assertFalse(warn90.enforcedNow)
        assertEquals(1, repo.db.strikeEventDao().getRecent(10).count { it.actionTaken == "WARNING_90" })

        // 100% (305m) -> STRIKE_ENFORCED_100
        StrikeModeEngine.todayMinutesOverrideForTest = 305
        val enforced = StrikeModeEngine.evaluateStrike(context, now + 180_000L)
        assertEquals(StrikeStage.STRIKE_ENFORCED_100, enforced.stage)
        assertTrue(enforced.enforcedNow)

        assertTrue(StrikeModeEngine.isPackageBlockedByStrikeHot(context, "com.instagram.android", now + 180_000L))
        assertTrue(StrikeModeEngine.isPackageBlockedByStrikeHot(context, "com.google.android.youtube", now + 180_000L))
        assertFalse(StrikeModeEngine.isPackageBlockedByStrikeHot(context, "com.google.android.dialer", now + 180_000L))
        assertFalse(StrikeModeEngine.isPackageBlockedByStrikeHot(context, "com.android.settings", now + 180_000L))

        // Grant emergency exception lifts block immediately, clearing restores enforcement
        val exempted = StrikeModeEngine.grantEmergencyException(context, 45, "Medical emergency", now + 200_000L)
        assertTrue(exempted.emergencyExceptionActive)
        assertFalse(exempted.enforcedNow)
        assertFalse(StrikeModeEngine.isPackageBlockedByStrikeHot(context, "com.instagram.android", now + 200_000L))

        val cleared = StrikeModeEngine.clearEmergencyException(context, now + 220_000L)
        assertFalse(cleared.emergencyExceptionActive)
        assertTrue(cleared.enforcedNow)
        assertTrue(StrikeModeEngine.isPackageBlockedByStrikeHot(context, "com.instagram.android", now + 220_000L))
    }

    @Test
    fun customDailyLimitAndCategoriesClampSafely() = runBlocking {
        val status = StrikeModeEngine.activateStrikeMode(
            context = context,
            enabled = true,
            dailyLimitMinutes = 10, // should clamp up to 30
            restrictedCategories = setOf(GuardianAppCategory.ESSENTIAL, GuardianAppCategory.GAMING),
            forceImmediateStrike = true,
            reason = "Gaming lockdown"
        )
        assertEquals(30, status.dailyLimitMinutes)
        assertFalse(GuardianAppCategory.ESSENTIAL in status.restrictedCategories)
        assertTrue(GuardianAppCategory.GAMING in status.restrictedCategories)
        assertTrue(status.enforcedNow)
    }

    @Test
    fun dashboardSummarySyncsForcedStrikeAndAllowsClearingCategories() = runBlocking {
        val now = 1_760_000_000_000L
        val status = StrikeModeEngine.activateStrikeMode(
            context = context,
            enabled = true,
            restrictedCategories = emptySet(),
            forceImmediateStrike = true,
            reason = "Manual strike sync check",
            nowMs = now
        )
        assertTrue(status.restrictedCategories.isEmpty())
        assertEquals(StrikeStage.STRIKE_ENFORCED_100, status.stage)
        assertTrue(status.enforcedNow)

        val summary = GuardianStatsEngine.buildDashboardSummary(context, now)
        assertEquals(StrikeStage.STRIKE_ENFORCED_100, summary.strikeStatus.stage)
        assertTrue(summary.strikeStatus.enforcedNow)
        assertTrue(summary.strikeStatus.restrictedCategories.isEmpty())
    }
}
