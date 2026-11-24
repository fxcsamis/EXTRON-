package com.jarvis.assistant.vision

import android.content.ClipboardManager
import android.content.Context
import android.graphics.Rect
import androidx.test.core.app.ApplicationProvider
import com.jarvis.assistant.automation.accessibility.AppProfiles
import com.jarvis.assistant.shizuku.ShizukuManager
import com.jarvis.assistant.shizuku.tools.ShellEnv
import com.jarvis.assistant.shizuku.tools.ShizukuScreenDriver
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TypingPipelineRecoveryTest {

    private lateinit var context: Context

    private val tiktokHomeXml = """
        <?xml version='1.0' encoding='UTF-8' standalone='yes' ?>
        <hierarchy rotation="0">
          <node index="0" text="" resource-id="" class="android.widget.FrameLayout" package="com.zhiliaoapp.musically" content-desc="" clickable="false" scrollable="false" focused="false" bounds="[0,0][1080,2400]">
            <node index="0" text="Following" resource-id="" class="android.widget.TextView" package="com.zhiliaoapp.musically" content-desc="Following" clickable="true" scrollable="false" focused="false" bounds="[300,120][490,200]" />
            <node index="1" text="For You" resource-id="" class="android.widget.TextView" package="com.zhiliaoapp.musically" content-desc="For You" clickable="true" scrollable="false" focused="false" bounds="[520,120][700,200]" />
            <node index="2" text="" resource-id="com.zhiliaoapp.musically:id/search_btn" class="android.widget.ImageView" package="com.zhiliaoapp.musically" content-desc="Search" clickable="true" scrollable="false" focused="false" bounds="[940,115][1045,215]" />
          </node>
        </hierarchy>
    """.trimIndent()

    private val tiktokSearchInputXml = """
        <?xml version='1.0' encoding='UTF-8' standalone='yes' ?>
        <hierarchy rotation="0">
          <node index="0" text="" resource-id="" class="android.widget.FrameLayout" package="com.zhiliaoapp.musically" content-desc="" clickable="false" scrollable="false" focused="false" bounds="[0,0][1080,2400]">
            <node index="0" text="" hint="Find related content" resource-id="com.zhiliaoapp.musically:id/et_search_kw" class="android.widget.EditText" package="com.zhiliaoapp.musically" content-desc="Search" clickable="true" scrollable="false" focused="false" bounds="[140,120][860,220]" />
            <node index="1" text="Search" resource-id="com.zhiliaoapp.musically:id/tv_search" class="android.widget.TextView" package="com.zhiliaoapp.musically" content-desc="Search" clickable="true" scrollable="false" focused="false" bounds="[880,120][1040,220]" />
          </node>
        </hierarchy>
    """.trimIndent()

    private val chatGptComposeXml = """
        <?xml version='1.0' encoding='UTF-8' standalone='yes' ?>
        <hierarchy rotation="0">
          <node index="0" text="" resource-id="" class="android.widget.FrameLayout" package="com.openai.chatgpt" content-desc="" clickable="false" scrollable="false" focused="false" bounds="[0,0][1080,2400]">
            <node index="0" text="ChatGPT" resource-id="" class="android.widget.TextView" package="com.openai.chatgpt" content-desc="" clickable="false" scrollable="false" focused="false" bounds="[420,110][660,190]" />
            <node index="1" text="" hint="Ask anything" resource-id="composer_input" class="android.view.View" package="com.openai.chatgpt" content-desc="" clickable="true" scrollable="false" focused="false" bounds="[60,2040][900,2180]" />
            <node index="2" text="" resource-id="send_button" class="android.widget.Button" package="com.openai.chatgpt" content-desc="Send prompt" clickable="true" scrollable="false" focused="false" bounds="[920,2050][1030,2170]" />
          </node>
        </hierarchy>
    """.trimIndent()

    private class SequencedShellEnv(private val dumps: List<String>) : ShellEnv {
        val commands = mutableListOf<String>()
        private var dumpIndex = 0
        override fun isReady(): Boolean = true
        override fun uid(): Int = 2000
        override fun sdkInt(): Int = 34
        override fun exec(command: String, timeoutMs: Long): ShizukuManager.Result {
            commands.add(command)
            return if (command.startsWith("uiautomator dump")) {
                val xml = dumps[minOf(dumpIndex, dumps.lastIndex)]
                dumpIndex++
                ShizukuManager.Result(true, 0, xml)
            } else {
                ShizukuManager.Result(true, 0, "ok")
            }
        }
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    @Test
    fun chatGptHintTextAndAppProfilesResolveComposerInput() {
        assertTrue(AppProfiles.aliasesFor("com.openai.chatgpt", "prompt").contains("ask anything"))
        assertTrue(AppProfiles.aliasesFor("com.zhiliaoapp.musically", "search bar").contains("search"))

        val elements = listOf(
            UiElementInfo(
                id = 1,
                text = "google.com",
                contentDescription = "",
                className = "android.widget.EditText",
                viewId = "com.android.chrome:id/url_bar",
                bounds = Rect(100, 80, 900, 160),
                isClickable = true,
                isCheckable = false,
                isChecked = false,
                isEditable = true,
                isScrollable = false
            ),
            UiElementInfo(
                id = 2,
                text = "",
                contentDescription = "",
                className = "android.view.View",
                viewId = "composer_input",
                bounds = Rect(60, 2040, 900, 2180),
                isClickable = true,
                isCheckable = false,
                isChecked = false,
                isEditable = true,
                isScrollable = false,
                hintText = "Ask anything"
            )
        )

        val engine = UiGroundingEngine()
        val matched = engine.findTargetElement(elements, "Ask anything")
        assertNotNull(matched)
        assertEquals(2, matched!!.id)
        assertEquals("Ask anything", matched.primaryLabel)

        val promptMatched = engine.findTargetElement(elements, "prompt")
        assertNotNull(promptMatched)
        assertEquals(2, promptMatched!!.id)
    }

    @Test
    fun tiktokHomeRevealTriggerResolvesSearchButtonWhenNoEditTextExistsYet() {
        val orchestrator = VisualTaskOrchestrator()
        val elements = listOf(
            UiElementInfo(
                id = 1,
                text = "For You",
                contentDescription = "For You",
                className = "android.widget.TextView",
                viewId = "",
                bounds = Rect(520, 120, 700, 200),
                isClickable = true,
                isCheckable = false,
                isChecked = false,
                isEditable = false,
                isScrollable = false
            ),
            UiElementInfo(
                id = 2,
                text = "",
                contentDescription = "Search",
                className = "android.widget.ImageView",
                viewId = "com.zhiliaoapp.musically:id/search_btn",
                bounds = Rect(940, 115, 1045, 215),
                isClickable = true,
                isCheckable = false,
                isChecked = false,
                isEditable = false,
                isScrollable = false
            )
        )

        assertTrue(orchestrator.findNonUrlEditable(elements).isEmpty())
        val trigger = orchestrator.findRevealTrigger(elements, "search bar")
        assertNotNull(trigger)
        assertEquals(2, trigger!!.id)
    }

    @Test
    fun handleTypeTransitionsFromTikTokSearchButtonToEditTextAndSubmits() = runBlocking {
        val env = SequencedShellEnv(listOf(tiktokHomeXml, tiktokSearchInputXml, tiktokSearchInputXml))
        val orchestrator = VisualTaskOrchestrator(
            shizukuReady = { true },
            shizukuEnv = env,
            appContextProvider = { context }
        )

        val res = orchestrator.handleType(text = "fakira", targetInputName = "search bar", submit = true)
        assertTrue(res.success)
        assertEquals(true, res.verified)
        // First taps Search button (992,165), then focuses revealed EditText (500,170), types 'fakira', and presses Enter (66)
        assertTrue(env.commands.any { it == "input tap 992 165" })
        assertTrue(env.commands.any { it == "input tap 500 170" })
        assertTrue(env.commands.any { it.contains("input text 'fakira'") })
        assertTrue(env.commands.any { it == "input keyevent 66" })
    }

    @Test
    fun handleTypeChatGptHintInputUsesClipboardPasteForPromptWithPunctuation() = runBlocking {
        val env = SequencedShellEnv(listOf(chatGptComposeXml, chatGptComposeXml))
        val orchestrator = VisualTaskOrchestrator(
            shizukuReady = { true },
            shizukuEnv = env,
            appContextProvider = { context }
        )

        val prompt = "Generate a realistic black cat image (4k)!"
        val res = orchestrator.handleType(text = prompt, targetInputName = "Ask anything", submit = false)
        assertTrue(res.success)
        assertTrue(env.commands.any { it == "input tap 480 2110" })
        val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        assertEquals(prompt, cb.primaryClip?.getItemAt(0)?.text?.toString())
        assertTrue(env.commands.any { it == "input keyevent 279" })
        assertFalse(env.commands.any { it == "input keyevent 66" })

        val parsed = ShizukuScreenDriver.parseUiDumpXml(chatGptComposeXml)
        val inputNode = parsed.firstOrNull { it.resourceId == "composer_input" }
        assertNotNull(inputNode)
        assertEquals("Ask anything", inputNode!!.hint)
        assertTrue(inputNode.isEditable)
    }
}
