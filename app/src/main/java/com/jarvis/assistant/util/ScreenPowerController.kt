package com.jarvis.assistant.util

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import com.jarvis.assistant.admin.ArkitakDeviceAdminReceiver
import com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService

/**
 * Screen lock / screen on, the same two things the power button does.
 *
 * Locking: Device Admin (force-lock), or Accessibility's GLOBAL_ACTION_LOCK_SCREEN on Android 9+ as a
 * fallback. Turning the screen on: a brief wake lock, same as any legitimate app is allowed to do.
 *
 * This class only turns the display on and off. Getting past a PIN/password lock screen is a separate,
 * explicit feature (UnlockEngine + SecretVault): the owner saves the password in the encrypted Vault and
 * ARKITAK types it for them. It never guesses a password and never bypasses a lock it was not given the key to.
 */
object ScreenPowerController {

    private const val TAG = "ScreenPowerController"

    data class Outcome(val success: Boolean, val message: String)

    fun isDeviceAdminActive(ctx: Context): Boolean = ArkitakDeviceAdminReceiver.isActive(ctx)

    fun hasSecureLock(ctx: Context): Boolean = try {
        (ctx.applicationContext.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager)?.isDeviceSecure == true
    } catch (_: Exception) {
        false
    }

    fun lockNow(ctx: Context): Outcome {
        val app = ctx.applicationContext
        if (ArkitakDeviceAdminReceiver.isActive(app)) {
            return try {
                (app.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager).lockNow()
                Outcome(true, "Screen locked.")
            } catch (e: Exception) {
                Log.w(TAG, "lockNow via device admin failed: ${e.message}")
                lockViaAccessibility(app)
            }
        }
        return lockViaAccessibility(app)
    }

    private fun lockViaAccessibility(app: Context): Outcome {
        if (com.jarvis.assistant.shizuku.ShizukuManager.hasPermission()) {
            val res = com.jarvis.assistant.shizuku.ShizukuManager.exec("input keyevent 223", 6_000L)
            if (res.ok) return Outcome(true, "Screen locked via Shizuku.")
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            return Outcome(false, "Locking the screen needs Device Admin on this Android version. Ask the user to turn it on: Settings -> ARKITAK Terminal/Tools -> Screen lock.")
        }
        val a11y = JarvisAccessibilityService.instance
            ?: return Outcome(false, "Could not lock the screen: Device Admin and Accessibility are off (and Shizuku could not send sleep). Enable Device Admin or Accessibility.")
        val ok = a11y.performGlobalAction(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN)
        return if (ok) Outcome(true, "Screen locked.") else Outcome(false, "The system did not lock the screen. Ask the user to try the power button, or enable Device Admin for ARKITAK.")
    }

    /**
     * Turns the display on (same as pressing the power button). If the phone has no secure lock, this
     * is enough to show the home screen. If it does (PIN/pattern/password/biometric), the secure lock
     * screen appears and only the user can clear it -- no app can do that for them.
     */
    fun wakeScreen(ctx: Context): Outcome {
        val app = ctx.applicationContext
        return try {
            val pm = app.getSystemService(Context.POWER_SERVICE) as PowerManager
            @Suppress("DEPRECATION")
            val wl = pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE,
                "arkitak:wake-screen"
            )
            wl.acquire(10_000L)
            Handler(Looper.getMainLooper()).postDelayed({ try { if (wl.isHeld) wl.release() } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("ScreenPowerController", e) } }, 8_000L)
            if (hasSecureLock(app)) {
                Outcome(true, "Screen turned on. The phone has a secure lock; call unlock_phone to clear it with the password saved in the Vault.")
            } else {
                Outcome(true, "Screen turned on.")
            }
        } catch (e: Exception) {
            Log.w(TAG, "wakeScreen failed: ${e.message}")
            Outcome(false, "Could not turn the screen on: ${e.message}")
        }
    }
}
