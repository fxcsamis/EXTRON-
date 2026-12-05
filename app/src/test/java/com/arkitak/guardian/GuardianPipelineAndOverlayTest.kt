package com.arkitak.guardian

import android.app.Application
import android.content.Context
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ApplicationProvider
import com.arkitak.guardian.blocker.AppBlocker
import com.arkitak.guardian.blocker.GuardianAccessibilityPipeline
import com.arkitak.guardian.blocker.GuardianBlockActivity
import com.arkitak.guardian.blocker.GuardianOverlayManager
import com.arkitak.guardian.data.GuardianRepository
import com.arkitak.guardian.reels.ReelBlocker
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSettings

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GuardianPipelineAndOverlayTest {

    private lateinit var context: Context

    @Before
    fun setUp() = runBlocking {
        context = ApplicationProvider.getApplicationContext()
        ShadowSettings.setCanDrawOverlays(false)
        GuardianOverlayManager.dismiss()
        shadowOf(Looper.getMainLooper()).idle()
        GuardianAccessibilityPipeline.resetForTest()
        ReelBlocker.clearAllCooldowns()
        AppBlocker.clockOverrideMs = null
        AppBlocker.clearAllCooldowns()
        GuardianRepository.resetAllForTest(context)
    }

    @After
    fun tearDown() = runBlocking {
        ShadowSettings.setCanDrawOverlays(false)
        GuardianOverlayManager.dismiss()
        shadowOf(Looper.getMainLooper()).idle()
        GuardianAccessibilityPipeline.resetForTest()
        ReelBlocker.clearAllCooldowns()
        AppBlocker.clockOverrideMs = null
        AppBlocker.clearAllCooldowns()
        GuardianRepository.resetAllForTest(context)
    }

    @Test
    fun launchBlockScreenShowsOverlayWhenOverlayPermissionGrantedAndFallsBackToActivityOtherwise() {
        // Case 1: Overlay permission OFF -> falls back to GuardianBlockActivity
        ShadowSettings.setCanDrawOverlays(false)
        val fallbackLaunched = AppBlocker.launchBlockScreen(
            context = context,
            targetName = "TikTok Feed",
            packageName = "com.zhiliaoapp.musically",
            source = "REELS_MINDFUL_PAUSE",
            reason = "Short video blocked"
        )
        assertTrue(fallbackLaunched)
        assertFalse(GuardianOverlayManager.isShowing())
        val started = shadowOf(context as Application).nextStartedActivity
        assertNotNull(started)
        assertEquals(GuardianBlockActivity::class.java.name, started.component?.className)

        // Case 2: Overlay permission ON -> attaches WindowManager TYPE_APPLICATION_OVERLAY
        ShadowSettings.setCanDrawOverlays(true)
        val overlayLaunched = AppBlocker.launchBlockScreen(
            context = context,
            targetName = "YouTube Shorts",
            packageName = "com.google.android.youtube",
            source = "REELS_MINDFUL_PAUSE",
            reason = "Shorts paused"
        )
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(overlayLaunched)
        assertTrue(GuardianOverlayManager.isShowing())
        assertEquals("YouTube Shorts", GuardianOverlayManager.lastShownTargetName)
        assertEquals("REELS_MINDFUL_PAUSE", GuardianOverlayManager.lastShownSource)

        // Calling dismissIfReturnedHome right away does NOT prematurely tear down visible overlay
        GuardianOverlayManager.dismissIfReturnedHome(minVisibleMs = 60_000L)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(GuardianOverlayManager.isShowing())

        // Explicit dismiss clears overlay
        GuardianOverlayManager.dismiss()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(GuardianOverlayManager.isShowing())
    }

    @Test
    fun accessibilityPipelinePerformsSingleStepBackWithoutOverlayForReelsUnderDefaultMode() = runBlocking {
        val repo = GuardianRepository.getInstance(context)
        repo.warmCaches()
        ShadowSettings.setCanDrawOverlays(true)

        var backCalled = 0
        var homeCalled = 0

        // Simulate user tapping into YouTube Shorts (TYPE_VIEW_CLICKED -> strict 1-step back, ZERO Paused overlay)
        val ytRoot = AccessibilityNodeInfo.obtain().apply { packageName = "com.google.android.youtube" }
        shadowOf(ytRoot).addChild(AccessibilityNodeInfo.obtain().apply {
            packageName = "com.google.android.youtube"
            viewIdResourceName = "com.google.android.youtube:id/reel_recycler"
        })

        GuardianAccessibilityPipeline.onAccessibilityEvent(
            context = context,
            packageName = "com.google.android.youtube",
            className = "com.google.android.youtube.HomeActivity",
            eventType = AccessibilityEvent.TYPE_VIEW_CLICKED,
            rootNode = ytRoot,
            isHomeOrSystemCover = false,
            performBack = { backCalled++ },
            performHome = { homeCalled++ }
        )
        shadowOf(Looper.getMainLooper()).idle()

        assertFalse("Reels Blocker must NEVER show Paused overlay", GuardianOverlayManager.isShowing())
        assertEquals("Expected strictly 1 performBack call for YouTube Shorts", 1, backCalled)
        assertEquals("Expected zero performHome calls so main app stays open", 0, homeCalled)

        // Rapid follow-up window change in YouTube Shorts within cooldown must NOT fire repeated back gestures
        GuardianAccessibilityPipeline.onAccessibilityEvent(
            context = context,
            packageName = "com.google.android.youtube",
            className = "com.google.android.youtube.HomeActivity",
            eventType = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            rootNode = ytRoot,
            isHomeOrSystemCover = false,
            performBack = { backCalled++ },
            performHome = { homeCalled++ }
        )
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("Cooldown must prevent repeated back gestures", 1, backCalled)

        // Reset cooldown & verify TikTok also gets clean 1-step back with zero overlay
        ReelBlocker.clearAllCooldowns()
        GuardianAccessibilityPipeline.resetForTest()

        GuardianAccessibilityPipeline.onAccessibilityEvent(
            context = context,
            packageName = "com.zhiliaoapp.musically",
            className = "com.ss.android.ugc.aweme.main.MainActivity",
            eventType = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            rootNode = null,
            isHomeOrSystemCover = false,
            performBack = { backCalled++ },
            performHome = { homeCalled++ }
        )
        shadowOf(Looper.getMainLooper()).idle()

        assertFalse("TikTok Reels Blocker must NEVER show Paused overlay", GuardianOverlayManager.isShowing())
        assertEquals(2, backCalled)
        assertEquals(0, homeCalled)
    }

    @Test
    fun youtubeHomePivotButtonDoesNotFalseTriggerReelsLoop() = runBlocking {
        val repo = GuardianRepository.getInstance(context)
        repo.warmCaches()
        ShadowSettings.setCanDrawOverlays(true)

        var backCalled = 0
        var homeCalled = 0

        val homeRoot = AccessibilityNodeInfo.obtain().apply { packageName = "com.google.android.youtube" }
        shadowOf(homeRoot).addChild(AccessibilityNodeInfo.obtain().apply {
            packageName = "com.google.android.youtube"
            viewIdResourceName = "com.google.android.youtube:id/shorts_pivot_button"
        })

        GuardianAccessibilityPipeline.onAccessibilityEvent(
            context = context,
            packageName = "com.google.android.youtube",
            className = "com.google.android.youtube.HomeActivity",
            eventType = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            rootNode = homeRoot,
            isHomeOrSystemCover = false,
            performBack = { backCalled++ },
            performHome = { homeCalled++ }
        )
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(0, backCalled)
        assertEquals(0, homeCalled)
        assertFalse(GuardianOverlayManager.isShowing())
    }

    @Test
    fun appBlockerUsesDirectAutoBackByDefaultAndRestoresOverlayOnlyWhenDisabled() = runBlocking {
        val repo = GuardianRepository.getInstance(context)
        repo.warmCaches()
        repo.blockApp("com.google.android.youtube", "YouTube")
        ShadowSettings.setCanDrawOverlays(true)

        var fakeClockMs = 10_000L
        AppBlocker.clockOverrideMs = { fakeClockMs }

        var backCalled = 0
        var homeCalled = 0

        val blocked = AppBlocker.interceptIfBlocked(
            context = context,
            packageName = "com.google.android.youtube",
            performHome = { homeCalled++ },
            performBack = { backCalled++ },
            nowMs = fakeClockMs
        )
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(blocked)
        assertFalse("Direct Auto-Back default must NOT show Paused overlay", GuardianOverlayManager.isShowing())
        assertEquals(1, backCalled)
        assertEquals(0, homeCalled)

        // If blocked app remains foregrounded past 1s cooldown (< 2.4s), escalates safely to Home
        fakeClockMs = 11_300L
        val escalated = AppBlocker.interceptIfBlocked(
            context = context,
            packageName = "com.google.android.youtube",
            performHome = { homeCalled++ },
            performBack = { backCalled++ },
            nowMs = fakeClockMs
        )
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(escalated)
        assertEquals(1, homeCalled)
        assertFalse(GuardianOverlayManager.isShowing())

        // Toggling direct_back off restores optional Paused overlay
        fakeClockMs = 20_000L
        repo.dataStore.update { it[com.arkitak.guardian.data.GuardianKeys.APP_BLOCK_DIRECT_BACK] = false }
        AppBlocker.clearAllCooldowns()
        val withOverlay = AppBlocker.interceptIfBlocked(
            context = context,
            packageName = "com.google.android.youtube",
            performHome = { homeCalled++ },
            performBack = { backCalled++ },
            nowMs = fakeClockMs
        )
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(withOverlay)
        assertTrue(GuardianOverlayManager.isShowing())
    }
}
