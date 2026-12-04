package com.jarvis.assistant.admin

import android.app.Activity
import android.app.ActivityManager
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.os.Build
import android.os.UserManager
import android.util.Log

/**
 * Runtime Device Owner integration:
 * - Detects Device Owner via `dpm.isDeviceOwnerApp(packageName)`
 * - Applies `setUninstallBlocked(..., true)` and whitelists LockTask package + features on provisioning/startup
 * - Drives `startLockTask()` / `stopLockTask()` for Panic Mode when Device Owner is active (always exiting
 *   LockTask before Emergency Call or Disarm so the owner is never trapped)
 * - Allows the owner to cleanly exit Device Owner mode via `clearDeviceOwnerApp(packageName)`
 */
object DeviceOwnerManager {

    private const val TAG = "DeviceOwnerManager"

    fun isDeviceOwnerApp(ctx: Context): Boolean {
        val app = ctx.applicationContext
        val dpm = app.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager ?: return false
        return isDeviceOwnerApp(dpm, app.packageName)
    }

    internal fun isDeviceOwnerApp(dpm: DevicePolicyManager, packageName: String): Boolean = try {
        dpm.isDeviceOwnerApp(packageName)
    } catch (_: Throwable) {
        false
    }

    fun suppressionMode(ctx: Context): PanicSuppressionMode =
        DeviceOwnerPolicy.selectSuppressionMode(isDeviceOwnerApp(ctx))

    /**
     * When ARKITAK is the active Device Owner:
     * 1. Marks ARKITAK itself uninstall-protected (`setUninstallBlocked(admin, pkg, true)`).
     * 2. Allows ARKITAK to enter LockTask mode cleanly without a confirmation prompt and hides
     *    SystemUI home/recents/notifications during LockTask (`LOCK_TASK_FEATURE_NONE`).
     *
     * Note honestly: this still CANNOT block the hardware power button menu or Settings -> Force Stop.
     */
    fun applyPostProvisioningProtections(ctx: Context): Boolean {
        val app = ctx.applicationContext
        val dpm = app.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager ?: return false
        if (!isDeviceOwnerApp(dpm, app.packageName)) return false

        val admin = ArkitakDeviceAdminReceiver.componentName(app)
        var ok = true
        try {
            dpm.setUninstallBlocked(admin, app.packageName, true)
        } catch (t: Throwable) {
            ok = false
            Log.w(TAG, "setUninstallBlocked failed: ${t.message}")
        }
        try {
            dpm.setLockTaskPackages(admin, arrayOf(app.packageName))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                dpm.setLockTaskFeatures(admin, DevicePolicyManager.LOCK_TASK_FEATURE_NONE)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "LockTask policy configuration failed: ${t.message}")
        }
        if (com.jarvis.assistant.panic.PanicPinStore.isArmedPersisted(app)) {
            setStatusBarDisabledIfDeviceOwner(app, true)
            setKeyguardDisabledIfDeviceOwner(app, true)
        }
        return ok
    }

    fun isUninstallBlocked(ctx: Context): Boolean {
        val app = ctx.applicationContext
        val dpm = app.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager ?: return false
        return try {
            dpm.isUninstallBlocked(ArkitakDeviceAdminReceiver.componentName(app), app.packageName)
        } catch (_: Throwable) {
            false
        }
    }

    fun setStatusBarDisabledIfDeviceOwner(ctx: Context, disabled: Boolean): Boolean {
        val app = ctx.applicationContext
        val dpm = app.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager ?: return false
        if (!isDeviceOwnerApp(dpm, app.packageName)) {
            com.jarvis.assistant.panic.PanicPinStore.setDoStatusBarDisabled(app, false)
            return false
        }
        val ok = try {
            dpm.setStatusBarDisabled(ArkitakDeviceAdminReceiver.componentName(app), disabled)
        } catch (t: Throwable) {
            Log.w(TAG, "setStatusBarDisabled($disabled) failed: ${t.message}")
            false
        }
        if (ok) {
            com.jarvis.assistant.panic.PanicPinStore.setDoStatusBarDisabled(app, disabled)
        } else if (!disabled) {
            com.jarvis.assistant.panic.PanicPinStore.setDoStatusBarDisabled(app, false)
        }
        return ok
    }

    fun isStatusBarDisabled(ctx: Context): Boolean {
        val app = ctx.applicationContext
        val dpm = app.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager ?: return false
        if (!isDeviceOwnerApp(dpm, app.packageName)) return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            try {
                dpm.isStatusBarDisabled || com.jarvis.assistant.panic.PanicPinStore.isDoStatusBarDisabled(app)
            } catch (_: Throwable) {
                com.jarvis.assistant.panic.PanicPinStore.isDoStatusBarDisabled(app)
            }
        } else {
            com.jarvis.assistant.panic.PanicPinStore.isDoStatusBarDisabled(app)
        }
    }

    fun setKeyguardDisabledIfDeviceOwner(ctx: Context, disabled: Boolean): Boolean {
        val app = ctx.applicationContext
        val dpm = app.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager ?: return false
        if (!isDeviceOwnerApp(dpm, app.packageName)) return false
        return try {
            dpm.setKeyguardDisabled(ArkitakDeviceAdminReceiver.componentName(app), disabled)
        } catch (t: Throwable) {
            Log.w(TAG, "setKeyguardDisabled($disabled) failed: ${t.message}")
            false
        }
    }

    fun setSafeBootDisabledIfDeviceOwner(ctx: Context, disabled: Boolean): Boolean {
        val app = ctx.applicationContext
        val dpm = app.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager ?: return false
        if (!isDeviceOwnerApp(dpm, app.packageName)) return false
        val admin = ArkitakDeviceAdminReceiver.componentName(app)
        return try {
            if (disabled) {
                dpm.addUserRestriction(admin, UserManager.DISALLOW_SAFE_BOOT)
            } else {
                dpm.clearUserRestriction(admin, UserManager.DISALLOW_SAFE_BOOT)
            }
            true
        } catch (t: Throwable) {
            Log.w(TAG, "setSafeBootDisabledIfDeviceOwner($disabled) failed: ${t.message}")
            false
        }
    }

    fun enterLockTaskIfDeviceOwner(activity: Activity): Boolean {
        if (!isDeviceOwnerApp(activity)) return false
        applyPostProvisioningProtections(activity)
        val am = activity.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        if (am != null && am.lockTaskModeState != ActivityManager.LOCK_TASK_MODE_NONE) {
            return true
        }
        return try {
            activity.startLockTask()
            true
        } catch (t: Throwable) {
            Log.w(TAG, "startLockTask failed: ${t.message}")
            false
        }
    }

    fun exitLockTaskSafely(activity: Activity) {
        val am = activity.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val inLockTask = am == null || am.lockTaskModeState != ActivityManager.LOCK_TASK_MODE_NONE
        if (!inLockTask) return
        try {
            activity.stopLockTask()
        } catch (_: Throwable) {}
    }

    /**
     * Cleanly revokes Device Owner status so the owner is never trapped on a test device.
     * Clears status-bar lock, keyguard disable, uninstall protection, and LockTask allowlists first, then calls `clearDeviceOwnerApp`.
     */
    @Suppress("DEPRECATION")
    fun exitDeviceOwnerMode(ctx: Context): Pair<Boolean, String> {
        val app = ctx.applicationContext
        val dpm = app.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
            ?: return false to "DevicePolicyManager unavailable."
        if (!isDeviceOwnerApp(dpm, app.packageName)) {
            return false to "ARKITAK is not currently Device Owner on this device."
        }
        val admin = ArkitakDeviceAdminReceiver.componentName(app)
        try { dpm.setStatusBarDisabled(admin, false) } catch (_: Throwable) {}
        com.jarvis.assistant.panic.PanicPinStore.setDoStatusBarDisabled(app, false)
        try { dpm.setKeyguardDisabled(admin, false) } catch (_: Throwable) {}
        try { dpm.clearUserRestriction(admin, UserManager.DISALLOW_SAFE_BOOT) } catch (_: Throwable) {}
        try { dpm.setUninstallBlocked(admin, app.packageName, false) } catch (_: Throwable) {}
        try { dpm.setLockTaskPackages(admin, emptyArray()) } catch (_: Throwable) {}
        return try {
            dpm.clearDeviceOwnerApp(app.packageName)
            val stillOwner = isDeviceOwnerApp(dpm, app.packageName)
            if (stillOwner) {
                false to "Device Owner did not clear immediately. Fallback ADB: adb shell dpm remove-active-admin ${admin.flattenToString()}"
            } else {
                true to "Device Owner mode cleared. ARKITAK can now be uninstalled normally."
            }
        } catch (t: Throwable) {
            false to "clearDeviceOwnerApp failed (${t.message}). Fallback: factory reset or adb shell dpm remove-active-admin ${admin.flattenToString()}"
        }
    }
}
