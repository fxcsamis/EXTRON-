package com.jarvis.assistant.shizuku

import android.content.ClipboardManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.jarvis.assistant.shizuku.tools.ShellEnv
import com.jarvis.assistant.shizuku.tools.ShizukuScreenDriver
import com.jarvis.assistant.shizuku.tools.ShizukuShellSupport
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
class ShizukuScreenDriverAndSocialFallbackTest {

    private lateinit var context: Context

    private val sampleHierarchyXml = """
        <?xml version='1.0' encoding='UTF-8' standalone='yes' ?>
        <hierarchy rotation="0">
          <node index="0" text="" resource-id="" class="android.widget.FrameLayout" package="com.facebook.katana" content-desc="" clickable="false" scrollable="false" focused="false" bounds="[0,0][1080,2400]">
            <node index="0" text="" resource-id="com.facebook.katana:id/story_btn" class="android.widget.Button" package="com.facebook.katana" content-desc="Create story" clickable="true" scrollable="false" focused="false" bounds="[40,300][280,500]" />
            <node index="1" text="" resource-id="com.facebook.katana:id/caption_input" class="android.widget.EditText" package="com.facebook.katana" content-desc="Type something..." clickable="true" scrollable="false" focused="false" bounds="[100,900][980,1050]" />
            <node index="2" text="Share" resource-id="com.facebook.katana:id/share_btn" class="android.widget.Button" package="com.facebook.katana" content-desc="Share to story" clickable="true" scrollable="false" focused="false" bounds="[700,2100][1020,2240]" />
          </node>
        </hierarchy>
    """.trimIndent()

    private class RecordingEnv(private val dumpXml: String) : ShellEnv {
        val commands = mutableListOf<String>()
        override fun isReady(): Boolean = true
        override fun uid(): Int = 2000
        override fun sdkInt(): Int = 34
        override fun exec(command: String, timeoutMs: Long): ShizukuManager.Result {
            commands.add(command)
            return when {
                command.startsWith("uiautomator dump") -> ShizukuManager.Result(true, 0, dumpXml)
                else -> ShizukuManager.Result(true, 0, "ok")
            }
        }
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    @Test
    fun parseUiDumpXmlAndFindAndTapLocatesExactCenterCoordinates() {
        val nodes = ShizukuScreenDriver.parseUiDumpXml(sampleHierarchyXml)
        assertTrue(nodes.size >= 4)

        val share = ShizukuScreenDriver.findTarget(nodes, "Share")
        assertNotNull(share)
        assertEquals(860, share!!.bounds.centerX())
        assertEquals(2170, share.bounds.centerY())

        val env = RecordingEnv(sampleHierarchyXml)
        val res = ShizukuScreenDriver.findAndTap(env, "Create story")
        assertTrue(res.optBoolean("success", false))
        assertEquals(160, res.optInt("x"))
        assertEquals(400, res.optInt("y"))
        assertTrue(env.commands.any { it == "input tap 160 400" })
    }

    @Test
    fun typeTextUsesShellInputForAsciiAndClipboardPasteForUnicode() = runBlocking {
        val env = RecordingEnv(sampleHierarchyXml)

        val asciiRes = ShizukuScreenDriver.typeText(context, env, "Hello ARKITAK", targetInputName = "Type something", submit = true)
        assertTrue(asciiRes.optBoolean("success", false))
        assertTrue(env.commands.any { it.contains("input text 'Hello%sARKITAK'") })
        assertTrue(env.commands.any { it == "input keyevent 66" })

        env.commands.clear()
        val banglaText = "শুভ সকাল কিং!"
        val uniRes = ShizukuScreenDriver.typeText(context, env, banglaText, targetInputName = null, submit = false)
        assertTrue(uniRes.optBoolean("success", false))
        val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        assertEquals(banglaText, cb.primaryClip?.getItemAt(0)?.text?.toString())
        assertTrue(env.commands.any { it == "input keyevent 279" })
    }

    @Test
    fun scrollPressKeyAndShellQuotingBehaveCleanly() {
        val env = RecordingEnv(sampleHierarchyXml)

        val scrollRes = ShizukuScreenDriver.scroll(env, "down", "medium")
        assertTrue(scrollRes.optBoolean("success", false))
        assertTrue(env.commands.last().startsWith("input swipe "))

        val invalidScroll = ShizukuScreenDriver.scroll(env, "diagonal")
        assertFalse(invalidScroll.optBoolean("success", true))

        assertTrue(ShizukuScreenDriver.pressKey(env, "quick_settings").optBoolean("success", false))
        assertEquals("cmd statusbar expand-settings", env.commands.last())

        assertTrue(ShizukuScreenDriver.pressKey(env, "sleep").optBoolean("success", false))
        assertEquals("input keyevent 223", env.commands.last())

        assertEquals("'a'\\''b'", ShizukuShellSupport.q("a'b"))
    }
}
