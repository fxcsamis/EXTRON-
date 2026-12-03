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
    fun accessibilityPipelineInterceptsYouTubeShortsClickAndTikTokLaunchWithOverlayUnderDefaultMode() = runBlocking {
        val repo = GuardianRepository.getInstance(context)
        repo.warmCaches()
        ShadowSettings.setCanDrawOverlays(true)

        var backCalled = 0
        var homeCalled = 0

        // Simulate user tapping the Shorts tab in YouTube (TYPE_VIEW_CLICKED -> immediate trigger)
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

        assertTrue("Expected YouTube Shorts interception overlay", GuardianOverlayManager.isShowing())
        assertEquals("REELS_MINDFUL_PAUSE", GuardianOverlayManager.lastShownSource)
        assertTrue("Expected performBack on Mindful Pause", backCalled >= 1)

        // Reset cooldown & overlay, then verify TikTok window launch triggers immediately too
        GuardianOverlayManager.dismiss()
        shadowOf(Looper.getMainLooper()).idle()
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

        assertTrue("Expected TikTok interception overlay", GuardianOverlayManager.isShowing())
        assertEquals("YouTube" == GuardianOverlayManager.lastShownTargetName, false)
        assertEquals("TikTok Reels/Shorts", GuardianOverlayManager.lastShownTargetName)
    }
}
