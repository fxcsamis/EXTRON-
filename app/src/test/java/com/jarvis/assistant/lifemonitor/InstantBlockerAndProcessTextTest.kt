package com.jarvis.assistant.lifemonitor

import android.app.Activity
import android.content.Intent
import android.os.Looper
import android.view.View
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.arkitak.guardian.agent.GuardianToolRegistry
import com.arkitak.guardian.blocker.AppBlocker
import com.arkitak.guardian.blocker.GuardianBlockActivity
import com.arkitak.guardian.data.GuardianRepository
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class InstantBlockerAndProcessTextTest {

    private lateinit var app: JarvisApp

    @Before
    fun setUp() = runBlocking {
        app = ApplicationProvider.getApplicationContext()
        app.ensureInit()
        ProcessTextAskActivity.llmOverrideForTest = null
        LifeMonitorPreferences.clearAllPreferences(app)
        LifeMonitorDatabase.wipeAllLocalData(app)
        GuardianRepository.resetAllForTest(app)
        AppBlocker.clearAllCooldowns()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @After
    fun tearDown() = runBlocking {
        ProcessTextAskActivity.llmOverrideForTest = null
        shadowOf(Looper.getMainLooper()).idle()
        LifeMonitorDatabase.wipeAllLocalData(app)
        LifeMonitorPreferences.clearAllPreferences(app)
        GuardianRepository.resetAllForTest(app)
        AppBlocker.clearAllCooldowns()
    }

    @Test
    fun targetedBlockAppOnlyBlocksRequestedAppAndLeavesOtherAppsUnlocked() = runBlocking {
        val res = GuardianToolRegistry.handle(
            GuardianToolRegistry.TOOL_BLOCK_APP,
            app,
            JSONObject().put("app_name", "YouTube").put("duration_minutes", 30)
        )
        assertTrue(res.optBoolean("success"))

        val ytDecision = AppBlocker.evaluateApp(app, "com.google.android.youtube")
        val tiktokDecision = AppBlocker.evaluateApp(app, "com.zhiliaoapp.musically")
        val instaDecision = AppBlocker.evaluateApp(app, "com.instagram.android")

        assertTrue(ytDecision.blocked)
        assertEquals("MANUAL_RULE", ytDecision.source)
        assertFalse(tiktokDecision.blocked)
        assertFalse(instaDecision.blocked)

        val unblockRes = GuardianToolRegistry.handle(
            GuardianToolRegistry.TOOL_UNBLOCK_APP,
            app,
            JSONObject().put("app_name", "YouTube").put("confirmed", true)
        )
        assertTrue(unblockRes.optBoolean("success"))
        assertFalse(AppBlocker.evaluateApp(app, "com.google.android.youtube").blocked)
    }

    @Test
    fun focusModeBlocksNonEssentialAppsAndEndingFocusUnlocksImmediately() = runBlocking {
        val start = GuardianToolRegistry.handle(
            GuardianToolRegistry.TOOL_START_FOCUS,
            app,
            JSONObject()
                .put("profile", "DEEP_WORK_50")
                .put("duration_minutes", 45)
                .put("allowed_apps", "com.zhiliaoapp.musically")
        )
        assertTrue(start.optBoolean("success"))

        assertFalse("Explicitly allowed app remains accessible", AppBlocker.evaluateApp(app, "com.zhiliaoapp.musically").blocked)
        assertTrue("Other distracting apps blocked during focus", AppBlocker.evaluateApp(app, "com.google.android.youtube").blocked)

        val endRes = GuardianToolRegistry.handle(
            GuardianToolRegistry.TOOL_END_FOCUS,
            app,
            JSONObject().put("confirmed", true)
        )
        assertTrue(endRes.optBoolean("success"))
        assertFalse(AppBlocker.evaluateApp(app, "com.google.android.youtube").blocked)
    }

    @Test
    fun guardianBlockActivityLaunchesCleanlyWhenAppIntercepted() = runBlocking {
        GuardianToolRegistry.handle(
            GuardianToolRegistry.TOOL_BLOCK_APP,
            app,
            JSONObject().put("app_name", "YouTube")
        )

        var homeCalled = false
        var backCalled = false
        val directIntercepted = AppBlocker.interceptIfBlocked(
            context = app,
            packageName = "com.google.android.youtube",
            performHome = { homeCalled = true },
            performBack = { backCalled = true }
        )
        assertTrue(directIntercepted)
        assertTrue("Direct Auto-Back default should trigger back without Paused screen", backCalled)
        assertFalse(homeCalled)

        // When user disables Direct Auto-Back, fallback block screen launches cleanly
        val configRes = GuardianToolRegistry.handle(
            GuardianToolRegistry.TOOL_CONFIGURE_APP_BLOCKER,
            app,
            JSONObject().put("direct_back_mode", false).put("confirmed", true)
        )
        assertTrue(configRes.optBoolean("success"))
        AppBlocker.clearAllCooldowns()

        val intercepted = AppBlocker.interceptIfBlocked(
            context = app,
            packageName = "com.google.android.youtube",
            performHome = { homeCalled = true },
            performBack = { backCalled = true }
        )
        assertTrue(intercepted)
        assertTrue(homeCalled)

        val startedIntent = shadowOf(app).nextStartedActivity
        assertNotNull(startedIntent)
        assertEquals(GuardianBlockActivity::class.java.name, startedIntent.component?.className)
        assertEquals("com.google.android.youtube", startedIntent.getStringExtra(GuardianBlockActivity.EXTRA_PACKAGE_NAME))

        val controller = Robolectric.buildActivity(GuardianBlockActivity::class.java, startedIntent).setup()
        assertFalse(controller.get().isFinishing)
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
    fun promptGeneratorExplicitlyAllowsMainLlmDirectChatAndGuardianToolsWithoutChatLlmRefusal() {
        val prompt = PromptGenerator.generateSystemPrompt(personality = "ARKITAK", userName = "")
        assertTrue(prompt.contains("play_music"))
        assertTrue(prompt.contains("guardian_block_app"))
        assertTrue(prompt.contains("guardian_get_dashboard"))
        assertTrue(prompt.contains("NEVER say \"Chat LLM is not configured\" for any direct conversation"))
        assertTrue(prompt.contains("তুমি"))
    }
}
