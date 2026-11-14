package com.jarvis.assistant.admin

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Base64

class DeviceOwnerPolicyTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun selectSuppressionMode_usesLockTaskOnlyWhenDeviceOwner() {
        assertEquals(PanicSuppressionMode.LOCK_TASK, DeviceOwnerPolicy.selectSuppressionMode(true))
        assertEquals(PanicSuppressionMode.ACCESSIBILITY_FALLBACK, DeviceOwnerPolicy.selectSuppressionMode(false))
    }

    @Test
    fun computeSha256UrlSafeBase64_matchesKnownVectorWithoutPadding() {
        val sample = "arkitak-apk-payload-check-123".toByteArray(Charsets.UTF_8)
        val expectedRaw = MessageDigest.getInstance("SHA-256").digest(sample)
        val expectedUrlSafe = Base64.getUrlEncoder().withoutPadding().encodeToString(expectedRaw)

        val file = tempFolder.newFile("sample.apk")
        file.writeBytes(sample)

        assertEquals(expectedUrlSafe, DeviceOwnerPolicy.computeSha256UrlSafeBase64(sample))
        assertEquals(expectedUrlSafe, DeviceOwnerPolicy.computeSha256UrlSafeBase64(file))
        assertFalse(expectedUrlSafe.contains('='))
        assertFalse(expectedUrlSafe.contains('+'))
        assertFalse(expectedUrlSafe.contains('/'))
    }

    @Test
    fun buildProvisioningQrPayload_containsRequiredAndroidEnterpriseKeys() {
        val raw = DeviceOwnerPolicy.buildProvisioningQrPayload(
            componentFlattened = "com.arkitak.assistant/com.jarvis.assistant.admin.ArkitakDeviceAdminReceiver",
            downloadUrl = "http://192.168.1.44:8765/arkitak.apk",
            checksumBase64Url = "abc123_XYZ-checksum",
            skipEncryption = true,
            leaveAllSystemAppsEnabled = true,
            locale = "en-US",
            timeZone = "UTC"
        )
        val json = JSONObject(raw)
        assertEquals(
            "com.arkitak.assistant/com.jarvis.assistant.admin.ArkitakDeviceAdminReceiver",
            json.getString("android.app.extra.PROVISIONING_DEVICE_ADMIN_COMPONENT_NAME")
        )
        assertEquals(
            "http://192.168.1.44:8765/arkitak.apk",
            json.getString("android.app.extra.PROVISIONING_DEVICE_ADMIN_PACKAGE_DOWNLOAD_LOCATION")
        )
        assertEquals(
            "abc123_XYZ-checksum",
            json.getString("android.app.extra.PROVISIONING_DEVICE_ADMIN_PACKAGE_CHECKSUM")
        )
        assertTrue(json.getBoolean("android.app.extra.PROVISIONING_SKIP_ENCRYPTION"))
        assertTrue(json.getBoolean("android.app.extra.PROVISIONING_LEAVE_ALL_SYSTEM_APPS_ENABLED"))
        assertEquals("en-US", json.getString("android.app.extra.PROVISIONING_LOCALE"))
        assertEquals("UTC", json.getString("android.app.extra.PROVISIONING_TIME_ZONE"))
    }

    @Test
    fun isApkRoute_acceptsOnlyGetArkitakApk() {
        assertTrue(DeviceOwnerPolicy.isApkRoute("GET", "/arkitak.apk"))
        assertTrue(DeviceOwnerPolicy.isApkRoute("get", "/arkitak.apk?t=123"))
        assertFalse(DeviceOwnerPolicy.isApkRoute("POST", "/arkitak.apk"))
        assertFalse(DeviceOwnerPolicy.isApkRoute("HEAD", "/arkitak.apk"))
        assertFalse(DeviceOwnerPolicy.isApkRoute("GET", "/"))
        assertFalse(DeviceOwnerPolicy.isApkRoute("GET", "/index.html"))
        assertFalse(DeviceOwnerPolicy.isApkRoute("GET", "/../secrets"))
    }

    @Test
    fun localApkHttpServer_servesExactApkBytesAndChecksum_404sOtherPaths_andClosesSocketOnStop() {
        val fakeApkBytes = ByteArray(256 * 1024) { index -> (index * 31 and 0xFF).toByte() }
        val apkFile = tempFolder.newFile("arkitak-test.apk")
        apkFile.writeBytes(fakeApkBytes)

        val expectedChecksum = DeviceOwnerPolicy.computeSha256UrlSafeBase64(apkFile)
        val server = LocalApkHttpServer.startWithFallback(
            bindHost = "127.0.0.1",
            apkFile = apkFile,
            preferredPort = 0
        )

        try {
            assertTrue(server.isAlive)
            val port = server.listeningPort
            assertTrue(port > 0)

            // 1. Download /arkitak.apk and re-verify exact bytes & SHA-256 checksum
            val okConn = URL("http://127.0.0.1:$port/arkitak.apk").openConnection() as HttpURLConnection
            okConn.connectTimeout = 5_000
            okConn.readTimeout = 5_000
            assertEquals(200, okConn.responseCode)
            val downloaded = okConn.inputStream.use { it.readBytes() }
            okConn.disconnect()

            assertArrayEquals(fakeApkBytes, downloaded)
            assertEquals(expectedChecksum, DeviceOwnerPolicy.computeSha256UrlSafeBase64(downloaded))

            // 2. Non-APK paths must return 404 Not Found
            for (badPath in listOf("/", "/status", "/other.apk", "/..")) {
                val errConn = URL("http://127.0.0.1:$port$badPath").openConnection() as HttpURLConnection
                errConn.connectTimeout = 5_000
                errConn.readTimeout = 5_000
                assertEquals("Expected 404 for $badPath", 404, errConn.responseCode)
                errConn.disconnect()
            }
        } finally {
            server.stopAndCleanup()
        }

        // 3. After stop(), socket is actually closed and refuses new connections
        assertFalse(server.isAlive)
        val deadUrl = server.downloadUrl
        try {
            val conn = URL(deadUrl).openConnection() as HttpURLConnection
            conn.connectTimeout = 2_000
            conn.readTimeout = 2_000
            conn.responseCode
            fail("Expected IOException / Connection refused after server.stop()")
        } catch (_: IOException) {
            // Expected: socket is closed
        }
    }
}
