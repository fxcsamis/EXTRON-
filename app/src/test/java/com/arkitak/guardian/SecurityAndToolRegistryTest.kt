package com.arkitak.guardian

import android.content.Context
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ApplicationProvider
import com.arkitak.guardian.agent.GuardianToolRegistry
import com.arkitak.guardian.data.GuardianAppCategory
import com.arkitak.guardian.data.GuardianRepository
import com.arkitak.guardian.data.ScheduleRecurrence
import com.arkitak.guardian.data.ScheduleRuleEntity
import com.arkitak.guardian.navigation.GuardianDestination
import com.arkitak.guardian.security.AntiUninstallDetector
import com.arkitak.guardian.security.PasswordHasher
import com.arkitak.guardian.security.StrictModeController
import com.arkitak.guardian.ui.GuardianActivity
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SecurityAndToolRegistryTest {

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
    fun passwordHasherStrictModePinAndTimedUnlockGateWork() = runBlocking {
        val hash = PasswordHasher.hash("9876")
        assertTrue(hash.startsWith("v3$"))
        assertTrue(PasswordHasher.verify("9876", hash))
        assertFalse(PasswordHasher.verify("1234", hash))
        assertFalse(PasswordHasher.verify("9876", "corrupt"))

        assertFalse(StrictModeController.setPin(context, "12")) // <4 chars rejected
        assertTrue(StrictModeController.setPin(context, "9876"))

        val repo = GuardianRepository.getInstance(context)
        StrictModeController.setStrictMode(context, enabled = true, antiUninstall = true, unlockDelaySeconds = 10)
        // Force session PIN expired so gate tests full PIN + delay
        repo.dataStore.markPinVerifiedForSession(durationMs = -1_000L, nowMs = 1_000L)

        val now = 2_000_000L
        val missingPin = StrictModeController.checkMutationAllowed(context, isStrictRule = true, pin = null, nowMs = now)
        assertFalse(missingPin.allowed)
        assertTrue(missingPin.requiresPin)

        // Correct PIN starts unlock delay countdown
        val delayStarted = StrictModeController.checkMutationAllowed(context, isStrictRule = true, pin = "9876", nowMs = now)
        assertFalse(delayStarted.allowed)
        assertEquals(10, delayStarted.remainingDelaySeconds)

        // 4s later still waiting
        val stillWaiting = StrictModeController.checkMutationAllowed(context, isStrictRule = true, pin = "9876", nowMs = now + 4_000L)
        assertFalse(stillWaiting.allowed)
        assertEquals(6, stillWaiting.remainingDelaySeconds)

        // 11s later delay passes
        val passed = StrictModeController.checkMutationAllowed(context, isStrictRule = true, pin = "9876", nowMs = now + 11_000L)
        assertTrue(passed.allowed)
    }

    @Test
    fun antiUninstallDetectorFlagsSettingsTamperUnlessPinVerifiedInSession() = runBlocking {
        StrictModeController.setPin(context, "4321")
        StrictModeController.setStrictMode(context, enabled = true, antiUninstall = true)
        GuardianRepository.getInstance(context).dataStore.markPinVerifiedForSession(durationMs = -5_000L, nowMs = 1_000L)

        val settingsRoot = AccessibilityNodeInfo.obtain().apply {
            packageName = "com.android.settings"
            text = "App info ARKITAK Force stop Uninstall"
        }
        val detected = AntiUninstallDetector.inspectForTamperAttempt(
            context,
            "com.android.settings",
            "com.android.settings.applications.InstalledAppDetailsTop",
            settingsRoot,
            nowMs = 50_000L
        )
        assertTrue(detected.detected)

        // Verified PIN in session grants temporary grace to adjust settings legitimately
        GuardianRepository.getInstance(context).dataStore.markPinVerifiedForSession(durationMs = 60_000L, nowMs = 50_000L)
        val suppressed = AntiUninstallDetector.inspectForTamperAttempt(
            context,
            "com.android.settings",
            "com.android.settings.applications.InstalledAppDetailsTop",
            settingsRoot,
            nowMs = 60_000L
        )
        assertFalse(suppressed.detected)
    }

    @Test
    fun guardianDatabaseAndDestinationRoutingRoundTrip() = runBlocking {
        val repo = GuardianRepository.getInstance(context)
        repo.blockApp("com.instagram.android", "Instagram")
        repo.addWebsiteRule("example.com")
        repo.addKeyword("spoiler")
        repo.upsertScheduleRule(
            ScheduleRuleEntity(
                id = "work_sched",
                title = "Work Focus",
                domainType = "FOCUS_MODE",
                recurrence = ScheduleRecurrence.DAILY.name
            )
        )
        assertEquals(1, repo.db.appRuleDao().getAll().size)
        assertEquals(1, repo.db.websiteRuleDao().getAll().size)
        assertEquals(1, repo.db.keywordRuleDao().getAll().size)
        assertEquals(1, repo.db.scheduleDao().getAll().size)

        val keys = listOf(
            "guardian_home", "screen_time_dashboard", "app_blocker", "reels_blocker",
            "website_protection", "keyword_filter", "focus_mode", "strike_mode",
            "schedule_manager", "usage_analytics", "guardian_security", "guardian_settings"
        )
        keys.forEach { k ->
            val dest = GuardianDestination.fromKey(k)
            assertEquals(k, GuardianDestination.keyOf(dest))
            assertTrue(GuardianDestination.titleOf(dest).isNotBlank())
        }
    }

    @Test
    fun allTwentyOneGuardianAgentToolsValidateExecuteAndAuditProperly() = runBlocking {
        assertEquals(21, GuardianToolRegistry.TOOL_NAMES.size)
        assertEquals(21, GuardianToolRegistry.declarations().size)

        // 1. guardian_get_dashboard
        val dash = GuardianToolRegistry.handle(GuardianToolRegistry.TOOL_GET_DASHBOARD, context)
        assertTrue(dash.optBoolean("success"))

        // 2. guardian_get_daily_screen_time
        val screenTime = GuardianToolRegistry.handle(
            GuardianToolRegistry.TOOL_GET_DAILY_SCREEN_TIME,
            context,
            JSONObject().put("days", 3)
        )
        assertTrue(screenTime.optBoolean("success"))
        assertEquals(3, screenTime.getJSONArray("history").length())

        // 3. guardian_get_app_usage
        val appUsage = GuardianToolRegistry.handle(GuardianToolRegistry.TOOL_GET_APP_USAGE, context)
        assertTrue(appUsage.optBoolean("success"))

        // 4 & 5. guardian_block_app & guardian_get_blocked_apps
        val badBlock = GuardianToolRegistry.handle(GuardianToolRegistry.TOOL_BLOCK_APP, context, JSONObject())
        assertFalse(badBlock.optBoolean("success"))

        val blockYt = GuardianToolRegistry.handle(
            GuardianToolRegistry.TOOL_BLOCK_APP,
            context,
            JSONObject().put("app_name", "YouTube").put("duration_minutes", 30)
        )
        assertTrue(blockYt.optBoolean("success"))

        val listBlocked = GuardianToolRegistry.handle(GuardianToolRegistry.TOOL_GET_BLOCKED_APPS, context)
        assertTrue(listBlocked.optBoolean("success"))
        assertTrue(listBlocked.getInt("blockedCount") >= 1)
        assertTrue(listBlocked.optBoolean("appBlockDirectBack", false))

        // 5b. guardian_configure_app_blocker (toggle direct_back_mode, quotas & require confirmation for disable/allowlist)
        val unconfirmedDisableAppBlocker = GuardianToolRegistry.handle(
            GuardianToolRegistry.TOOL_CONFIGURE_APP_BLOCKER,
            context,
            JSONObject().put("enabled", false)
        )
        assertFalse(unconfirmedDisableAppBlocker.optBoolean("success"))
        assertTrue(unconfirmedDisableAppBlocker.optBoolean("requires_confirmation"))

        val pauseOverlayMode = GuardianToolRegistry.handle(
            GuardianToolRegistry.TOOL_CONFIGURE_APP_BLOCKER,
            context,
            JSONObject()
                .put("direct_back_mode", false)
                .put("app_name", "YouTube")
                .put("daily_limit_minutes", 45)
        )
        assertTrue(pauseOverlayMode.optBoolean("success"))
        assertFalse(pauseOverlayMode.getBoolean("appBlockDirectBack"))

        val restoreDirectBack = GuardianToolRegistry.handle(
            GuardianToolRegistry.TOOL_CONFIGURE_APP_BLOCKER,
            context,
            JSONObject().put("direct_back_mode", true)
        )
        assertTrue(restoreDirectBack.optBoolean("success"))
        assertTrue(restoreDirectBack.getBoolean("appBlockDirectBack"))

        // 5c. guardian_configure_protection (keyword + safesearch + unconfirmed disable guard)
        val addKwRes = GuardianToolRegistry.handle(
            GuardianToolRegistry.TOOL_CONFIGURE_PROTECTION,
            context,
            JSONObject().put("add_keyword", "betting_test").put("safe_search_enforced", true)
        )
        assertTrue(addKwRes.optBoolean("success"))
        assertEquals("betting_test", addKwRes.getString("addedKeyword"))

        val removeKwUnconfirmed = GuardianToolRegistry.handle(
            GuardianToolRegistry.TOOL_CONFIGURE_PROTECTION,
            context,
            JSONObject().put("remove_keyword", "betting_test")
        )
        assertFalse(removeKwUnconfirmed.optBoolean("success"))
        assertTrue(removeKwUnconfirmed.optBoolean("requires_confirmation"))

        val removeKwConfirmed = GuardianToolRegistry.handle(
            GuardianToolRegistry.TOOL_CONFIGURE_PROTECTION,
            context,
            JSONObject().put("remove_keyword", "betting_test").put("confirmed", true)
        )
        assertTrue(removeKwConfirmed.optBoolean("success"))

        // 6. guardian_unblock_app (requires confirmed=true)
        val unconfirmedUnblock = GuardianToolRegistry.handle(
            GuardianToolRegistry.TOOL_UNBLOCK_APP,
            context,
            JSONObject().put("app_name", "YouTube").put("confirmed", false)
        )
        assertFalse(unconfirmedUnblock.optBoolean("success"))
        assertTrue(unconfirmedUnblock.optBoolean("requires_confirmation"))

        val confirmedUnblock = GuardianToolRegistry.handle(
            GuardianToolRegistry.TOOL_UNBLOCK_APP,
            context,
            JSONObject().put("app_name", "YouTube").put("confirmed", true)
        )
        assertTrue(confirmedUnblock.optBoolean("success"))

        // 7, 8, 9. focus_status, start_focus, end_focus
        val startFocus = GuardianToolRegistry.handle(
            GuardianToolRegistry.TOOL_START_FOCUS,
            context,
            JSONObject().put("profile", "POMODORO_25").put("duration_minutes", 25)
        )
        assertTrue(startFocus.optBoolean("success"))
        val focusStatus = GuardianToolRegistry.handle(GuardianToolRegistry.TOOL_GET_FOCUS_STATUS, context)
        assertTrue(focusStatus.optBoolean("isActive"))
        val endFocus = GuardianToolRegistry.handle(
            GuardianToolRegistry.TOOL_END_FOCUS,
            context,
            JSONObject().put("confirmed", true)
        )
        assertTrue(endFocus.optBoolean("success"))
        assertFalse(endFocus.optBoolean("isActive"))

        // 10 & 11. activate_strike_mode & get_strike_mode_status
        val actStrike = GuardianToolRegistry.handle(
            GuardianToolRegistry.TOOL_ACTIVATE_STRIKE_MODE,
            context,
            JSONObject()
                .put("daily_limit_minutes", 240)
                .put("restricted_categories", GuardianAppCategory.SOCIAL_MEDIA.name)
                .put("direct_back_mode", true)
        )
        assertTrue(actStrike.optBoolean("success"))
        assertTrue(actStrike.getBoolean("appBlockDirectBack"))
        val strikeStatus = GuardianToolRegistry.handle(GuardianToolRegistry.TOOL_GET_STRIKE_MODE_STATUS, context)
        assertEquals(240, strikeStatus.getInt("dailyLimitMinutes"))
        assertTrue(strikeStatus.getBoolean("appBlockDirectBack"))

        // 12, 13, 14. website rules: get, add (valid + invalid), remove (requires confirmed=true)
        val invalidSite = GuardianToolRegistry.handle(
            GuardianToolRegistry.TOOL_ADD_WEBSITE_RULE,
            context,
            JSONObject().put("domain", "notadomain")
        )
        assertFalse(invalidSite.optBoolean("success"))

        val addSite = GuardianToolRegistry.handle(
            GuardianToolRegistry.TOOL_ADD_WEBSITE_RULE,
            context,
            JSONObject().put("domain", "distract.example.org")
        )
        assertTrue(addSite.optBoolean("success"))

        val webRules = GuardianToolRegistry.handle(GuardianToolRegistry.TOOL_GET_WEBSITE_RULES, context)
        assertTrue(webRules.getJSONArray("customBlockedDomains").toString().contains("distract.example.org"))

        val removeSite = GuardianToolRegistry.handle(
            GuardianToolRegistry.TOOL_REMOVE_WEBSITE_RULE,
            context,
            JSONObject().put("domain", "distract.example.org").put("confirmed", true)
        )
        assertTrue(removeSite.optBoolean("success"))

        // 15 & 16. guardian_get_reels_blocker_status & guardian_configure_reels_blocker
        val reels = GuardianToolRegistry.handle(GuardianToolRegistry.TOOL_GET_REELS_BLOCKER_STATUS, context)
        assertTrue(reels.optBoolean("success"))
        assertTrue(reels.has("allowInstagramInbox"))
        assertTrue(reels.has("accessibilityEnabled"))
        assertTrue(reels.has("overlayGranted"))
        assertTrue(reels.has("readyToEnforce"))
        assertTrue(reels.has("responseModeLabel"))

        val configHard = GuardianToolRegistry.handle(
            GuardianToolRegistry.TOOL_CONFIGURE_REELS_BLOCKER,
            context,
            JSONObject()
                .put("enabled", true)
                .put("response_mode", "hard_block")
                .put("youtube_shorts", true)
                .put("tiktok", true)
        )
        assertTrue(configHard.optBoolean("success"))
        assertEquals(com.arkitak.guardian.core.GuardianConstants.RESPONSE_HARD_BLOCK, configHard.getInt("responseMode"))
        assertEquals("Hard Block", configHard.getString("responseModeLabel"))

        val disableUnconfirmed = GuardianToolRegistry.handle(
            GuardianToolRegistry.TOOL_CONFIGURE_REELS_BLOCKER,
            context,
            JSONObject().put("enabled", false)
        )
        assertFalse(disableUnconfirmed.optBoolean("success"))
        assertTrue(disableUnconfirmed.optBoolean("requires_confirmation"))

        val disableConfirmed = GuardianToolRegistry.handle(
            GuardianToolRegistry.TOOL_CONFIGURE_REELS_BLOCKER,
            context,
            JSONObject().put("enabled", false).put("confirmed", true)
        )
        assertTrue(disableConfirmed.optBoolean("success"))
        assertFalse(disableConfirmed.getBoolean("enabled"))

        val reEnableDirectBack = GuardianToolRegistry.handle(
            GuardianToolRegistry.TOOL_CONFIGURE_REELS_BLOCKER,
            context,
            JSONObject().put("enabled", true).put("response_mode", "direct_back")
        )
        assertTrue(reEnableDirectBack.optBoolean("success"))
        assertEquals(com.arkitak.guardian.core.GuardianConstants.RESPONSE_BACK, reEnableDirectBack.getInt("responseMode"))
        assertEquals("1-Step Back (No Overlay)", reEnableDirectBack.getString("responseModeLabel"))

        // 16. guardian_get_usage_report
        val badReport = GuardianToolRegistry.handle(
            GuardianToolRegistry.TOOL_GET_USAGE_REPORT,
            context,
            JSONObject().put("period", "yearly")
        )
        assertFalse(badReport.optBoolean("success"))
        val goodReport = GuardianToolRegistry.handle(
            GuardianToolRegistry.TOOL_GET_USAGE_REPORT,
            context,
            JSONObject().put("period", "weekly")
        )
        assertTrue(goodReport.optBoolean("success"))

        // 17. guardian_get_security_status
        val sec = GuardianToolRegistry.handle(GuardianToolRegistry.TOOL_GET_SECURITY_STATUS, context)
        assertTrue(sec.optBoolean("success"))

        // 18. guardian_open_screen
        val open = GuardianToolRegistry.handle(
            GuardianToolRegistry.TOOL_OPEN_SCREEN,
            context,
            JSONObject().put("destination", "strike_mode")
        )
        assertTrue(open.optBoolean("success"))
        assertEquals("strike_mode", open.getString("destination"))

        // Verify GuardianActivity builds cleanly via Robolectric with destination extra
        val launchedIntent = shadowOf(context as android.app.Application).nextStartedActivity
        val actController = Robolectric.buildActivity(GuardianActivity::class.java, launchedIntent).setup()
        assertFalse(actController.get().isFinishing)

        // Verify audit logs captured tool invocations
        val logs = GuardianRepository.getInstance(context).db.auditDao().getRecent(50)
        assertTrue(logs.any { it.domainType == "AGENT_TOOL" && it.target == GuardianToolRegistry.TOOL_BLOCK_APP })
    }
}
