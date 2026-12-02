package com.arkotak.guardian

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.arkotak.guardian.blocker.AppBlocker
import com.arkotak.guardian.data.GuardianRepository
import com.arkotak.guardian.data.ScheduleRecurrence
import com.arkotak.guardian.data.ScheduleRuleEntity
import com.arkotak.guardian.data.ScheduleRuleType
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
class AppBlockerAndQuotaTest {

    private lateinit var context: Context

    @Before
    fun setUp() = runBlocking {
        context = ApplicationProvider.getApplicationContext()
        AppBlocker.packageMinutesOverrideForTest = null
        AppBlocker.clearAllCooldowns()
        GuardianRepository.resetAllForTest(context)
    }

    @After
    fun tearDown() = runBlocking {
        AppBlocker.packageMinutesOverrideForTest = null
        AppBlocker.clearAllCooldowns()
        GuardianRepository.resetAllForTest(context)
    }

    @Test
    fun permanentAndTimedBlocksRespectExpirationAndAllowlist() = runBlocking {
        val repo = GuardianRepository.getInstance(context)
        val now = 1_760_000_000_000L

        repo.blockApp("com.zhiliaoapp.musically", "TikTok", durationMinutes = 0)
        assertTrue(AppBlocker.evaluateApp(context, "com.zhiliaoapp.musically", now).blocked)

        // Allowlist bypasses block
        repo.setAllowlisted("com.zhiliaoapp.musically", true, "Temporary whitelist")
        assertFalse(AppBlocker.evaluateApp(context, "com.zhiliaoapp.musically", now).blocked)
        repo.setAllowlisted("com.zhiliaoapp.musically", false)
        assertTrue(AppBlocker.evaluateApp(context, "com.zhiliaoapp.musically", now).blocked)

        // Timed block expires after duration
        repo.blockApp("com.instagram.android", "Instagram", durationMinutes = 10)
        val futureAfterExpiry = System.currentTimeMillis() + 15 * 60_000L
        assertFalse(AppBlocker.evaluateApp(context, "com.instagram.android", futureAfterExpiry).blocked)
    }

    @Test
    fun dailyQuotaAndLaunchLimitEnforceAccurately() = runBlocking {
        val repo = GuardianRepository.getInstance(context)
        val now = 1_760_000_000_000L

        repo.setAppQuotaAndLaunchLimit(
            packageName = "com.google.android.youtube",
            dailyQuotaMinutes = 30,
            launchLimitPerDay = 2
        )

        var usedMinutes = 15
        AppBlocker.packageMinutesOverrideForTest = { pkg -> if (pkg == "com.google.android.youtube") usedMinutes else 0 }

        assertFalse(AppBlocker.evaluateApp(context, "com.google.android.youtube", now).blocked)

        usedMinutes = 30
        val quotaDecision = AppBlocker.evaluateApp(context, "com.google.android.youtube", now)
        assertTrue(quotaDecision.blocked)
        assertEquals("DAILY_QUOTA", quotaDecision.source)

        // Lower minutes back below quota and test launch limit > 2
        usedMinutes = 5
        repo.dataStore.incrementPackageLaunchToday("com.google.android.youtube", now)
        repo.dataStore.incrementPackageLaunchToday("com.google.android.youtube", now)
        assertFalse(AppBlocker.evaluateApp(context, "com.google.android.youtube", now).blocked)

        repo.dataStore.incrementPackageLaunchToday("com.google.android.youtube", now)
        val launchDecision = AppBlocker.evaluateApp(context, "com.google.android.youtube", now)
        assertTrue(launchDecision.blocked)
        assertEquals("LAUNCH_LIMIT", launchDecision.source)
    }

    @Test
    fun essentialSafetyAppsAndCheatWindowAreRespected() = runBlocking {
        val repo = GuardianRepository.getInstance(context)
        val now = 1_760_000_000_000L

        // Even if someone attempted to add a rule for dialer or self, SystemExclusionManager protects them
        repo.blockApp("com.google.android.dialer", "Phone")
        assertFalse(AppBlocker.evaluateApp(context, "com.google.android.dialer", now).blocked)
        assertFalse(AppBlocker.evaluateApp(context, context.packageName, now).blocked)

        // Cheat schedule window temporarily overrides an explicit app block
        repo.blockApp("com.reddit.frontpage", "Reddit")
        assertTrue(AppBlocker.evaluateApp(context, "com.reddit.frontpage", now).blocked)

        repo.upsertScheduleRule(
            ScheduleRuleEntity(
                id = "cheat_reddit",
                title = "Break Window",
                domainType = "APP",
                targetsCsv = "com.reddit.frontpage",
                ruleType = ScheduleRuleType.CHEAT.name,
                recurrence = ScheduleRecurrence.ALWAYS.name,
                isEnabled = true
            )
        )
        assertFalse(AppBlocker.evaluateApp(context, "com.reddit.frontpage", now).blocked)
    }
}
