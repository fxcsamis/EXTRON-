package com.arkitak.guardian

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.arkitak.guardian.agent.GuardianToolRegistry
import com.arkitak.guardian.analytics.GuardianStatsEngine
import com.arkitak.guardian.blocker.AppBlocker
import com.arkitak.guardian.core.GuardianConstants
import com.arkitak.guardian.data.GuardianAppCategory
import com.arkitak.guardian.data.GuardianRepository
import com.arkitak.guardian.data.ScheduleRecurrence
import com.arkitak.guardian.data.ScheduleRuleEntity
import com.arkitak.guardian.data.StrikeStage
import com.arkitak.guardian.security.StrictModeController
import com.arkitak.guardian.strike.StrikeModeEngine
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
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
        AppBlocker.packageMinutesOverrideForTest = null
        StrikeModeEngine.setTodayMinutesCache(0)
        StrictModeController.clearUnlockRequest(context)
        GuardianRepository.resetAllForTest(context)
    }

    @After
    fun tearDown() = runBlocking {
        StrikeModeEngine.todayMinutesOverrideForTest = null
        AppBlocker.packageMinutesOverrideForTest = null
        StrikeModeEngine.setTodayMinutesCache(0)
        StrictModeController.clearUnlockRequest(context)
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

    @Test
    fun dailyPerAppAddictionTriggersUnbypassableHealthLockUntilExpiry() = runBlocking {
        val now = System.currentTimeMillis()
        val repo = GuardianRepository.getInstance(context)
        StrictModeController.setPin(context, "9876")
        repo.dataStore.markPinVerifiedForSession(durationMs = 60_000L, nowMs = now)

        StrikeModeEngine.todayMinutesOverrideForTest = 120
        AppBlocker.packageMinutesOverrideForTest = { pkg ->
            if (pkg == "com.instagram.android") 95 else 10
        }

        val status = StrikeModeEngine.activateStrikeMode(
            context = context,
            enabled = true,
            dailyLimitMinutes = 300,
            addictionMonitoringEnabled = true,
            perAppAddictionMinutes = 90,
            perAppLockHours = 6,
            reason = "Enable health addiction protection",
            nowMs = now
        )
        assertEquals(1, status.activeAddictionLocksCount)
        assertTrue(status.addictedAppsDetected.any { it.contains("com.instagram.android") })

        val decision = AppBlocker.evaluateApp(context, "com.instagram.android", nowMs = now + 1_000L)
        assertTrue(decision.blocked)
        assertTrue(decision.unbypassable)
        assertEquals("STRIKE_ADDICTION_LOCK", decision.source)
        assertTrue(decision.unbypassableUntilMs > now)

        // Cannot bypass via allowlist
        assertFalse(repo.setAllowlisted("com.instagram.android", allow = true, reason = "Try allowlist", nowMs = now + 2_000L))
        assertTrue(AppBlocker.evaluateApp(context, "com.instagram.android", nowMs = now + 2_000L).blocked)

        // Cannot bypass via CHEAT schedule
        repo.upsertScheduleRule(
            ScheduleRuleEntity(
                id = "cheat_ig_test",
                title = "Cheat Window",
                domainType = "APP",
                targetsCsv = "com.instagram.android",
                ruleType = "CHEAT",
                recurrence = ScheduleRecurrence.DAILY.name,
                startMinute = 0,
                endMinute = 1439,
                selectedDaysCsv = "1,2,3,4,5,6,7",
                isEnabled = true
            )
        )
        assertTrue(AppBlocker.evaluateApp(context, "com.instagram.android", nowMs = now + 3_000L).blocked)

        // Cannot bypass via Emergency Exception
        StrikeModeEngine.grantEmergencyException(context, durationMinutes = 30, reason = "Try bypass", nowMs = now + 4_000L)
        assertTrue(AppBlocker.evaluateApp(context, "com.instagram.android", nowMs = now + 4_500L).blocked)

        // Cannot bypass via Repository.unblockApp
        assertFalse(repo.unblockApp("com.instagram.android", reason = "User wants unlock", nowMs = now + 5_000L))
        assertTrue(AppBlocker.evaluateApp(context, "com.instagram.android", nowMs = now + 5_000L).blocked)

        // Cannot bypass via ARKITAK Guardian AI unblock tool even with confirmed=true and valid PIN
        val toolResult = GuardianToolRegistry.handle(
            GuardianToolRegistry.TOOL_UNBLOCK_APP,
            context,
            JSONObject()
                .put("package_name", "com.instagram.android")
                .put("confirmed", true)
                .put("pin", "9876")
                .put("reason", "Please unlock Instagram")
        )
        assertFalse(toolResult.optBoolean("success", true))
        assertTrue(toolResult.optBoolean("unbypassable_lock", false))
        assertTrue(AppBlocker.evaluateApp(context, "com.instagram.android", nowMs = now + 6_000L).blocked)

        // Once the unbypassable health lock timer expires, blocking clears and unblock succeeds
        val afterExpiry = decision.unbypassableUntilMs + 1_000L
        assertFalse(AppBlocker.evaluateApp(context, "com.instagram.android", nowMs = afterExpiry).blocked)
        assertTrue(repo.unblockApp("com.instagram.android", reason = "Expired health lock cleanup", nowMs = afterExpiry))
    }
}
