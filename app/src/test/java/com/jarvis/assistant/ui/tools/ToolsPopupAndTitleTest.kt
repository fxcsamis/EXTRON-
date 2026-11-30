package com.jarvis.assistant.ui.tools

import android.app.Application
import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.EditText
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.jarvis.assistant.automation.tools.ArkitakToolCatalog
import com.jarvis.assistant.automation.tools.PersistentToolRegistry
import com.jarvis.assistant.data.preferences.CommanderProfile
import com.jarvis.assistant.util.PromptGenerator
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ToolsPopupAndTitleTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        ctx.getSharedPreferences(CommanderProfile.PREF_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        PersistentToolRegistry.resetForTest()
    }

    @After
    fun tearDown() {
        PersistentToolRegistry.resetForTest()
    }

    @Test
    fun banglishAndBengaliExplicitTitleCommands_lockTitleAndRejectSamiFallback() {
        val r1 = CommanderProfile.applyCommanderInstruction(ctx, "Amaka king bola dakhba a")
        assertNotNull(r1)
        assertEquals("title", r1!!.changedField)
        assertEquals("King", r1.newValue)
        assertTrue(CommanderProfile.isExplicitTitle(ctx))
        assertEquals("King", CommanderProfile.effectiveTitle(ctx, "Sami"))

        ctx.getSharedPreferences(CommanderProfile.PREF_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        val r2 = CommanderProfile.applyCommanderInstruction(ctx, "Amaka sudu king bola dakio")
        assertNotNull(r2)
        assertEquals("King", r2!!.newValue)

        ctx.getSharedPreferences(CommanderProfile.PREF_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        val r3 = CommanderProfile.applyCommanderInstruction(ctx, "আমাকে শুধু কিং বলে ডাকো")
        assertNotNull(r3)
        assertEquals("title", r3!!.changedField)
        assertEquals("কিং", r3.newValue)

        // Prompt lock enforces ONLY King and rejects Sami even when userName alias exists
        CommanderProfile.setPreferredTitle(ctx, "King", explicit = true)
        val block = CommanderProfile.promptBlock(ctx, "Sami")
        assertTrue(block.contains("STRICT ADDRESSING LOCK"))
        assertTrue(block.contains("\"King\""))
        assertTrue(block.contains("\"Sami\""))

        val fullPrompt = PromptGenerator.generateSystemPrompt(
            personality = "Balanced",
            userName = "Sami",
            commanderSection = block
        )
        assertTrue(fullPrompt.contains("Address the owner ONLY as 'King'"))
        assertFalse(
            "Explicit King title should replace hardcoded 'My King' in Shizuku prompt rule",
            fullPrompt.contains("No pending Shizuku request from [app name], My King.")
        )

        // Reject-name command records explicit ban without setting a wrong title
        val reject = CommanderProfile.applyCommanderInstruction(ctx, "Sami bolo na")
        assertNotNull(reject)
        assertEquals("directive", reject!!.changedField)
        assertTrue(reject.newValue.contains("Sami"))
    }

    @Test
    fun companionPreferencesTool_setsGetsAndClearsTitle() {
        assertNotNull(
            ArkitakToolCatalog.allDeclarations().firstOrNull { it.optString("name") == "companion_preferences" }
        )

        val setRes = CommanderProfile.handleToolCommand(
            ctx,
            JSONObject().put("action", "set_title").put("preferred_title", "king")
        )
        assertTrue(setRes.optBoolean("success"))
        assertEquals("King", setRes.optString("preferredTitle"))
        assertTrue(setRes.optBoolean("explicitTitle"))

        val getRes = CommanderProfile.handleToolCommand(ctx, JSONObject().put("action", "get"))
        assertTrue(getRes.optBoolean("success"))
        assertEquals("King", getRes.optString("preferredTitle"))
        assertTrue(getRes.optBoolean("explicitTitle"))

        val clearRes = CommanderProfile.handleToolCommand(ctx, JSONObject().put("action", "clear_title"))
        assertTrue(clearRes.optBoolean("success"))
        assertFalse(clearRes.optBoolean("explicitTitle"))
        assertFalse(CommanderProfile.isExplicitTitle(ctx))
    }

    @Test
    fun toolRegistryShowPopup_launchesToolsRegistryPopupActivity_whileListDoesNot() {
        var launchedIntent: Intent? = null
        PersistentToolRegistry.popupLauncher = { _, intent ->
            launchedIntent = intent
            true
        }

        val listRes = PersistentToolRegistry.handleToolCommand(
            ctx,
            JSONObject().put("action", "list")
        )
        assertTrue(listRes.optBoolean("success"))
        assertFalse(listRes.optBoolean("popupShown", true))
        assertEquals(null, launchedIntent)

        val popupRes = PersistentToolRegistry.handleToolCommand(
            ctx,
            JSONObject()
                .put("action", "show_popup")
                .put("status", "ready")
                .put("query", "tool_registry")
        )
        assertTrue(popupRes.optBoolean("success"))
        assertTrue(popupRes.optBoolean("popupShown"))
        assertTrue(popupRes.optInt("totalTools") > 0)
        assertNotNull(launchedIntent)
        assertEquals(
            ToolsRegistryPopupActivity::class.java.name,
            launchedIntent!!.component?.className
        )
        assertEquals("ready", launchedIntent!!.getStringExtra(ToolsRegistryPopupActivity.EXTRA_STATUS))
        assertEquals("tool_registry", launchedIntent!!.getStringExtra(ToolsRegistryPopupActivity.EXTRA_QUERY))
    }

    @Test
    fun toolsRegistryPopupActivity_rendersIndexedToolsAndFiltersLive() {
        val controller = Robolectric.buildActivity(
            ToolsRegistryPopupActivity::class.java,
            ToolsRegistryPopupActivity.createIntent(ctx)
        ).setup()
        val activity = controller.get()
        val decor = activity.window.decorView

        val titleView = decor.findViewWithTag<TextView>("tools_popup_title")
        val searchInput = decor.findViewWithTag<EditText>("tools_popup_search")
        val recycler = decor.findViewWithTag<RecyclerView>("tools_popup_list")
        val emptyBox = decor.findViewWithTag<View>("tools_popup_empty")
        val resetBtn = decor.findViewWithTag<View>("tools_popup_reset_filters")

        assertNotNull(titleView)
        assertNotNull(searchInput)
        assertNotNull(recycler)
        assertNotNull(emptyBox)
        assertNotNull(resetBtn)

        val initialCount = recycler.adapter?.itemCount ?: 0
        assertTrue("Expected tools popup to display indexed tools, got $initialCount", initialCount > 10)
        assertEquals(View.VISIBLE, recycler.visibility)
        assertEquals(View.GONE, emptyBox.visibility)

        // Filter to a specific tool
        searchInput.setText("companion_preferences")
        assertEquals(1, recycler.adapter?.itemCount ?: -1)
        assertEquals(View.VISIBLE, recycler.visibility)

        // Filter with no matches -> shows empty state
        searchInput.setText("zzz_missing_tool_999")
        assertEquals(0, recycler.adapter?.itemCount ?: -1)
        assertEquals(View.GONE, recycler.visibility)
        assertEquals(View.VISIBLE, emptyBox.visibility)

        // Reset restores all tools
        resetBtn.performClick()
        assertEquals(initialCount, recycler.adapter?.itemCount ?: -1)
        assertEquals(View.VISIBLE, recycler.visibility)
        assertEquals(View.GONE, emptyBox.visibility)
    }
}
