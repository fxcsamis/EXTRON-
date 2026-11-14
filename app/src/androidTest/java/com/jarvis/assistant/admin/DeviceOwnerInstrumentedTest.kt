package com.jarvis.assistant.admin

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.net.HttpURLConnection
import java.net.URL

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
            assertEquals(200, conn.responseCode)
            val downloaded = conn.inputStream.use { it.readBytes() }
            conn.disconnect()

            assertEquals(stagedApk.length(), downloaded.size.toLong())
            assertArrayEquals(stagedApk.readBytes(), downloaded)
            assertEquals(expectedSha256, DeviceOwnerPolicy.computeSha256UrlSafeBase64(downloaded))

            val notFoundConn = URL("http://127.0.0.1:${server.listeningPort}/unknown").openConnection() as HttpURLConnection
            assertEquals(404, notFoundConn.responseCode)
            notFoundConn.disconnect()
        } finally {
            server.stopAndCleanup()
        }

        assertFalse(server.isAlive)
        assertFalse(stagedApk.exists())
    }

    @Test
    fun deviceOwnerProtectionsApplyWhenProvisionedOnEmulator() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        if (DeviceOwnerManager.isDeviceOwnerApp(ctx)) {
            assertTrue(DeviceOwnerManager.applyPostProvisioningProtections(ctx))
            assertTrue(DeviceOwnerManager.isUninstallBlocked(ctx))
            assertEquals(PanicSuppressionMode.LOCK_TASK, DeviceOwnerManager.suppressionMode(ctx))
        } else {
            assertEquals(PanicSuppressionMode.ACCESSIBILITY_FALLBACK, DeviceOwnerManager.suppressionMode(ctx))
        }
    }
}
