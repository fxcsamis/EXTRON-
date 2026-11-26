package com.jarvis.assistant.automation.browser

import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.jarvis.assistant.automation.tools.ArkitakToolCatalog
import com.jarvis.assistant.terminal.LocalHttpServer
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

@RunWith(AndroidJUnit4::class)
class BrowserAutomationInstrumentedTest {

    private lateinit var context: Context
    private lateinit var webRoot: File
    private var serverPort: Int = -1

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        webRoot = File(context.cacheDir, "arkitak_browser_test_root").apply {
            deleteRecursively()
            mkdirs()
        }
        context.assets.open("arkitak_browser_test.html").use { input ->
            File(webRoot, "index.html").outputStream().use { out ->
                input.copyTo(out)
            }
        }
        serverPort = LocalHttpServer.start(webRoot, preferredPort = 18080)
    }

    @After
    fun tearDown() {
        if (serverPort > 0) {
            LocalHttpServer.stop(serverPort)
        }
        webRoot.deleteRecursively()
    }

    @Test
    fun localAssetServerServesTestPageAndBrowseAndExtractReusesBrowserPipeline() = runBlocking {
        // 1. Verify browse_and_extract is compiled into ArkitakToolCatalog
        val decl = ArkitakToolCatalog.allDeclarations().firstOrNull {
            it.optString("name") == "browse_and_extract"
        }
        assertNotNull(decl)

        // 2. Verify real LocalHttpServer on 127.0.0.1 serves bundled arkitak_browser_test.html
        val localUrl = "http://127.0.0.1:$serverPort/index.html"
        val conn = (URL(localUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 5_000
            readTimeout = 5_000
            requestMethod = "GET"
        }
        assertEquals(200, conn.responseCode)
        val html = conn.inputStream.bufferedReader().readText()
        conn.disconnect()
        assertTrue(html.contains("ARKITAK-BROWSER-EXTRACT-OK"))
        assertTrue(html.contains("Save Note"))

        // 3. Reject unsafe URL schemes through BrowserAutomationEngine
        val blocked = BrowserAutomationEngine.browseAndExtract(
            context = context,
            rawUrl = "javascript:alert(1)",
            goal = "test injection"
        )
        assertFalse(blocked.success)
        assertFalse(blocked.launched)
        assertFalse(blocked.cdpSupported)

        // 4. Exercise real browser resolution & Intent launch against the local HTTP URL
        val resolution = BrowserAutomationEngine.resolveBrowserTarget(context, localUrl)
        val launchedIntents = mutableListOf<Intent>()
        val result = BrowserAutomationEngine.browseAndExtract(
            context = context,
            rawUrl = localUrl,
            goal = "Extract summary paragraph and check Operator Note form",
            launcher = { intent ->
                launchedIntents += intent
                if (resolution.packageName != null) {
                    runCatching {
                        context.startActivity(intent)
                        true
                    }.getOrDefault(false)
                } else {
                    false
                }
            }
        )

        // Direct CDP is NEVER faked on stock Android
        assertFalse(result.cdpSupported)

        if (resolution.packageName != null) {
            assertTrue("Expected localUrl to launch in ${resolution.packageName}", result.launched)
            assertTrue(result.success)
            assertEquals(localUrl, result.normalizedUrl)
            assertEquals(1, launchedIntents.size)
            assertEquals(Intent.ACTION_VIEW, launchedIntents.single().action)
            assertEquals(localUrl, launchedIntents.single().dataString)

            // Inspect emulator foreground via UiAutomation to prove the browser intent took effect without crashing
            val uiAuto = InstrumentationRegistry.getInstrumentation().uiAutomation
            var uiAutoRoot = uiAuto.rootInActiveWindow
            var attempts = 0
            while (uiAutoRoot == null && attempts < 10) {
                Thread.sleep(200L)
                uiAutoRoot = uiAuto.rootInActiveWindow
                attempts++
            }
            assertNotNull("Expected valid UI window after launching browser", uiAutoRoot)
        } else {
            // Minimal AOSP emulator without any browser still reports honestly instead of faking
            assertFalse(result.launched)
            assertTrue(result.message.contains("No web browser", ignoreCase = true))
        }
    }
}
