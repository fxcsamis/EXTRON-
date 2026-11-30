package com.jarvis.assistant.lifemonitor

import android.app.Activity
import android.content.Intent
import android.os.Looper
import android.provider.Settings
import android.view.MotionEvent
import android.view.View
import android.widget.EditText
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.terminal.GeminiText
import com.jarvis.assistant.ui.processtext.ProcessTextAskActivity
import com.jarvis.assistant.util.PromptGenerator
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSettings
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class InstantBlockerAndProcessTextTest {

    private lateinit var app: JarvisApp

    @Before
    fun setUp() = runBlocking {
        app = ApplicationProvider.getApplicationContext()
        app.ensureInit()
        ProcessTextAskActivity.llmOverrideForTest = null
        InstantBlockShieldOverlay.foregroundSnapshotProvider = null
        InstantBlockShieldOverlay.mediaPauseHookForTest = null
        LifeMonitorPreferences.clearAllPreferences(app)
        LifeMonitorDatabase.wipeAllLocalData(app)
        FocusAndDisciplineController.refreshActiveInterventionsCache(emptyList())
        InstantBlockShieldOverlay.dismiss()
        shadowOf(Looper.getMainLooper()).idle()
        FocusBlockerActivity.finishIfActiveFor()
    }

    @After
    fun tearDown() = runBlocking {
        ProcessTextAskActivity.llmOverrideForTest = null
        InstantBlockShieldOverlay.foregroundSnapshotProvider = null
        InstantBlockShieldOverlay.mediaPauseHookForTest = null
        InstantBlockShieldOverlay.dismiss()
        shadowOf(Looper.getMainLooper()).idle()
        FocusBlockerActivity.finishIfActiveFor()
        LifeMonitorDatabase.wipeAllLocalData(app)
        FocusAndDisciplineController.refreshActiveInterventionsCache(emptyList())
        LifeMonitorPreferences.clearAllPreferences(app)
    }

    @Test
    fun targetedBlockAppOnlyBlocksRequestedAppAndLeavesOtherAppsUnlocked() = runBlocking {
        // Asking to block ONLY YouTube must NOT block TikTok or Instagram!
        val res = LifeMonitorTools.handle(
            "focus_discipline_mode",
            app,
            JSONObject().put("action", "block_app").put("app_name", "YouTube").put("duration_minutes", 30)
        )
        assertTrue(res.optBoolean("success"))

        val ytDecision = FocusAndDisciplineController.evaluateLiveScreen(
            ctx = app,
            pkg = "com.google.android.youtube",
            subActivity = InAppActivityClassifier.SUB_ALL,
            backPerformer = { false }
        )
        val tiktokDecision = FocusAndDisciplineController.evaluateLiveScreen(
            ctx = app,
            pkg = "com.zhiliaoapp.musically",
            subActivity = InAppActivityClassifier.SUB_ALL,
            backPerformer = { false }
        )
        val instaDecision = FocusAndDisciplineController.evaluateLiveScreen(
            ctx = app,
            pkg = "com.instagram.android",
            subActivity = InAppActivityClassifier.SUB_ALL,
            backPerformer = { false }
        )

        assertEquals(FocusAndDisciplineController.LiveScreenDecision.BLOCK_FULL_APP, ytDecision)
        assertEquals(FocusAndDisciplineController.LiveScreenDecision.ALLOW, tiktokDecision)
        assertEquals(FocusAndDisciplineController.LiveScreenDecision.ALLOW, instaDecision)

        // Unblock YouTube restores access immediately
        val unblockRes = LifeMonitorTools.handle(
            "focus_discipline_mode",
            app,
            JSONObject().put("action", "unblock_app").put("app_name", "YouTube")
        )
        assertTrue(unblockRes.optBoolean("success"))
        val ytAfter = FocusAndDisciplineController.evaluateLiveScreen(
            ctx = app,
            pkg = "com.google.android.youtube",
            subActivity = InAppActivityClassifier.SUB_ALL,
            backPerformer = { false }
        )
        assertEquals(FocusAndDisciplineController.LiveScreenDecision.ALLOW, ytAfter)
    }

    @Test
    fun unblockAppAndEndPanicFocusUnlockSpecificallyEvenDuringFocusMode() = runBlocking {
        LifeMonitorTools.handle(
            "focus_discipline_mode",
            app,
            JSONObject().put("action", "start_panic_focus").put("duration_minutes", 45)
        )
        // TikTok is in default distraction set -> blocked under Panic Focus
        assertEquals(
            FocusAndDisciplineController.LiveScreenDecision.BLOCK_FULL_APP,
            FocusAndDisciplineController.evaluateLiveScreen(app, "com.zhiliaoapp.musically", InAppActivityClassifier.SUB_ALL, { false })
        )

        // Exempting TikTok via unblock_app opens TikTok while YouTube remains blocked
        LifeMonitorTools.handle(
            "focus_discipline_mode",
            app,
            JSONObject().put("action", "unblock_app").put("app_name", "TikTok")
        )
        assertEquals(
            FocusAndDisciplineController.LiveScreenDecision.ALLOW,
            FocusAndDisciplineController.evaluateLiveScreen(app, "com.zhiliaoapp.musically", InAppActivityClassifier.SUB_ALL, { false })
        )
        assertEquals(
            FocusAndDisciplineController.LiveScreenDecision.BLOCK_FULL_APP,
            FocusAndDisciplineController.evaluateLiveScreen(app, "com.google.android.youtube", InAppActivityClassifier.SUB_ALL, { false })
        )

        // Ending focus unlocks YouTube too
        val endRes = LifeMonitorTools.handle(
            "focus_discipline_mode",
            app,
            JSONObject().put("action", "end_panic_focus")
        )
        assertTrue(endRes.optBoolean("success"))
        assertEquals(
            FocusAndDisciplineController.LiveScreenDecision.ALLOW,
            FocusAndDisciplineController.evaluateLiveScreen(app, "com.google.android.youtube", InAppActivityClassifier.SUB_ALL, { false })
        )
    }

    @Test
    fun blockingOverlayIsStrictlyScopedInsideBlockedAppAndAutoDismissesOnExitOrLock() = runBlocking {
        ShadowSettings.setCanDrawOverlays(true)
        var mediaPausedCount = 0
        InstantBlockShieldOverlay.mediaPauseHookForTest = { mediaPausedCount++ }

        var simulatedSnap = InstantBlockShieldOverlay.ForegroundSnapshot(
            topAppPackage = "com.zhiliaoapp.musically",
            activeRootPackage = "com.zhiliaoapp.musically",
            isScreenLockedOrOff = false,
            isHomeOrLauncher = false,
            isSystemUiOrRecents = false
        )
        InstantBlockShieldOverlay.foregroundSnapshotProvider = { simulatedSnap }

        val blockRes = LifeMonitorTools.handle(
            "focus_discipline_mode",
            app,
            JSONObject().put("action", "block_app").put("app_name", "TikTok")
        )
        assertTrue(blockRes.optBoolean("success"))
        val blockedPkgs = blockRes.getJSONArray("blockedPackages").toString()
        assertTrue(blockedPkgs.contains("com.zhiliaoapp.musically"))
        assertTrue(blockedPkgs.contains("com.zhiliaoapp.musically.go"))

        val attached = InstantBlockShieldOverlay.showOrUpdateSynchronously(
            ctx = app,
            pkg = "com.zhiliaoapp.musically",
            appLabel = "TikTok",
            mode = "APP_LOCK",
            title = "TikTok • Locked by ARKITAK",
            reason = "Testing",
            endMs = 0L,
            interventionId = "",
            subActivity = InAppActivityClassifier.SUB_ALL
        )
        assertTrue(attached)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(InstantBlockShieldOverlay.isShowing("com.zhiliaoapp.musically"))
        assertEquals(1, mediaPausedCount)

        // Leaving TikTok to Xiaomi MIUI Home (does not contain "launcher") must auto-dismiss via watchdog
        simulatedSnap = InstantBlockShieldOverlay.ForegroundSnapshot(
            topAppPackage = "com.miui.home",
            activeRootPackage = "com.miui.home",
            isScreenLockedOrOff = false,
            isHomeOrLauncher = true,
            isSystemUiOrRecents = false
        )
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
        assertFalse(InstantBlockShieldOverlay.isShowing())

        // Re-opening TikTok raises shield again cleanly; switching to ARKITAK dismisses it
        simulatedSnap = InstantBlockShieldOverlay.ForegroundSnapshot(
            topAppPackage = "com.zhiliaoapp.musically",
            activeRootPackage = "com.zhiliaoapp.musically"
        )
        assertTrue(
            InstantBlockShieldOverlay.showOrUpdateSynchronously(
                ctx = app,
                pkg = "com.zhiliaoapp.musically",
                appLabel = "TikTok",
                mode = "APP_LOCK",
                title = "TikTok • Locked by ARKITAK",
                reason = "Testing",
                endMs = 0L,
                interventionId = "",
                subActivity = InAppActivityClassifier.SUB_ALL
            )
        )
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(InstantBlockShieldOverlay.isShowing("com.zhiliaoapp.musically"))

        simulatedSnap = InstantBlockShieldOverlay.ForegroundSnapshot(
            topAppPackage = app.packageName,
            activeRootPackage = app.packageName
        )
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
        assertFalse(InstantBlockShieldOverlay.isShowing())

        // Re-opening TikTok raises shield; locking screen dismisses it
        simulatedSnap = InstantBlockShieldOverlay.ForegroundSnapshot(
            topAppPackage = "com.zhiliaoapp.musically",
            activeRootPackage = "com.zhiliaoapp.musically"
        )
        InstantBlockShieldOverlay.showOrUpdateSynchronously(
            ctx = app,
            pkg = "com.zhiliaoapp.musically",
            appLabel = "TikTok",
            mode = "APP_LOCK",
            title = "TikTok • Locked by ARKITAK",
            reason = "Testing",
            endMs = 0L,
            interventionId = "",
            subActivity = InAppActivityClassifier.SUB_ALL
        )
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(InstantBlockShieldOverlay.isShowing())

        simulatedSnap = InstantBlockShieldOverlay.ForegroundSnapshot(
            topAppPackage = "com.zhiliaoapp.musically",
            activeRootPackage = "com.android.systemui",
            isScreenLockedOrOff = true
        )
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
        assertFalse(InstantBlockShieldOverlay.isShowing())
    }

    @Test
    fun queuedBackgroundOverlayAttachIsCancelledIfDismissedBeforeMainRuns() = runBlocking {
        ShadowSettings.setCanDrawOverlays(true)
        LifeMonitorTools.handle(
            "focus_discipline_mode",
            app,
            JSONObject().put("action", "block_app").put("app_name", "TikTok")
        )

        val posted = CountDownLatch(1)
        Thread {
            InstantBlockShieldOverlay.showOrUpdateSynchronously(
                ctx = app,
                pkg = "com.zhiliaoapp.musically",
                appLabel = "TikTok",
                mode = "APP_LOCK",
                title = "TikTok • Locked",
                reason = "Test",
                endMs = 0L,
                interventionId = "",
                subActivity = InAppActivityClassifier.SUB_ALL
            )
            posted.countDown()
        }.start()
        assertTrue(posted.await(2, TimeUnit.SECONDS))

        // Dismiss before main looper drains the queued attach runnable
        InstantBlockShieldOverlay.dismiss()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(InstantBlockShieldOverlay.isShowing())

        // Also ensure transient background video content-change ticks are ignored while launches are NOT ignored
        InstantBlockShieldOverlay.suppressTransientEventsForPackage("com.zhiliaoapp.musically", 1800L)
        assertTrue(InstantBlockShieldOverlay.shouldIgnoreTransientEvent("com.zhiliaoapp.musically", isContentOrScroll = true))
        assertFalse(InstantBlockShieldOverlay.shouldIgnoreTransientEvent("com.zhiliaoapp.musically", isContentOrScroll = false))
    }

    @Test
    fun focusDisciplineToolReportsOverlayStateAndForceDismissesOnUnblockOrDismissOverlay() = runBlocking {
        ShadowSettings.setCanDrawOverlays(true)
        LifeMonitorTools.handle(
            "focus_discipline_mode",
            app,
            JSONObject().put("action", "block_app").put("app_name", "TikTok")
        )
        InstantBlockShieldOverlay.showOrUpdateSynchronously(
            ctx = app,
            pkg = "com.zhiliaoapp.musically",
            appLabel = "TikTok",
            mode = "APP_LOCK",
            title = "TikTok • Locked",
            reason = "Test",
            endMs = 0L,
            interventionId = "",
            subActivity = InAppActivityClassifier.SUB_ALL
        )
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(InstantBlockShieldOverlay.isShowing("com.zhiliaoapp.musically"))

        val status = LifeMonitorTools.handle(
            "focus_discipline_mode",
            app,
            JSONObject().put("action", "overlay_status")
        )
        assertTrue(status.optBoolean("overlayShowing"))
        assertEquals("com.zhiliaoapp.musically", status.optString("overlayPackage"))

        // Calling stop_focus when only targeted manual lock exists returns honest hint rather than failing silently
        val stopFocus = LifeMonitorTools.handle(
            "focus_discipline_mode",
            app,
            JSONObject().put("action", "stop_focus")
        )
        assertFalse(stopFocus.optBoolean("success"))
        assertTrue(stopFocus.optString("message").contains("TikTok"))

        // Unblocking by generic "overlay" target or app name dismisses the overlay and unlocks TikTok
        val unblock = LifeMonitorTools.handle(
            "focus_discipline_mode",
            app,
            JSONObject().put("action", "unblock_app").put("app_name", "overlay")
        )
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(unblock.optBoolean("success"))
        assertTrue(unblock.optBoolean("overlayDismissed"))
        assertFalse(InstantBlockShieldOverlay.isShowing())
        assertFalse(FocusAndDisciplineController.isPackageBlockedNow(app, "com.zhiliaoapp.musically"))
    }

    @Test
    fun redesignedGuardianBlockerActivityRendersDragonStageChatAndOverrideFlow() = runBlocking {
        LifeMonitorTools.handle(
            "focus_discipline_mode",
            app,
            JSONObject().put("action", "block_app").put("app_name", "YouTube")
        )

        val intent = Intent(app, FocusBlockerActivity::class.java).apply {
            putExtra(FocusBlockerActivity.EXTRA_BLOCKED_PKG, "com.google.android.youtube")
            putExtra(FocusBlockerActivity.EXTRA_BLOCKED_APP_LABEL, "YouTube")
            putExtra(FocusBlockerActivity.EXTRA_FOCUS_MODE, "APP_LOCK")
            putExtra(FocusBlockerActivity.EXTRA_FOCUS_TITLE, "YouTube • Locked by ARKITAK")
            putExtra(FocusBlockerActivity.EXTRA_BLOCK_REASON, "Targeted app lock requested by owner.")
        }
        val controller = Robolectric.buildActivity(FocusBlockerActivity::class.java, intent).setup()
        val activity = controller.get()
        val decor = activity.window.decorView

        val rootContent = decor.findViewById<android.view.ViewGroup>(android.R.id.content).getChildAt(0) as GuardianBlockerView
        val touchEvent = MotionEvent.obtain(0L, 0L, MotionEvent.ACTION_DOWN, 10f, 10f, 0)
        assertTrue(rootContent.onTouchEvent(touchEvent))
        touchEvent.recycle()

        assertNotNull(decor.findViewWithTag<View>("dragon_guardian_stage"))
        val headline = decor.findViewWithTag<TextView>("blocker_headline")
        assertNotNull(headline)
        assertEquals("App Blocked", headline.text.toString())
        assertNotNull(decor.findViewWithTag<EditText>("blocker_chat_input"))

        // Tapping Emergency Override reveals in-view frosted confirmation card
        val btnOverride = decor.findViewWithTag<View>("btn_emergency_override")
        val confirmCard = decor.findViewWithTag<View>("override_confirm_card")
        assertEquals(View.GONE, confirmCard.visibility)
        btnOverride.performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(View.VISIBLE, confirmCard.visibility)
    }

    @Test
    fun processTextAskActivityHandlesSelectionQuickActionsAndWritableReplace() {
        ProcessTextAskActivity.llmOverrideForTest = { _, _, turns ->
            val last = turns.last().second
            GeminiText.Reply("Refined: ${last.take(24)}", null)
        }

        val writableIntent = Intent(Intent.ACTION_PROCESS_TEXT).apply {
            putExtra(Intent.EXTRA_PROCESS_TEXT, "Original snippet to rewrite")
            putExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, false)
        }
        val controller = Robolectric.buildActivity(ProcessTextAskActivity::class.java, writableIntent).setup()
        val activity = controller.get()

        val deadline = System.currentTimeMillis() + 3_000L
        val tvBody = activity.window.decorView.findViewWithTag<TextView>("tv_ask_answer_body")
        while (tvBody.text.toString().contains("Analyzing") && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(15L)
        }
        shadowOf(Looper.getMainLooper()).idle()

        val tvPreview = activity.window.decorView.findViewWithTag<TextView>("tv_selected_text_preview")
        assertEquals("Original snippet to rewrite", tvPreview.text.toString())
        assertTrue(tvBody.text.toString().startsWith("Refined:"))

        val btnReplace = activity.window.decorView.findViewWithTag<View>("btn_ask_replace")
        assertEquals(View.VISIBLE, btnReplace.visibility)
        btnReplace.performClick()
        shadowOf(Looper.getMainLooper()).idle()

        val shadowAct = shadowOf(activity)
        assertEquals(Activity.RESULT_OK, shadowAct.resultCode)
        assertTrue(
            shadowAct.resultIntent?.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()
                ?.startsWith("Refined:") == true
        )
        assertTrue(activity.isFinishing)
    }

    @Test
    fun promptGeneratorExplicitlyAllowsMainLlmDirectChatAndMusicWithoutChatLlmRefusal() {
        val prompt = PromptGenerator.generateSystemPrompt(personality = "ARKITAK", userName = "")
        assertTrue(prompt.contains("play_music"))
        assertTrue(prompt.contains("focus_discipline_mode"))
        assertTrue(prompt.contains("NEVER say \"Chat LLM is not configured\" for any direct conversation"))
        assertTrue(prompt.contains("তুমি"))
    }
}
