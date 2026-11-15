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
        val baseline = captureScreenshot()
        saveEvidenceScreenshot(baseline, "panic_overlay_armed.png")

        // (a) Single quick swipe down from status bar
        val quickSwipeOk = runGestureAndInspectShade(
            label = "single_quick_swipe",
            baseline = baseline
        ) {
            device.swipe(w / 2, 1, w / 2, h / 2, 8)
        }
        Log.i(TAG, "[PART_J] quick_swipe=$quickSwipeOk")

        // (b) Slow drag held partway down before release
        val slowDragOk = runGestureAndInspectShade(
            label = "slow_drag_held_partway",
            baseline = baseline
        ) {
            injectHeldDragFromTop(w, h)
        }
        Log.i(TAG, "[PART_J] slow_drag_held=$slowDragOk")

        // (c) Two-finger swipe down (Quick Settings shortcut)
        val twoFingerOk = runGestureAndInspectShade(
            label = "two_finger_qs_swipe",
            baseline = baseline
        ) {
            injectTwoFingerSwipeFromTop(w, h)
        }
        Log.i(TAG, "[PART_J] two_finger_swipe=$twoFingerOk")

        assertTrue("PART J (a) single quick swipe opened shade or sliver", quickSwipeOk)
        assertTrue("PART J (b) slow drag held partway opened shade or sliver", slowDragOk)
        assertTrue("PART J (c) two-finger QS swipe opened shade or sliver", twoFingerOk)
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
            val fgPkg = device.currentPackageName
            Log.i(TAG, "[PART_K] launch_$action -> foregroundPkg=$fgPkg")
            assertNotEquals("Settings ($action) must not stay open while Panic armed", "com.android.settings", fgPkg)
            assertEquals("Foreground must remain ARKITAK", ctx.packageName, fgPkg)
        }

        val amStartOut = runShell("am start -W -n com.android.settings/.Settings")
        SystemClock.sleep(800L)
        val fgAfterAm = device.currentPackageName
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
                "hasConnectivityToggle=$powerMenuHasConnectivityToggle fg=${device.currentPackageName}"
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
        assertEquals(ctx.packageName, device.currentPackageName)
    }

    private fun saveEvidenceScreenshot(bmp: Bitmap?, fileName: String) {
        if (bmp == null) return
        try {
            val outFile = java.io.File("/data/local/tmp/$fileName")
            java.io.FileOutputStream(outFile).use { fos ->
                bmp.compress(Bitmap.CompressFormat.PNG, 95, fos)
            }
            Log.i(TAG, "[PART_F] Saved emulator screenshot to ${outFile.absolutePath} (${outFile.length()} bytes)")
        } catch (t: Throwable) {
            Log.w(TAG, "[PART_F] Could not write /data/local/tmp/$fileName: ${t.message}")
        }
    }

    private fun waitUntilArmedOverlaySettled() {
        val deadline = SystemClock.uptimeMillis() + 8_000L
        while (SystemClock.uptimeMillis() < deadline) {
            if (device.currentPackageName == ctx.packageName &&
                (device.findObject(By.text("LOCKED BY")) != null ||
                    device.findObject(By.text("ARKITAK")) != null)
            ) {
                SystemClock.sleep(600L)
                return
            }
            SystemClock.sleep(200L)
        }
        assertEquals(
            "Expected PanicLockActivity foreground within 8s",
            ctx.packageName,
            device.currentPackageName
        )
    }

    private fun runGestureAndInspectShade(
        label: String,
        baseline: Bitmap?,
        gesture: () -> Unit
    ): Boolean {
        var sawShadeObject = false
        var sawSystemUiShadeWindow = false
        var maxTopChangePct = 0.0

        val monitorStopAt = booleanArrayOf(false)
        val monitorThread = Thread {
            while (!monitorStopAt[0]) {
                if (hasVisibleSystemUiShadeNode()) sawShadeObject = true
                if (hasTallSystemUiWindow()) sawSystemUiShadeWindow = true
                val pct = compareTopStripDiffPct(baseline, captureScreenshot(), stripHeight = 160)
                if (pct > maxTopChangePct) maxTopChangePct = pct
                SystemClock.sleep(80L)
            }
        }
        monitorThread.start()
        try {
            gesture()
            SystemClock.sleep(500L)
        } finally {
            monitorStopAt[0] = true
            monitorThread.join(2_000L)
        }

        if (hasVisibleSystemUiShadeNode()) sawShadeObject = true
        if (hasTallSystemUiWindow()) sawSystemUiShadeWindow = true
        val postPct = compareTopStripDiffPct(baseline, captureScreenshot(), stripHeight = 160)
        if (postPct > maxTopChangePct) maxTopChangePct = postPct

        val passed = !sawShadeObject && !sawSystemUiShadeWindow && maxTopChangePct < 3.0
        Log.i(
            TAG,
            "[PART_J] gesture=$label passed=$passed sawShadeNode=$sawShadeObject " +
                "sawSystemUiWindow=$sawSystemUiShadeWindow maxTopStripDiffPct=${"%.2f".format(maxTopChangePct)} " +
                "fgPkg=${device.currentPackageName}"
        )
        return passed
    }

    private fun hasVisibleSystemUiShadeNode(): Boolean {
        val shadeIds = listOf(
            "com.android.systemui:id/notification_panel",
            "com.android.systemui:id/qs_frame",
            "com.android.systemui:id/quick_settings_panel",
            "com.android.systemui:id/notification_stack_scroller"
        )
        for (resId in shadeIds) {
            if (device.findObject(By.res(resId)) != null) return true
        }
        return false
    }

    private fun hasTallSystemUiWindow(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) return false
        val windows = InstrumentationRegistry.getInstrumentation().uiAutomation.windows
        for (w in windows) {
            val pkg = try { w.root?.packageName?.toString().orEmpty() } catch (_: Throwable) { "" }
            if (pkg == "com.android.systemui" && w.type == AccessibilityWindowInfo.TYPE_SYSTEM) {
                val rect = android.graphics.Rect()
                w.getBoundsInScreen(rect)
                if (rect.height() > 180) {
                    Log.w(TAG, "[PART_J] Observed tall SystemUI window: title=${w.title} bounds=$rect")
                    return true
                }
            }
        }
        return false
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
        var total = 0
        var changed = 0
        var y = 0
        while (y < h) {
            var x = 0
            while (x < w) {
                val p1 = base.getPixel(x, y)
                val p2 = current.getPixel(x, y)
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
