package com.jarvis.assistant.admin

import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.Base64

enum class PanicSuppressionMode {
    LOCK_TASK,
    ACCESSIBILITY_FALLBACK
}

/**
 * Pure JVM-testable policy, SHA-256 checksum calculation, QR JSON builder, HTTP route matching,
 * and documented OS scope limits for Device Owner provisioning.
 *
 * Zero Android framework imports so every rule here executes directly under standard JUnit tests.
 */
object DeviceOwnerPolicy {

    const val APK_PATH = "/arkitak.apk"
    const val DEFAULT_PREFERRED_PORT = 8765
    const val SERVER_AUTO_STOP_MS = 30L * 60L * 1000L // 30 minutes

    // Android DevicePolicyManager provisioning JSON keys (API 21+ / 23+)
    const val EXTRA_COMPONENT_NAME = "android.app.extra.PROVISIONING_DEVICE_ADMIN_COMPONENT_NAME"
    const val EXTRA_DOWNLOAD_LOCATION = "android.app.extra.PROVISIONING_DEVICE_ADMIN_PACKAGE_DOWNLOAD_LOCATION"
    const val EXTRA_PACKAGE_CHECKSUM = "android.app.extra.PROVISIONING_DEVICE_ADMIN_PACKAGE_CHECKSUM"
    const val EXTRA_SKIP_ENCRYPTION = "android.app.extra.PROVISIONING_SKIP_ENCRYPTION"
    const val EXTRA_LEAVE_ALL_SYSTEM_APPS_ENABLED = "android.app.extra.PROVISIONING_LEAVE_ALL_SYSTEM_APPS_ENABLED"
    const val EXTRA_LOCALE = "android.app.extra.PROVISIONING_LOCALE"
    const val EXTRA_TIME_ZONE = "android.app.extra.PROVISIONING_TIME_ZONE"

    // Hard OS limits restated honestly in UI & docs
    const val HARD_LIMIT_POWER_MENU =
        "Device Owner CANNOT block the physical power button's shutdown or restart menu."
    const val HARD_LIMIT_FORCE_STOP =
        "Device Owner CANNOT disable 'Force Stop' in Android Settings for the app itself."
    const val REQUIREMENT_SAME_WIFI =
        "Both phones must be on the SAME Wi-Fi network: Android Setup Wizard connects the reset phone to Wi-Fi FIRST, then scans this QR to download the APK over local HTTP."
    const val REQUIREMENT_FACTORY_RESET =
        "Advanced test-device feature: Device Owner mode requires a full factory reset on the target device (or ADB on an unconfigured device with zero accounts)."

    fun selectSuppressionMode(isDeviceOwner: Boolean): PanicSuppressionMode =
        if (isDeviceOwner) PanicSuppressionMode.LOCK_TASK else PanicSuppressionMode.ACCESSIBILITY_FALLBACK

    fun computeSha256Bytes(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)

    fun computeSha256UrlSafeBase64(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(computeSha256Bytes(bytes))

    fun computeSha256UrlSafeBase64(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        FileInputStream(file).use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest.digest())
    }

    fun normalizeRoutePath(uri: String?): String =
        uri?.substringBefore('?')?.trim().orEmpty()

    /**
     * Strict whitelist: serves ONLY HTTP GET on `/arkitak.apk`.
     * Any other path or HTTP method returns 404 Not Found.
     */
    fun isApkRoute(method: String?, uri: String?): Boolean {
        val normalizedMethod = method?.trim()?.uppercase().orEmpty()
        val normalizedPath = normalizeRoutePath(uri)
        return normalizedMethod == "GET" && normalizedPath == APK_PATH
    }

    fun formatIpv4FromWifiInt(ipAddress: Int): String? {
        if (ipAddress == 0) return null
        val formatted = "${ipAddress and 0xff}.${ipAddress shr 8 and 0xff}.${ipAddress shr 16 and 0xff}.${ipAddress shr 24 and 0xff}"
        return if (formatted == "0.0.0.0" || formatted == "127.0.0.1") null else formatted
    }

    fun buildProvisioningQrPayload(
        componentFlattened: String,
        downloadUrl: String,
        checksumBase64Url: String,
        skipEncryption: Boolean = true,
        leaveAllSystemAppsEnabled: Boolean = true,
        locale: String? = null,
        timeZone: String? = null
    ): String {
        require(componentFlattened.contains('/')) { "Invalid flattened ComponentName: $componentFlattened" }
        require(downloadUrl.startsWith("http://") || downloadUrl.startsWith("https://")) {
            "Invalid download URL: $downloadUrl"
        }
        require(checksumBase64Url.isNotBlank() && !checksumBase64Url.contains('=')) {
            "Checksum must be non-blank unpadded URL-safe Base64 SHA-256"
        }

        val json = JSONObject()
        json.put(EXTRA_COMPONENT_NAME, componentFlattened)
        json.put(EXTRA_DOWNLOAD_LOCATION, downloadUrl)
        json.put(EXTRA_PACKAGE_CHECKSUM, checksumBase64Url)
        json.put(EXTRA_SKIP_ENCRYPTION, skipEncryption)
        json.put(EXTRA_LEAVE_ALL_SYSTEM_APPS_ENABLED, leaveAllSystemAppsEnabled)
        if (!locale.isNullOrBlank()) {
            json.put(EXTRA_LOCALE, locale)
        }
        if (!timeZone.isNullOrBlank()) {
            json.put(EXTRA_TIME_ZONE, timeZone)
        }
        return json.toString()
    }
}
