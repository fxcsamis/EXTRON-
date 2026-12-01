package com.jarvis.assistant.ui.popup

import android.app.Application
import android.content.Context
import android.content.Intent
import android.view.View
import android.webkit.WebView
import android.widget.EditText
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.jarvis.assistant.automation.tools.ArkitakToolCatalog
import com.jarvis.assistant.automation.tools.ArkitakToolDispatcher
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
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
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SpecialPopupEngineAndActivityTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        org.robolectric.shadows.ShadowSettings.setCanDrawOverlays(false)
        SpecialPopupEngine.resetForTest()
        SpecialPopupOverlay.dismiss()
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        File(ctx.filesDir, "arkitak_special_popups").deleteRecursively()
    }

    @After
    fun tearDown() {
        org.robolectric.shadows.ShadowSettings.setCanDrawOverlays(false)
        SpecialPopupEngine.resetForTest()
        SpecialPopupOverlay.dismiss()
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        File(ctx.filesDir, "arkitak_special_popups").deleteRecursively()
    }

    @Test
    fun createEvolvePatchInspectAndReopen_preservesCustomHtmlAndFeatures() {
        var launchedIntent: Intent? = null
        SpecialPopupEngine.popupLauncher = { _, i ->
            launchedIntent = i
            true
        }

        val weatherHtml = """
            <div class="weather-hero">
              <svg viewBox="0 0 64 64" width="48" height="48"><circle cx="32" cy="32" r="14" fill="#FBBF24"/></svg>
              <div id="temp_now">28°C</div>
              <div id="cond_text">Partly Cloudy</div>
              <button onclick="window.Arkitak.ask('Show hourly rain outlook')">Hourly</button>
            </div>
        """.trimIndent()

        val createRes = runBlocking {
            ArkitakToolDispatcher.execute(
                ctx = ctx,
                name = "special_popup",
                args = JSONObject()
                    .put("action", "create")
                    .put("design_id", "weather_live")
                    .put("title", "Dhaka Weather")
                    .put("subtitle", "Live Forecast • Open-Meteo")
                    .put("accent_color", "#F59E0B")
                    .put("html", weatherHtml)
                    .put("css", ".weather-hero{padding:12px;border-radius:16px;}")
                    .put("data_json", JSONObject().put("tempC", 28).put("city", "Dhaka").toString())
                    .put("features", JSONArray().put("current_conditions"))
                    .put(
                        "follow_ups",
                        JSONArray()
                            .put(JSONObject().put("label", "Tomorrow").put("prompt", "Show tomorrow's forecast in the popup"))
                            .put(JSONObject().put("label", "Rain Alert").put("prompt", "Check rain probability"))
                    )
            )
        }
        assertTrue(createRes.optBoolean("success"))
        assertTrue(createRes.optBoolean("popupShown"))
        assertEquals("weather_live", createRes.optString("design_id"))
        assertNotNull(launchedIntent)
        assertEquals(SpecialPopupActivity::class.java.name, launchedIntent!!.component?.className)

        val firstRev = SpecialPopupEngine.state.value.htmlRevision
        assertTrue(firstRev > 0)

        // Append a new modular feature without erasing existing weather UI
        val addFeatureRes = SpecialPopupEngine.handleToolCommand(
            ctx,
            JSONObject()
                .put("action", "append_feature")
                .put("design_id", "weather_live")
                .put("feature_id", "aqi_uv")
                .put("append_html", "<div class='ark-card'>AQI 68 Moderate • UV Index 5</div>")
        )
        assertTrue(addFeatureRes.optBoolean("success"))
        val stateAfterAppend = SpecialPopupEngine.state.value
        assertTrue(stateAfterAppend.rawHtml.contains("weather-hero"))
        assertTrue(stateAfterAppend.rawHtml.contains("data-ark-feature=\"aqi_uv\""))
        assertTrue("aqi_uv" in stateAfterAppend.features)
        assertEquals("Appending a feature without CSS/JS changes should patch live without full reload", firstRev, stateAfterAppend.htmlRevision)
        assertEquals("append_feature", stateAfterAppend.incrementalPatch?.type)

        // Flicker-free live slot update
        val slotRes = SpecialPopupEngine.handleToolCommand(
            ctx,
            JSONObject()
                .put("action", "update")
                .put("design_id", "weather_live")
                .put("update_slots", JSONObject().put("temp_now", "30°C").put("cond_text", "Clear & Sunny").toString())
        )
        assertTrue(slotRes.optBoolean("success"))
        val stateAfterSlot = SpecialPopupEngine.state.value
        assertFalse(slotRes.optBoolean("reloadedFullDom"))
        assertTrue(stateAfterSlot.rawHtml.contains("30°C"))
        assertEquals("slots", stateAfterSlot.incrementalPatch?.type)

        // Inspect state & verify HTML composition security/bridge
        val inspectRes = SpecialPopupEngine.handleToolCommand(
            ctx,
            JSONObject().put("action", "read_state").put("design_id", "weather_live")
        )
        assertTrue(inspectRes.optBoolean("success"))
        assertTrue(inspectRes.optString("html_snippet").contains("AQI 68 Moderate"))

        val fullDoc = SpecialPopupEngine.composeDocument(stateAfterSlot)
        assertTrue(fullDoc.contains("Content-Security-Policy"))
        assertTrue(fullDoc.contains("window.Arkitak"))
        assertTrue(fullDoc.contains("window.ARKITAK_STATE"))
        assertTrue(fullDoc.contains(".weather-hero"))

        // Close, verify persistence, and reopen saved design
        SpecialPopupEngine.handleToolCommand(ctx, JSONObject().put("action", "close"))
        assertFalse(SpecialPopupEngine.state.value.isOpen)

        val listRes = SpecialPopupEngine.handleToolCommand(ctx, JSONObject().put("action", "list_designs"))
        assertEquals(1, listRes.optInt("count"))

        val reopenRes = SpecialPopupEngine.handleToolCommand(
            ctx,
            JSONObject().put("action", "open_saved").put("design_id", "weather_live")
        )
        assertTrue(reopenRes.optBoolean("success"))
        assertTrue(SpecialPopupEngine.state.value.isOpen)
        assertTrue(SpecialPopupEngine.state.value.rawHtml.contains("30°C"))
    }

    @Test
    fun specialPopupActivity_rendersDynamicTitleChipsAndDispatchesFollowUps() {
        val dispatched = ArrayList<String>()
        SpecialPopupEngine.popupLauncher = { _, _ -> true }
        SpecialPopupEngine.followUpExecutor = { _, prompt -> dispatched.add(prompt) }

        SpecialPopupEngine.handleToolCommand(
            ctx,
            JSONObject()
                .put("action", "create")
                .put("design_id", "tools_custom")
                .put("title", "Tools Command Canvas")
                .put("subtitle", "146 Capabilities Ready")
                .put("summary", "Interactive custom overview of ARKITAK tools.")
                .put(
                    "follow_ups",
                    JSONArray()
                        .put(JSONObject().put("label", "Shizuku Tools").put("prompt", "Show Shizuku diagnostic tools in this popup"))
                        .put(JSONObject().put("label", "Add Search Bar").put("prompt", "Add a live filter bar to this tools popup"))
                )
        )

        assertNotNull(
            ArkitakToolCatalog.allDeclarations().firstOrNull { it.optString("name") == "special_popup" }
        )

        val controller = Robolectric.buildActivity(
            SpecialPopupActivity::class.java,
            SpecialPopupActivity.createIntent(ctx)
        ).setup()
        val activity = controller.get()
        val decor = activity.window.decorView

        val titleView = decor.findViewWithTag<TextView>("special_popup_title")
        val subView = decor.findViewWithTag<TextView>("special_popup_subtitle")
        val webView = decor.findViewWithTag<WebView>("special_popup_webview")
        val chip0 = decor.findViewWithTag<TextView>("special_popup_followup_0")
        val input = decor.findViewWithTag<EditText>("special_popup_input")
        val sendBtn = decor.findViewWithTag<View>("special_popup_send")

        assertEquals("Tools Command Canvas", titleView.text.toString())
        assertEquals("146 Capabilities Ready", subView.text.toString())
        assertNotNull(webView)
        assertNotNull(chip0)
        assertEquals("Shizuku Tools", chip0.text.toString())

        // Tapping follow-up chip triggers executor and marks updating state
        chip0.performClick()
        assertEquals(listOf("Show Shizuku diagnostic tools in this popup"), dispatched)
        assertTrue(SpecialPopupEngine.state.value.isUpdating)

        // Typing custom modification instruction triggers follow-up cleanly
        input.setText("এখানে ব্যাটারি কার্ড যোগ করো")
        sendBtn.performClick()
        assertEquals(2, dispatched.size)
        assertEquals("এখানে ব্যাটারি কার্ড যোগ করো", dispatched[1])

        // Prompt hint reports active popup context
        val hint = SpecialPopupEngine.activePromptHint()
        assertNotNull(hint)
        assertTrue(hint!!.contains("tools_custom"))
    }

    @Test
    fun specialPopup_prefersFloatingOverlayWhenOverlayPermissionGranted_andRendersCyberGlassCss() {
        org.robolectric.shadows.ShadowSettings.setCanDrawOverlays(true)
        var activityLaunchCount = 0
        SpecialPopupEngine.popupLauncher = { _, _ ->
            activityLaunchCount++
            true
        }

        val res = SpecialPopupEngine.handleToolCommand(
            ctx,
            JSONObject()
                .put("action", "create")
                .put("design_id", "weather_cyber")
                .put("title", "Dhaka Weather")
                .put("subtitle", "Live Cyber HUD")
                .put("html", "<div class='ark-card'><div class='ark-kpi'>29°C</div></div>")
        )
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()

        assertTrue(res.optBoolean("success"))
        assertTrue(res.optBoolean("popupShown"))
        assertEquals("Should display as floating WindowManager overlay instead of launching an Activity", 0, activityLaunchCount)
        assertTrue(SpecialPopupOverlay.isShowing())
        assertTrue(SpecialPopupEngine.isPopupActiveOrOpen())

        val doc = SpecialPopupEngine.composeDocument(SpecialPopupEngine.state.value)
        assertTrue(doc.contains("backdrop-filter: blur(18px)"))
        assertTrue(doc.contains(".ark-grid"))
        assertTrue(doc.contains(".ark-kpi"))

        SpecialPopupEngine.handleToolCommand(ctx, JSONObject().put("action", "close"))
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertFalse(SpecialPopupOverlay.isShowing())
        assertFalse(SpecialPopupEngine.state.value.isOpen)
    }
}
