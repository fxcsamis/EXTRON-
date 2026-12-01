package com.arkotak.guardian.security

import android.Manifest
import android.app.AppOpsManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.arkotak.guardian.data.GuardianRepository
import com.arkotak.guardian.data.GuardianSecurityStatus
import com.arkotak.guardian.website.GuardianDnsVpnService
import com.jarvis.assistant.admin.ArkitakDeviceAdminReceiver
import com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService

object PermissionHelper {

    fun isAccessibilityServiceEnabled(context: Context): Boolean {
        if (JarvisAccessibilityService.isRunning()) return true
        return try {
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ).orEmpty()
            val expectedA = "${context.packageName}/${JarvisAccessibilityService::class.java.name}"
            val expectedB = "${context.packageName}/.automation.accessibility.JarvisAccessibilityService"
            enabled.contains(expectedA, ignoreCase = true) || enabled.contains(expectedB, ignoreCase = true)
        } catch (_: Throwable) {
            false
        }
    }

    fun hasUsageStatsPermission(context: Context): Boolean = try {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        @Suppress("DEPRECATION")
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
        } else {
            appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
        }
        mode == AppOpsManager.MODE_ALLOWED
    } catch (_: Throwable) {
        false
    }

    fun hasOverlayPermission(context: Context): Boolean = try {
        Settings.canDrawOverlays(context)
    } catch (_: Throwable) {
        false
    }

    fun hasNotificationsPermission(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

    fun hasVpnConsent(context: Context): Boolean = try {
        VpnService.prepare(context) == null
    } catch (_: Throwable) {
        false
    }

    fun isDeviceAdminEnabled(context: Context): Boolean = try {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
        dpm?.isAdminActive(ComponentName(context, ArkitakDeviceAdminReceiver::class.java)) == true
    } catch (_: Throwable) {
        false
    }

    fun isIgnoringBatteryOptimizations(context: Context): Boolean = try {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        pm?.isIgnoringBatteryOptimizations(context.packageName) == true
    } catch (_: Throwable) {
        false
    }

    fun getSecurityStatus(context: Context): GuardianSecurityStatus {
        val app = context.applicationContext
        val snap = GuardianRepository.getInstance(app).dataStore.getHotSnapshot()
        return GuardianSecurityStatus(
            accessibilityEnabled = isAccessibilityServiceEnabled(app),
            usageAccessGranted = hasUsageStatsPermission(app),
            overlayGranted = hasOverlayPermission(app),
            notificationsGranted = hasNotificationsPermission(app),
            vpnConsentGranted = hasVpnConsent(app),
            dnsVpnRunning = GuardianDnsVpnService.isRunning.value,
            deviceAdminEnabled = isDeviceAdminEnabled(app),
            batteryOptimizationIgnored = isIgnoringBatteryOptimizations(app),
            strictModeEnabled = snap.strictModeEnabled,
            antiUninstallEnabled = snap.antiUninstallEnabled,
            pinConfigured = snap.pinHash.isNotBlank(),
            unlockDelaySeconds = snap.unlockDelaySeconds
        )
    }

    fun accessibilitySettingsIntent(): Intent =
        Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun usageAccessSettingsIntent(context: Context): Intent =
        Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    fun overlaySettingsIntent(context: Context): Intent =
        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun batteryOptimizationIntent(context: Context): Intent =
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun deviceAdminIntent(context: Context): Intent =
        Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
            putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, ComponentName(context, ArkitakDeviceAdminReceiver::class.java))
            putExtra(
                DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                "Prevents unauthorized uninstallation while Arkotak Guardian Anti-Tamper is active."
            )
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
}
