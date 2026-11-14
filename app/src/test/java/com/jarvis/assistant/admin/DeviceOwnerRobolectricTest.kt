package com.jarvis.assistant.admin

import android.app.Application
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.net.wifi.WifiManager
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDevicePolicyManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DeviceOwnerRobolectricTest {

    @Test
    @Suppress("DEPRECATION")
    fun wifiIpResolver_reportsUnavailableWhenWifiIsOff() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val wifi = ctx.getSystemService(Context.WIFI_SERVICE) as WifiManager
        wifi.isWifiEnabled = false

        val result = WifiIpResolver.resolveLocalWifiIpv4(ctx)
        assertTrue(result is WifiIpResult.Unavailable)
    }

    @Test
    fun deviceOwnerPolicy_formatsLittleEndianWifiIpv4Correctly() {
        // 192.168.1.42 in Android little-endian WifiInfo.ipAddress int = (42 shl 24) or (1 shl 16) or (168 shl 8) or 192
        val raw = (42 shl 24) or (1 shl 16) or (168 shl 8) or 192
        assertEquals("192.168.1.42", DeviceOwnerPolicy.formatIpv4FromWifiInt(raw))
        assertEquals(null, DeviceOwnerPolicy.formatIpv4FromWifiInt(0))
        assertEquals(null, DeviceOwnerPolicy.formatIpv4FromWifiInt(0x0100007f))
    }

    @Test
    fun componentName_usesActualApplicationPackageAndReceiverClass() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val cn = ArkitakDeviceAdminReceiver.componentName(ctx)
        assertEquals(ctx.packageName, cn.packageName)
        assertEquals("com.jarvis.assistant.admin.ArkitakDeviceAdminReceiver", cn.className)
    }

    @Test
    fun deviceOwnerManager_detectsOwnerAppliesUninstallBlockAndExitsCleanly() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val dpm = ctx.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val shadowDpm: ShadowDevicePolicyManager = shadowOf(dpm)
        val admin = ArkitakDeviceAdminReceiver.componentName(ctx)

        // Initially not Device Owner -> falls back to Accessibility mode
        assertFalse(DeviceOwnerManager.isDeviceOwnerApp(ctx))
        assertEquals(PanicSuppressionMode.ACCESSIBILITY_FALLBACK, DeviceOwnerManager.suppressionMode(ctx))
        assertFalse(DeviceOwnerManager.applyPostProvisioningProtections(ctx))

        // Grant Device Owner via ShadowDevicePolicyManager
        shadowDpm.setDeviceOwner(admin)
        assertTrue(DeviceOwnerManager.isDeviceOwnerApp(ctx))
        assertEquals(PanicSuppressionMode.LOCK_TASK, DeviceOwnerManager.suppressionMode(ctx))

        // Apply post-provisioning protections -> blocks uninstall and permits LockTask
        assertTrue(DeviceOwnerManager.applyPostProvisioningProtections(ctx))
        assertTrue(DeviceOwnerManager.isUninstallBlocked(ctx))
        assertTrue(dpm.isLockTaskPermitted(ctx.packageName))
        assertEquals(DevicePolicyManager.LOCK_TASK_FEATURE_NONE, dpm.getLockTaskFeatures(admin))

        // Owner exit -> unblocks uninstall and clears LockTask packages
        val (exited, msg) = DeviceOwnerManager.exitDeviceOwnerMode(ctx)
        assertFalse(DeviceOwnerManager.isUninstallBlocked(ctx))
        assertFalse(dpm.isLockTaskPermitted(ctx.packageName))
        // Robolectric 4.13 ShadowDevicePolicyManager does not implement clearDeviceOwnerApp(String):
        // either it cleared cleanly (exited == true) or returned documented ADB fallback (exited == false).
        if (!exited) {
            assertTrue("Expected documented ADB fallback message, got: $msg", msg.contains("adb shell dpm remove-active-admin"))
        } else {
            assertFalse(DeviceOwnerManager.isDeviceOwnerApp(ctx))
            assertEquals(PanicSuppressionMode.ACCESSIBILITY_FALLBACK, DeviceOwnerManager.suppressionMode(ctx))
        }
    }

    @Test
    fun qrCodeRenderer_encodesPayloadToCrispSquareBitmap() {
        val payload = DeviceOwnerPolicy.buildProvisioningQrPayload(
            componentFlattened = "com.arkitak.assistant/com.jarvis.assistant.admin.ArkitakDeviceAdminReceiver",
            downloadUrl = "http://192.168.1.50:8765/arkitak.apk",
            checksumBase64Url = "testChecksumWithoutPadding"
        )
        val bmp = QrCodeRenderer.encodeToBitmap(payload, 320)
        assertEquals(320, bmp.width)
        assertEquals(320, bmp.height)
    }
}
