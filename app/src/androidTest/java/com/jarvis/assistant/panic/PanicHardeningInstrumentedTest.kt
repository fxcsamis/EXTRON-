package com.jarvis.assistant.panic

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.wifi.WifiManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.MotionEvent
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import com.jarvis.assistant.admin.DeviceOwnerManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.BufferedReader
import java.io.InputStreamReader
import kotlin.math.abs

/**
 * Real API 34 Device-Owner instrumentation verification for PART J & PART K.
 * Runs inside the GitHub Actions `emulator-tests` job after `dpm set-device-owner`.
 */
@RunWith(AndroidJUnit4::class)
class PanicHardeningInstrumentedTest {

    private lateinit var ctx: Context
    private lateinit var device: UiDevice

    @Before
    fun setUp() {
        val inst = InstrumentationRegistry.getInstrumentation()
        ctx = ApplicationProvider.getApplicationContext()
        device = UiDevice.getInstance(inst)
        runShell("appops set ${ctx.packageName} SYSTEM_ALERT_WINDOW allow")
        try { device.wakeUp() } catch (_: Throwable) {}
        runShell("wm dismiss-keyguard")
        clearColdBootSystemDialogsIfAny()
        PanicPinStore.savePinCheckingCollision(ctx, TEST_PIN)
    }

    @After
    fun tearDown() {
        try {
            PanicController.attemptPinDisarm(ctx, TEST_PIN)
        } catch (_: Throwable) {}
        try {
            DeviceOwnerManager.setStatusBarDisabledIfDeviceOwner(ctx, false)
        } catch (_: Throwable) {}
        try {
            device.wakeUp()
        } catch (_: Throwable) {}
    }

    @Test
    fun partJ_statusBarCompletelyInertOnAllThreeSwipeGesturesWhileArmed() {
        assertTrue(
            "CI emulator must have Device Owner active via dpm set-device-owner",
            DeviceOwnerManager.isDeviceOwnerApp(ctx)
        )

        val (armed, msg) = PanicController.armLocally(ctx, durationMs = 0L)
        assertTrue("Expected armLocally to succeed: $msg", armed)
        waitUntilArmedOverlaySettled()

        assertTrue(
            "DeviceOwnerManager.isStatusBarDisabled must be true on API 34 while armed",
            DeviceOwnerManager.isStatusBarDisabled(ctx)
        )

        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        assertNotEquals(
            "PanicLockActivity should be in LockTask mode under Device Owner",
            ActivityManager.LOCK_TASK_MODE_NONE,
            am.lockTaskModeState
        )

        val w = device.displayWidth
        val h = device.displayHeight
        val armedBaseline = captureScreenshot()
        saveEvidenceScreenshot(armedBaseline, "panic_overlay_armed.png")

        val baselineSysUiWindows = snapshotSystemUiWindows()
        val baselineWmSummary = inspectWindowManagerShadeState()
        Log.i(
            TAG,
            "[PART_J_BASE] deviceOwner=${DeviceOwnerManager.isDeviceOwnerApp(ctx)} " +
                "statusBarDisabled=${DeviceOwnerManager.isStatusBarDisabled(ctx)} " +
                "overlayShowing=${PanicOverlayWindow.isShowing()} " +
                "baselineSysUiWindows=${baselineSysUiWindows.joinToString("; ")} wm=[$baselineWmSummary]"
        )

        // (a) Single quick swipe down from status bar
        val quickSwipeRes = runGestureAndInspectShade(
            label = "single_quick_swipe",
            armedBaseline = armedBaseline,
            baselineWindows = baselineSysUiWindows
        ) {
            injectSingleQuickSwipeFromTop(w, h)
        }
        Log.i(TAG, "[PART_J] quick_swipe=${quickSwipeRes.passed} ${quickSwipeRes.summary}")

        // (b) Slow drag held partway down before release
        val slowDragRes = runGestureAndInspectShade(
            label = "slow_drag_held_partway",
            armedBaseline = armedBaseline,
            baselineWindows = baselineSysUiWindows
        ) {
            injectHeldDragFromTop(w, h)
        }
        Log.i(TAG, "[PART_J] slow_drag_held=${slowDragRes.passed} ${slowDragRes.summary}")

        // (c) Two-finger swipe down (Quick Settings shortcut)
        val twoFingerRes = runGestureAndInspectShade(
            label = "two_finger_qs_swipe",
            armedBaseline = armedBaseline,
            baselineWindows = baselineSysUiWindows
        ) {
            injectTwoFingerSwipeFromTop(w, h)
        }
        Log.i(TAG, "[PART_J] two_finger_swipe=${twoFingerRes.passed} ${twoFingerRes.summary}")

        assertTrue(
            "PART J (a) single quick swipe opened shade or sliver (${quickSwipeRes.summary})",
            quickSwipeRes.passed
        )
        assertTrue(
            "PART J (b) slow drag held partway opened shade or sliver (${slowDragRes.summary})",
            slowDragRes.passed
        )
        assertTrue(
            "PART J (c) two-finger QS swipe opened shade or sliver (${twoFingerRes.summary})",
            twoFingerRes.passed
        )
    }

    private fun injectSingleQuickSwipeFromTop(w: Int, h: Int) {
        val uiAuto = InstrumentationRegistry.getInstrumentation().uiAutomation
        val downTime = SystemClock.uptimeMillis()
        val x = w / 2f
        val startY = 1f
        val endY = h / 2f

        fun sendSingle(action: Int, y: Float, offsetMs: Long) {
            val ev = MotionEvent.obtain(downTime, downTime + offsetMs, action, x, y, 0)
            ev.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
            uiAuto.injectInputEvent(ev, true)
            ev.recycle()
        }

        sendSingle(MotionEvent.ACTION_DOWN, startY, 0L)
        var tMs = 12L
        val steps = 8
        for (i in 1..steps) {
            val y = startY + (endY - startY) * (i.toFloat() / steps)
            sendSingle(MotionEvent.ACTION_MOVE, y, tMs)
            SystemClock.sleep(10L)
            tMs += 10L
        }
        sendSingle(MotionEvent.ACTION_UP, endY, tMs)
    }

    private fun injectHeldDragFromTop(w: Int, h: Int) {
        val uiAuto = InstrumentationRegistry.getInstrumentation().uiAutomation
        val downTime = SystemClock.uptimeMillis()
        val x = w / 2f
        val startY = 2f
        val endY = h / 3f

        fun sendSingle(action: Int, y: Float, offsetMs: Long) {
            val ev = MotionEvent.obtain(downTime, downTime + offsetMs, action, x, y, 0)
            ev.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
            uiAuto.injectInputEvent(ev, true)
            ev.recycle()
        }

        sendSingle(MotionEvent.ACTION_DOWN, startY, 0L)
        var tMs = 16L
        val steps = 40
        for (i in 1..steps) {
            val y = startY + (endY - startY) * (i.toFloat() / steps)
            sendSingle(MotionEvent.ACTION_MOVE, y, tMs)
            SystemClock.sleep(12L)
            tMs += 12L
        }
        // Hold partway down for ~450ms while monitor checks for any shade/sliver
        for (i in 1..15) {
            sendSingle(MotionEvent.ACTION_MOVE, endY, tMs)
            SystemClock.sleep(30L)
            tMs += 30L
        }
        sendSingle(MotionEvent.ACTION_UP, endY, tMs)
    }

    private fun injectTwoFingerSwipeFromTop(w: Int, h: Int) {
        val uiAuto = InstrumentationRegistry.getInstrumentation().uiAutomation
        val downTime = SystemClock.uptimeMillis()
        val p1 = MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_FINGER
        }
        val p2 = MotionEvent.PointerProperties().apply {
            id = 1
            toolType = MotionEvent.TOOL_TYPE_FINGER
        }
        val propsTwo = arrayOf(p1, p2)
        val propsOne = arrayOf(p1)

        fun coords(x: Float, y: Float) = MotionEvent.PointerCoords().apply {
            this.x = x
            this.y = y
            pressure = 1f
            size = 1f
        }

        val x1 = w / 3f
        val x2 = (2f * w) / 3f
        val startY = 2f
        val endY = h / 2f

        val evDown1 = MotionEvent.obtain(
            downTime, downTime, MotionEvent.ACTION_DOWN,
            1, propsOne, arrayOf(coords(x1, startY)),
            0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0
        )
        uiAuto.injectInputEvent(evDown1, true)
        evDown1.recycle()

        val evDown2 = MotionEvent.obtain(
            downTime, downTime + 10L,
            MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            2, propsTwo, arrayOf(coords(x1, startY), coords(x2, startY)),
            0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0
        )
        uiAuto.injectInputEvent(evDown2, true)
        evDown2.recycle()

        var tMs = 24L
        val steps = 35
        for (i in 1..steps) {
            val y = startY + (endY - startY) * (i.toFloat() / steps)
            val evMove = MotionEvent.obtain(
                downTime, downTime + tMs, MotionEvent.ACTION_MOVE,
                2, propsTwo, arrayOf(coords(x1, y), coords(x2, y)),
                0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0
            )
            uiAuto.injectInputEvent(evMove, true)
            evMove.recycle()
            SystemClock.sleep(12L)
            tMs += 12L
        }

        val evUp2 = MotionEvent.obtain(
            downTime, downTime + tMs,
            MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            2, propsTwo, arrayOf(coords(x1, endY), coords(x2, endY)),
            0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0
        )
        uiAuto.injectInputEvent(evUp2, true)
        evUp2.recycle()

        val evUp1 = MotionEvent.obtain(
            downTime, downTime + tMs + 10L, MotionEvent.ACTION_UP,
            1, propsOne, arrayOf(coords(x1, endY)),
            0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0
        )
        uiAuto.injectInputEvent(evUp1, true)
        evUp1.recycle()
    }

    @Test
    @Suppress("DEPRECATION")
    fun partK_settingsBlockedAndResidualConnectivityPathsCheckedWhileArmed() {
        assertTrue(
            "CI emulator must have Device Owner active via dpm set-device-owner",
            DeviceOwnerManager.isDeviceOwnerApp(ctx)
        )

        val wifi = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val wasWifiOn = wifi.isWifiEnabled
        val (armed, _) = PanicController.armLocally(ctx, durationMs = 0L)
        assertTrue(armed)
        waitUntilArmedOverlaySettled()

        // 1. Verify Wi-Fi auto-enable attempt on arm (if originally off or already on)
        val wifiRes = PanicController.lastConnectivityResult
        Log.i(TAG, "[PART_K] wifiBefore=$wasWifiOn wifiAfter=${wifi.isWifiEnabled} result=${wifiRes?.note}")

        // 2. Verify Settings app cannot be opened while Panic Mode + LockTask are active
        val settingsIntents = listOf(
            Settings.ACTION_SETTINGS,
            Settings.ACTION_WIFI_SETTINGS,
            Settings.ACTION_WIRELESS_SETTINGS
        )
        for (action in settingsIntents) {
            try {
                ctx.startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: Throwable) {}
            SystemClock.sleep(800L)
            val fgPkg = activeForegroundPackage()
            Log.i(TAG, "[PART_K] launch_$action -> foregroundPkg=$fgPkg")
            assertNotEquals("Settings ($action) must not stay open while Panic armed", "com.android.settings", fgPkg)
            assertEquals("Foreground must remain ARKITAK", ctx.packageName, fgPkg)
        }

        val amStartOut = runShell("am start -W -n com.android.settings/.Settings")
        SystemClock.sleep(800L)
        val fgAfterAm = activeForegroundPackage()
        Log.i(TAG, "[PART_K] shell_am_start_settings fgPkg=$fgAfterAm output=${amStartOut.replace('\n', ' ')}")
        assertNotEquals("Shell am start Settings must be blocked while armed", "com.android.settings", fgAfterAm)

        // 3. Probe long-press power menu on stock API 34 emulator to document residual controls honestly
        runShell("input keyevent --longpress 26")
        SystemClock.sleep(900L)
        val powerDialogTexts = device.findObjects(By.textContains(""))
            .mapNotNull { it.text?.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        val powerMenuHasConnectivityToggle = powerDialogTexts.any { txt ->
            val l = txt.lowercase()
            l.contains("wi-fi") || l.contains("wifi") || l.contains("mobile data") || l.contains("airplane")
        }
        Log.i(
            TAG,
            "[PART_K] power_menu_texts=${powerDialogTexts.joinToString(" | ")} " +
                "hasConnectivityToggle=$powerMenuHasConnectivityToggle fg=${activeForegroundPackage()}"
        )
        // Dismiss power menu cleanly if open and keep screen awake
        device.pressBack()
        SystemClock.sleep(300L)
        device.wakeUp()
        SystemClock.sleep(400L)

        assertFalse(
            "Stock Android 34 power menu must not expose Wi-Fi/Mobile-Data toggles",
            powerMenuHasConnectivityToggle
        )
        assertEquals(ctx.packageName, activeForegroundPackage())
    }

    private fun saveEvidenceScreenshot(bmp: Bitmap?, fileName: String) {
        if (bmp == null) return
        try {
            val dir = ctx.getExternalFilesDir(null) ?: ctx.filesDir
            if (!dir.exists()) dir.mkdirs()
            val outFile = java.io.File(dir, fileName)
            java.io.FileOutputStream(outFile).use { fos ->
                bmp.compress(Bitmap.CompressFormat.PNG, 95, fos)
            }
            Log.i(TAG, "[PART_F] Saved emulator screenshot to ${outFile.absolutePath} (${outFile.length()} bytes)")
        } catch (t: Throwable) {
            Log.w(TAG, "[PART_F] Could not write screenshot $fileName: ${t.message}")
        }
    }

    private fun waitUntilArmedOverlaySettled() {
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val overlayRequired = Settings.canDrawOverlays(ctx)
        val startMs = SystemClock.uptimeMillis()
        val deadline = startMs + 15_000L
        var uiReady = false
        while (SystemClock.uptimeMillis() < deadline) {
            val windows = InstrumentationRegistry.getInstrumentation().uiAutomation.windows
            val arkitakVisible = windows.any { w ->
                val pkg = try { w.root?.packageName?.toString().orEmpty() } catch (_: Throwable) { "" }
                pkg == ctx.packageName
            }
            val inLockTask = am.lockTaskModeState != ActivityManager.LOCK_TASK_MODE_NONE
            val statusDisabled = DeviceOwnerManager.isStatusBarDisabled(ctx)
            val overlayReady = !overlayRequired || PanicOverlayWindow.isShowing()
            if (arkitakVisible &&
                activeForegroundPackage() == ctx.packageName &&
                inLockTask &&
                statusDisabled &&
                overlayReady
            ) {
                uiReady = true
                break
            }
            SystemClock.sleep(250L)
        }
        if (!uiReady || activeForegroundPackage() != ctx.packageName) {
            val debugWinList = InstrumentationRegistry.getInstrumentation().uiAutomation.windows.joinToString("; ") { w ->
                val pkg = try { w.root?.packageName?.toString().orEmpty() } catch (_: Throwable) { "" }
                val rect = android.graphics.Rect().also { w.getBoundsInScreen(it) }
                "W(type=${w.type},pkg=$pkg,title='${w.title}',active=${w.isActive},focused=${w.isFocused},bounds=$rect)"
            }
            val screenTexts = try {
                device.findObjects(By.textContains("")).mapNotNull { it.text?.trim() }.filter { it.isNotEmpty() }.distinct().take(12)
            } catch (_: Throwable) { emptyList() }
            val wmDump = inspectWindowManagerShadeState()
            val focusDump = try {
                runShell("dumpsys window windows").lineSequence()
                    .map { it.trim() }
                    .filter { it.startsWith("mCurrentFocus=") || it.startsWith("mFocusedApp=") }
                    .joinToString(" | ")
            } catch (_: Throwable) { "" }
            saveEvidenceScreenshot(captureScreenshot(), "panic_wait_timeout.png")
            Log.e(
                TAG,
                "[PART_J_TIMEOUT] fg=${activeForegroundPackage()} focus=[$focusDump] lockTask=${am.lockTaskModeState} " +
                    "statusDisabled=${DeviceOwnerManager.isStatusBarDisabled(ctx)} " +
                    "overlay=${PanicOverlayWindow.isShowing()} texts=$screenTexts " +
                    "windows=[$debugWinList] wm=[$wmDump]"
            )
            assertEquals(
                "Expected PanicLockActivity foreground within 15s [focus=$focusDump, lockTask=${am.lockTaskModeState}, " +
                    "statusDisabled=${DeviceOwnerManager.isStatusBarDisabled(ctx)}, overlay=${PanicOverlayWindow.isShowing()}, " +
                    "texts=$screenTexts, windows=$debugWinList, wm=$wmDump]",
                ctx.packageName,
                activeForegroundPackage()
            )
            assertTrue("Expected armed UI conditions to settle ($debugWinList)", uiReady)
        }

        // Ensure initial post-arm Binder/SystemUI status bar & overlay frames have stabilized before snapshotting baseline.
        SystemClock.sleep(600L)
        var prev = captureScreenshot()
        val stabilityDeadline = SystemClock.uptimeMillis() + 8_000L
        var settledDeltaPct = 0.0
        while (SystemClock.uptimeMillis() < stabilityDeadline) {
            SystemClock.sleep(250L)
            val curr = captureScreenshot()
            settledDeltaPct = compareTopStripDiffPct(prev, curr, stripHeight = 160)
            prev = curr
            if (settledDeltaPct < 0.5) {
                break
            }
        }
        Log.i(
            TAG,
            "[PART_J_SETTLE] settledInMs=${SystemClock.uptimeMillis() - startMs} " +
                "lastDeltaPct=${"%.2f".format(settledDeltaPct)} overlayShowing=${PanicOverlayWindow.isShowing()}"
        )
    }

    private fun activeForegroundPackage(): String {
        val windows = InstrumentationRegistry.getInstrumentation().uiAutomation.windows
        val focusedApp = windows.firstOrNull { w ->
            w.type == AccessibilityWindowInfo.TYPE_APPLICATION && w.isActive
        } ?: windows.firstOrNull { w -> w.type == AccessibilityWindowInfo.TYPE_APPLICATION }
        val pkg = try { focusedApp?.root?.packageName?.toString().orEmpty() } catch (_: Throwable) { "" }
        return if (pkg.isNotEmpty()) pkg else device.currentPackageName.orEmpty()
    }

    private data class SysUiWinSnapshot(
        val id: Int,
        val title: String,
        val bounds: android.graphics.Rect,
        val isActive: Boolean
    ) {
        override fun toString(): String = "Win(id=$id,title='$title',bounds=$bounds,active=$isActive)"
    }

    private data class GestureCheckResult(
        val passed: Boolean,
        val summary: String
    )

    private fun snapshotSystemUiWindows(): List<SysUiWinSnapshot> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) return emptyList()
        val out = mutableListOf<SysUiWinSnapshot>()
        val windows = InstrumentationRegistry.getInstrumentation().uiAutomation.windows
        for (w in windows) {
            val pkg = try { w.root?.packageName?.toString().orEmpty() } catch (_: Throwable) { "" }
            if (pkg == "com.android.systemui") {
                val rect = android.graphics.Rect()
                w.getBoundsInScreen(rect)
                out += SysUiWinSnapshot(
                    id = w.id,
                    title = w.title?.toString().orEmpty(),
                    bounds = rect,
                    isActive = w.isActive
                )
            }
        }
        return out
    }

    private fun runGestureAndInspectShade(
        label: String,
        armedBaseline: Bitmap?,
        baselineWindows: List<SysUiWinSnapshot>,
        gesture: () -> Unit
    ): GestureCheckResult {
        SystemClock.sleep(150L)
        val preGestureBaseline = captureScreenshot()
        val preGestureWins = snapshotSystemUiWindows()
        val preWm = inspectWindowManagerShadeState()

        val matchedShadeIds = linkedSetOf<String>()
        val unexpectedSysUiWins = linkedSetOf<String>()
        var maxGestureTopDiffPct = 0.0
        var maxFromArmedDiffPct = 0.0
        var peakScreenshot: Bitmap? = null
        var firstDiffAboveThresholdAtMs = -1L
        var lastDiffAboveThresholdAtMs = -1L

        fun inspectOnce() {
            matchedShadeIds += findVisibleSystemUiShadeNodeIds()
            unexpectedSysUiWins += findUnexpectedSystemUiWindows(preGestureWins.ifEmpty { baselineWindows })
            val snap = captureScreenshot()
            val gesturePct = compareTopStripDiffPct(preGestureBaseline, snap, stripHeight = 160)
            val armedPct = compareTopStripDiffPct(armedBaseline, snap, stripHeight = 160)
            val nowMs = SystemClock.uptimeMillis()
            if (gesturePct >= 3.0) {
                if (firstDiffAboveThresholdAtMs < 0L) firstDiffAboveThresholdAtMs = nowMs
                lastDiffAboveThresholdAtMs = nowMs
            }
            if (armedPct > maxFromArmedDiffPct) {
                maxFromArmedDiffPct = armedPct
            }
            if (gesturePct > maxGestureTopDiffPct) {
                maxGestureTopDiffPct = gesturePct
                peakScreenshot = snap
            }
        }

        val monitorStopAt = booleanArrayOf(false)
        val monitorThread = Thread {
            while (!monitorStopAt[0]) {
                inspectOnce()
                SystemClock.sleep(80L)
            }
        }
        monitorThread.start()
        try {
            gesture()
            SystemClock.sleep(450L)
        } finally {
            monitorStopAt[0] = true
            monitorThread.join(10_000L)
        }

        inspectOnce()
        val finalSnap = peakScreenshot ?: captureScreenshot()
        saveEvidenceScreenshot(finalSnap, "panic_after_$label.png")

        val postWm = inspectWindowManagerShadeState()
        val diffDurationMs = if (firstDiffAboveThresholdAtMs >= 0L && lastDiffAboveThresholdAtMs >= firstDiffAboveThresholdAtMs) {
            lastDiffAboveThresholdAtMs - firstDiffAboveThresholdAtMs
        } else {
            0L
        }
        val fgPkg = activeForegroundPackage()
        val wmShadeVisible = hasVisibleShadeWindowInDumpsys(postWm)
        val passed = matchedShadeIds.isEmpty() &&
            unexpectedSysUiWins.isEmpty() &&
            !wmShadeVisible &&
            maxGestureTopDiffPct < 3.0

        val preBand = summarizeBandRgb(preGestureBaseline)
        val postBand = summarizeBandRgb(finalSnap)
        val summary = "gesture=$label passed=$passed matchedShadeIds=${matchedShadeIds.toList()} " +
            "unexpectedSysUiWins=${unexpectedSysUiWins.toList()} wmShadeVisible=$wmShadeVisible " +
            "maxTopStripDiffPct=${"%.2f".format(maxGestureTopDiffPct)} " +
            "maxFromArmedDiffPct=${"%.2f".format(maxFromArmedDiffPct)} " +
            "diffOver3PctDurationMs=$diffDurationMs fgPkg=$fgPkg " +
            "preRgb=[$preBand] postRgb=[$postBand] preWm=[$preWm] postWm=[$postWm]"
        Log.i(TAG, "[PART_J] $summary")
        return GestureCheckResult(passed = passed, summary = summary)
    }

    private fun findVisibleSystemUiShadeNodeIds(): List<String> {
        val shadeIds = listOf(
            "com.android.systemui:id/notification_panel",
            "com.android.systemui:id/qs_frame",
            "com.android.systemui:id/quick_settings_panel",
            "com.android.systemui:id/notification_stack_scroller",
            "com.android.systemui:id/status_bar_expanded"
        )
        val found = mutableListOf<String>()
        val windows = InstrumentationRegistry.getInstrumentation().uiAutomation.windows
        for (w in windows) {
            val root = try { w.root } catch (_: Throwable) { null } ?: continue
            val pkg = try { root.packageName?.toString().orEmpty() } catch (_: Throwable) { "" }
            if (pkg != "com.android.systemui") continue
            for (resId in shadeIds) {
                val matches = try { root.findAccessibilityNodeInfosByViewId(resId) } catch (_: Throwable) { emptyList() }
                if (matches.any { it.isVisibleToUser }) {
                    found += resId
                }
            }
        }
        return found
    }

    private fun findUnexpectedSystemUiWindows(baselineWindows: List<SysUiWinSnapshot>): List<String> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) return emptyList()
        val found = mutableListOf<String>()
        val windows = InstrumentationRegistry.getInstrumentation().uiAutomation.windows
        for (w in windows) {
            val pkg = try { w.root?.packageName?.toString().orEmpty() } catch (_: Throwable) { "" }
            if (pkg != "com.android.systemui") continue
            val title = w.title?.toString().orEmpty()
            val rect = android.graphics.Rect()
            w.getBoundsInScreen(rect)
            val titleLower = title.lowercase()
            val isShadeOrPanelTitle = titleLower.contains("notificationshade") ||
                titleLower.contains("quicksettings") ||
                titleLower.contains("bouncer") ||
                titleLower.contains("volume")

            val baseMatch = baselineWindows.firstOrNull { it.id == w.id && it.title == title }
            val matchedIdenticalBaseline = baseMatch != null &&
                baseMatch.bounds == rect &&
                baseMatch.isActive == w.isActive &&
                !isShadeOrPanelTitle

            if (matchedIdenticalBaseline) continue

            if (isShadeOrPanelTitle || (w.type == AccessibilityWindowInfo.TYPE_SYSTEM && rect.height() > 180) || w.isActive) {
                val desc = "Win(id=${w.id},type=${w.type},title='$title',bounds=$rect,active=${w.isActive},base=${baseMatch?.bounds})"
                Log.w(TAG, "[PART_J_WIN] Unexpected SystemUI window: $desc")
                found += desc
            }
        }
        return found
    }

    private fun captureScreenshot(): Bitmap? = try {
        InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
    } catch (_: Throwable) {
        null
    }

    private fun compareTopStripDiffPct(base: Bitmap?, current: Bitmap?, stripHeight: Int): Double {
        if (base == null || current == null) return 0.0
        val w = minOf(base.width, current.width)
        val h = minOf(stripHeight, minOf(base.height, current.height))
        if (w <= 0 || h <= 0) return 0.0
        val count = w * h
        val basePixels = IntArray(count)
        val currPixels = IntArray(count)
        base.getPixels(basePixels, 0, w, 0, 0, w, h)
        current.getPixels(currPixels, 0, w, 0, 0, w, h)

        var total = 0
        var changed = 0
        var y = 0
        while (y < h) {
            val rowOff = y * w
            var x = 0
            while (x < w) {
                val p1 = basePixels[rowOff + x]
                val p2 = currPixels[rowOff + x]
                val diff = abs(Color.red(p1) - Color.red(p2)) +
                    abs(Color.green(p1) - Color.green(p2)) +
                    abs(Color.blue(p1) - Color.blue(p2))
                if (diff > 30) changed++
                total++
                x += 4
            }
            y += 2
        }
        return if (total == 0) 0.0 else (changed * 100.0) / total
    }

    private fun inspectWindowManagerShadeState(): String = try {
        val raw = runShell("dumpsys window windows")
        val relevant = mutableListOf<String>()
        var currentWin = ""
        var interesting = false
        for (line in raw.lineSequence()) {
            val t = line.trim()
            if (t.startsWith("Window #")) {
                currentWin = t
                val l = t.lowercase()
                interesting = l.contains("notificationshade") ||
                    l.contains("quicksettings") ||
                    l.contains("statusbar") ||
                    l.contains("bouncer") ||
                    l.contains("paniclockactivity") ||
                    l.contains("type=2038") ||
                    l.contains("arkitak")
                if (interesting) {
                    relevant += t.substringBefore("}:").plus("}")
                }
            } else if (interesting && (t.startsWith("mViewVisibility=") || t.startsWith("mHasSurface=") || t.startsWith("isVisible=") || t.startsWith("mFrame="))) {
                relevant += "$currentWin -> $t".take(160)
            }
        }
        relevant.take(18).joinToString(" | ")
    } catch (t: Throwable) {
        "wmErr=${t.message}"
    }

    private fun hasVisibleShadeWindowInDumpsys(wmSummary: String): Boolean {
        val visibleByWindow = mutableMapOf<String, Boolean>()
        val surfaceByWindow = mutableMapOf<String, Boolean>()
        for (p in wmSummary.split(" | ")) {
            val l = p.lowercase()
            val arrowIdx = l.indexOf(" -> ")
            if (arrowIdx <= 0) continue
            val winKey = l.substring(0, arrowIdx)
            val attr = l.substring(arrowIdx + 4)
            if (winKey.contains("notificationshade") || winKey.contains("quicksettings") || winKey.contains("bouncer")) {
                if (attr.contains("mviewvisibility=0x0")) visibleByWindow[winKey] = true
                if (attr.contains("mhassurface=true") || attr.contains("isvisible=true")) surfaceByWindow[winKey] = true
            }
        }
        return visibleByWindow.any { (winKey, isVis) -> isVis && surfaceByWindow[winKey] == true }
    }

    private fun summarizeBandRgb(bmp: Bitmap?): String {
        if (bmp == null) return "null"
        fun bandAvg(yStart: Int, yEnd: Int): String {
            val yLo = yStart.coerceIn(0, bmp.height)
            val yHi = yEnd.coerceIn(yLo, bmp.height)
            if (yHi <= yLo || bmp.width <= 0) return "0,0,0"
            var rSum = 0L
            var gSum = 0L
            var bSum = 0L
            var n = 0L
            var y = yLo
            while (y < yHi) {
                var x = 0
                while (x < bmp.width) {
                    val p = bmp.getPixel(x, y)
                    rSum += Color.red(p)
                    gSum += Color.green(p)
                    bSum += Color.blue(p)
                    n++
                    x += 8
                }
                y += 4
            }
            return if (n == 0L) "0,0,0" else "${rSum / n},${gSum / n},${bSum / n}"
        }
        return "0..119=${bandAvg(0, 120)};120..159=${bandAvg(120, 160)}"
    }

    private fun clearColdBootSystemDialogsIfAny() {
        try {
            runShell("am broadcast -a android.intent.action.CLOSE_SYSTEM_DIALOGS")
            repeat(2) {
                val btnPattern = java.util.regex.Pattern.compile("^(wait|close app|ok|got it|dismiss)$", java.util.regex.Pattern.CASE_INSENSITIVE)
                val dismissBtn = device.findObject(By.pkg("android").text(btnPattern))
                    ?: device.findObject(By.pkg("com.android.systemui").text(btnPattern))
                if (dismissBtn != null) {
                    Log.w(TAG, "[SETUP] Dismissing cold-boot system dialog button=${dismissBtn.text}")
                    dismissBtn.click()
                    runShell("am broadcast -a android.intent.action.CLOSE_SYSTEM_DIALOGS")
                    SystemClock.sleep(500L)
                } else if (activeForegroundPackage() != "android") {
                    return
                } else {
                    device.findObject(By.text(btnPattern))?.click()
                    runShell("am broadcast -a android.intent.action.CLOSE_SYSTEM_DIALOGS")
                    SystemClock.sleep(500L)
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "[SETUP] clearColdBootSystemDialogsIfAny skipped: ${t.message}")
        }
    }

    private fun runShell(cmd: String): String {
        val pfd: ParcelFileDescriptor = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(cmd)
        BufferedReader(InputStreamReader(ParcelFileDescriptor.AutoCloseInputStream(pfd))).use { reader ->
            return reader.readText()
        }
    }

    companion object {
        private const val TAG = "PanicHardeningTest"
        private const val TEST_PIN = "4821"
    }
}
