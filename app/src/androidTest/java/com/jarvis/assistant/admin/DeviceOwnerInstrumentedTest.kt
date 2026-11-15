package com.jarvis.assistant.admin

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Base64

@RunWith(AndroidJUnit4::class)
class DeviceOwnerInstrumentedTest {

    @Test
    fun stagedInstalledApk_servesOverLocalhostWithMatchingSha256AndCleanStop() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val stagedApk = LocalApkStager.stageInstalledApk(ctx)
        assertTrue(stagedApk.isFile)
        assertTrue(stagedApk.length() > 1024L)

        val expectedSha256 = DeviceOwnerPolicy.computeSha256UrlSafeBase64(stagedApk)
        val server = LocalApkHttpServer.startWithFallback(
            bindHost = "127.0.0.1",
            apkFile = stagedApk,
            preferredPort = 0,
            deleteApkOnStop = true
        )

        try {
            assertTrue(server.isAlive)
            val conn = URL(server.downloadUrl).openConnection() as HttpURLConnection
            conn.connectTimeout = 5_000
            conn.readTimeout = 30_000
            assertEquals(200, conn.responseCode)

            // Stream in fixed 64 KB chunks so ~112 MB APKs never exceed ART's heap limit.
            val digest = MessageDigest.getInstance("SHA-256")
            var totalRead = 0L
            val buf = ByteArray(64 * 1024)
            conn.inputStream.use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    digest.update(buf, 0, n)
                    totalRead += n
                }
            }
            conn.disconnect()

            val downloadedSha256 = Base64.getUrlEncoder().withoutPadding().encodeToString(digest.digest())
            assertEquals(stagedApk.length(), totalRead)
            assertEquals(expectedSha256, downloadedSha256)

            val notFoundConn = URL("http://127.0.0.1:${server.listeningPort}/unknown").openConnection() as HttpURLConnection
            notFoundConn.connectTimeout = 5_000
            notFoundConn.readTimeout = 5_000
            assertEquals(404, notFoundConn.responseCode)
            notFoundConn.disconnect()
        } finally {
            server.stopAndCleanup()
        }

        assertFalse(server.isAlive)
        assertFalse(stagedApk.exists())
        try {
            val closedConn = URL(server.downloadUrl).openConnection() as HttpURLConnection
            closedConn.connectTimeout = 2_000
            closedConn.readTimeout = 2_000
            closedConn.responseCode
            fail("Expected connection refusal after stopAndCleanup()")
        } catch (_: IOException) {
            // Expected: socket is closed
        }
    }

    @Test
    fun deviceOwnerProtectionsApplyWhenProvisionedOnEmulator() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        if (DeviceOwnerManager.isDeviceOwnerApp(ctx)) {
            assertTrue(DeviceOwnerManager.applyPostProvisioningProtections(ctx))
            assertTrue(DeviceOwnerManager.isUninstallBlocked(ctx))
            assertEquals(PanicSuppressionMode.LOCK_TASK, DeviceOwnerManager.suppressionMode(ctx))
            try {
                assertTrue(DeviceOwnerManager.setStatusBarDisabledIfDeviceOwner(ctx, true))
                assertTrue(DeviceOwnerManager.isStatusBarDisabled(ctx))
            } finally {
                assertTrue(DeviceOwnerManager.setStatusBarDisabledIfDeviceOwner(ctx, false))
                assertFalse(DeviceOwnerManager.isStatusBarDisabled(ctx))
            }
            val wifiRes = com.jarvis.assistant.panic.PanicController.restoreWifiOnArmIfPossible(ctx)
            assertTrue(wifiRes.isDeviceOwner)
            assertFalse(wifiRes.mobileDataPossible)
        } else {
            assertEquals(PanicSuppressionMode.ACCESSIBILITY_FALLBACK, DeviceOwnerManager.suppressionMode(ctx))
            assertFalse(DeviceOwnerManager.setStatusBarDisabledIfDeviceOwner(ctx, true))
        }
    }
}
