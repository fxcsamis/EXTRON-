package com.jarvis.assistant.automation.browser

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.os.ParcelFileDescriptor
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.jarvis.assistant.automation.tools.ArkitakToolCatalog
import com.jarvis.assistant.terminal.LocalHttpServer
import com.jarvis.assistant.vision.UiGroundingEngine
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.regex.Pattern

@RunWith(AndroidJUnit4::class)
class BrowserAutomationInstrumentedTest {

    private lateinit var context: Context
    private lateinit var uiDevice: UiDevice
    private lateinit var webRoot: File
    private var serverPort: Int = -1

    @Before
    fun setUp() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        context = ApplicationProvider.getApplicationContext()
        uiDevice = UiDevice.getInstance(instrumentation)
        // Ensure interactive windows are exposed through UiAutomation on API 34+
        runCatching {
            val uiAuto = instrumentation.uiAutomation
            val info = uiAuto.serviceInfo
            if (info != null &&
                (info.flags and AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS) == 0
            ) {
                info.flags = info.flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                uiAuto.serviceInfo = info
            }
        }
        runCatching { uiDevice.wakeUp() }
        runShell("wm dismiss-keyguard")
        clearColdBootSystemDialogsIfAny()
        runCatching { uiDevice.pressHome() }
        runCatching { uiDevice.waitForIdle(2_000L) }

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
        runCatching { uiDevice.pressHome() }
        if (serverPort > 0) {
            LocalHttpServer.stop(serverPort)
        }
        webRoot.deleteRecursively()
    }

    private fun runShell(cmd: String): String = runCatching {
        val pfd: ParcelFileDescriptor = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(cmd)
        BufferedReader(InputStreamReader(ParcelFileDescriptor.AutoCloseInputStream(pfd))).use { reader ->
            reader.readText()
        }
    }.getOrDefault("")

    private fun clearColdBootSystemDialogsIfAny() {
        try {
            runShell("am broadcast -a android.intent.action.CLOSE_SYSTEM_DIALOGS")
            val btnPattern = Pattern.compile("^(wait|close app|ok|got it|dismiss)$", Pattern.CASE_INSENSITIVE)
            repeat(3) {
                val dismissBtn = uiDevice.findObject(By.pkg("android").text(btnPattern))
                    ?: uiDevice.findObject(By.pkg("com.android.systemui").text(btnPattern))
                    ?: uiDevice.findObject(By.text(btnPattern))
                if (dismissBtn != null) {
                    Log.w(TAG, "Dismissing system dialog button='${dismissBtn.text}'")
                    dismissBtn.click()
                    runShell("am broadcast -a android.intent.action.CLOSE_SYSTEM_DIALOGS")
                    Thread.sleep(400L)
                } else {
                    return
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "clearColdBootSystemDialogsIfAny skipped: ${t.message}")
        }
    }

    private fun collectNodeTexts(root: AccessibilityNodeInfo?, out: MutableList<String>, limit: Int = 8) {
        if (root == null || out.size >= limit) return
        val txt = root.text?.toString()?.trim().orEmpty()
        if (txt.isNotBlank() && txt !in out) out += txt.take(60)
        val desc = root.contentDescription?.toString()?.trim().orEmpty()
        if (desc.isNotBlank() && desc !in out && out.size < limit) out += desc.take(60)
        for (i in 0 until root.childCount) {
            if (out.size >= limit) break
            collectNodeTexts(root.getChild(i), out, limit)
        }
    }

    private fun findBrowserRoot(expectedPackage: String): AccessibilityNodeInfo? {
        val uiAuto = InstrumentationRegistry.getInstrumentation().uiAutomation
        val windows = runCatching { uiAuto.windows }.getOrDefault(emptyList())
        val appWindowRoot = windows
            .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            .sortedByDescending { it.isActive }
            .firstNotNullOfOrNull { window ->
                val root = runCatching { window.root }.getOrNull()
                if (root?.packageName?.toString() == expectedPackage) root else null
            }
        if (appWindowRoot != null) return appWindowRoot

        val activeRoot = runCatching { uiAuto.rootInActiveWindow }.getOrNull()
        if (activeRoot?.packageName?.toString() == expectedPackage) return activeRoot

        return null
    }

    private fun describeVisibleWindows(): String {
        val uiAuto = InstrumentationRegistry.getInstrumentation().uiAutomation
        val windows = runCatching { uiAuto.windows }.getOrDefault(emptyList())
        val activePkg = runCatching { uiAuto.rootInActiveWindow?.packageName?.toString() }.getOrNull()
        val devicePkg = runCatching { uiDevice.currentPackageName }.getOrNull()
        val windowList = windows.joinToString("; ") { w ->
            val root = runCatching { w.root }.getOrNull()
            val pkg = root?.packageName?.toString()
            val snippet = if (w.isActive && pkg == "android") {
                val texts = mutableListOf<String>()
                collectNodeTexts(root, texts)
                if (texts.isNotEmpty()) ",texts=${texts.joinToString("|")}" else ""
            } else {
                ""
            }
            "type=${w.type},active=${w.isActive},pkg=$pkg$snippet"
        }
        return "devicePkg=$devicePkg, activeRootPkg=$activePkg, windows=[$windowList]"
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

        val browserPkg = resolution.packageName
        if (browserPkg != null) {
            assertTrue("Expected localUrl to launch in $browserPkg", result.launched)
            assertTrue(result.success)
            assertEquals(localUrl, result.normalizedUrl)
            assertEquals(1, launchedIntents.size)
            assertEquals(Intent.ACTION_VIEW, launchedIntents.single().action)
            assertEquals(localUrl, launchedIntents.single().dataString)

            // Wait up to 20s for cold-start browser / WebView window to settle on CI emulator,
            // clearing any cold-boot ANR/system modal dialogs if they block window focus.
            uiDevice.wait(Until.hasObject(By.pkg(browserPkg)), 10_000L)
            var browserRoot = findBrowserRoot(browserPkg)
            val deadlineMs = System.currentTimeMillis() + 10_000L
            while (browserRoot == null && uiDevice.currentPackageName != browserPkg && System.currentTimeMillis() < deadlineMs) {
                if (uiDevice.currentPackageName == "android") {
                    clearColdBootSystemDialogsIfAny()
                }
                Thread.sleep(250L)
                browserRoot = findBrowserRoot(browserPkg)
            }

            val foregroundMatched = uiDevice.currentPackageName == browserPkg
            assertTrue(
                "Expected browser window for $browserPkg after launching ($localUrl), state=${describeVisibleWindows()}",
                browserRoot != null || foregroundMatched
            )

            // When UiAutomation exposes the live browser tree, exercise the real grounding & extraction pipeline
            if (browserRoot != null) {
                val grounding = UiGroundingEngine()
                // Give Chromium WebView a brief window to populate rendered text/form nodes if available
                var elements = emptyList<com.jarvis.assistant.vision.UiElementInfo>()
                val contentDeadlineMs = System.currentTimeMillis() + 3_000L
                while (System.currentTimeMillis() < contentDeadlineMs) {
                    val freshRoot = findBrowserRoot(browserPkg) ?: browserRoot
                    UiGroundingEngine.invalidateScanCache()
                    elements = grounding.scanScreen(freshRoot)
                    val hasPageText = elements.any { el ->
                        val label = el.primaryLabel
                        label.contains("ARKITAK", ignoreCase = true) ||
                            label.contains("Save Note", ignoreCase = true) ||
                            label.contains("Operator Note", ignoreCase = true)
                    }
                    if (hasPageText) break
                    Thread.sleep(250L)
                }

                val activeRoot = findBrowserRoot(browserPkg) ?: browserRoot
                assertTrue(
                    "Expected at least one accessible UI node inside $browserPkg",
                    elements.isNotEmpty()
                )

                val extracted = BrowserAutomationEngine.browseAndExtract(
                    context = context,
                    rawUrl = localUrl,
                    goal = "Extract summary paragraph and check Operator Note form",
                    launcher = { true },
                    accessibilityRootProvider = { findBrowserRoot(browserPkg) ?: activeRoot },
                    uiWaiter = { _ ->
                        val rootNow = findBrowserRoot(browserPkg) ?: activeRoot
                        UiGroundingEngine.invalidateScanCache()
                        rootNow to grounding.scanScreen(rootNow)
                    }
                )
                assertFalse(extracted.cdpSupported)
                assertTrue(extracted.accessibilityAvailable)
                assertNotNull(extracted.snapshot)
                assertEquals(browserPkg, extracted.snapshot?.foregroundPackage)
            }
        } else {
            // Minimal AOSP emulator without any browser still reports honestly instead of faking
            assertFalse(result.launched)
            assertTrue(result.message.contains("No web browser", ignoreCase = true))
        }
    }

    companion object {
        private const val TAG = "BrowserAutomationTest"
    }
}
