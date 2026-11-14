package com.jarvis.assistant.admin

import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent

/**
 * Lets ARKITAK lock the screen on request ("screen lock koro"), the same as pressing the power button.
 * Only the "force-lock" policy is requested: ARKITAK cannot see or change the PIN/pattern/password,
 * wipe the device, or read encrypted data. The user must approve this once in Android's own screen;
 * ARKITAK cannot turn it on silently.
 */
class ArkitakDeviceAdminReceiver : DeviceAdminReceiver() {

    companion object {
        fun componentName(ctx: Context): ComponentName = ComponentName(ctx.applicationContext, ArkitakDeviceAdminReceiver::class.java)

        fun isActive(ctx: Context): Boolean = try {
            val dpm = ctx.applicationContext.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
            dpm.isAdminActive(componentName(ctx))
        } catch (_: Exception) {
            false
        }

        /** Intent for the system's own "Activate device admin app" consent screen. */
        fun requestIntent(ctx: Context, explanation: String): Intent =
            Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN)
                .putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, componentName(ctx))
                .putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION, explanation)
    }

    override fun onEnabled(context: Context, intent: Intent) {
        super.onEnabled(context, intent)
        DeviceOwnerManager.applyPostProvisioningProtections(context)
    }

    override fun onProfileProvisioningComplete(context: Context, intent: Intent) {
        super.onProfileProvisioningComplete(context, intent)
        DeviceOwnerManager.applyPostProvisioningProtections(context)
    }
}
