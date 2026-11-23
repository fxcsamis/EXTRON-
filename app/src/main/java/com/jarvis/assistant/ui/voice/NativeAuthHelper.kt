package com.jarvis.assistant.ui.voice

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.text.InputType
import android.widget.EditText
import androidx.activity.result.ActivityResultLauncher
import androidx.core.content.ContextCompat
import com.jarvis.assistant.panic.PanicPinStore
import com.jarvis.assistant.ui.popup.HudDialogBuilder

/**
 * Hardware/OS-level authentication gate (Biometric / Pattern / Password / PIN via Android Keyguard
 * & BiometricPrompt) required before sensitive Voice Lock resets, backup card registration, or
 * fallback recovery. Never bypassable via voice or chat commands.
 */
object NativeAuthHelper {

    fun authenticateOwner(
        activity: Activity,
        title: String,
        subtitle: String,
        keyguardLauncher: ActivityResultLauncher<Intent>,
        pendingCallbackSlot: ((Boolean, String) -> Unit) -> Unit,
        onResult: (Boolean, String) -> Unit
    ) {
        val km = activity.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val isDeviceSecure = km?.isDeviceSecure == true

        if (!isDeviceSecure) {
            // Fallback to ARKITAK Owner PIN if device has no OS screen lock configured
            if (PanicPinStore.hasPin(activity)) {
                promptOwnerPanicPinFallback(activity, title, subtitle, onResult)
            } else {
                onResult(
                    false,
                    "Enable a device screen lock (PIN, Pattern, Password, or Biometric) or set an Owner Panic PIN first to authorize this change."
                )
            }
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val bm = activity.getSystemService(BiometricManager::class.java)
                val canAuth = bm?.canAuthenticate(
                    BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL
                )
                if (canAuth == BiometricManager.BIOMETRIC_SUCCESS) {
                    val prompt = BiometricPrompt.Builder(activity)
                        .setTitle(title)
                        .setSubtitle(subtitle)
                        .setAllowedAuthenticators(
                            BiometricManager.Authenticators.BIOMETRIC_STRONG or
                                BiometricManager.Authenticators.DEVICE_CREDENTIAL
                        )
                        .build()
                    prompt.authenticate(
                        CancellationSignal(),
                        ContextCompat.getMainExecutor(activity),
                        object : BiometricPrompt.AuthenticationCallback() {
                            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) {
                                onResult(true, "Device credential verified.")
                            }

                            override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                                onResult(false, errString?.toString() ?: "Authentication cancelled.")
                            }

                            override fun onAuthenticationFailed() {
                                // Keep waiting for retry inside system dialog
                            }
                        }
                    )
                    return
                }
            } catch (_: SecurityException) {
                // Fall through cleanly to keyguard confirm-credential / Owner PIN fallback
            } catch (_: Throwable) {
                // Fall through cleanly
            }
        }

        // API 26-29 or fallback when BiometricPrompt credential unavailable -> confirm device credential intent
        @Suppress("DEPRECATION")
        val confirmIntent = km?.createConfirmDeviceCredentialIntent(title, subtitle)
        if (confirmIntent != null) {
            pendingCallbackSlot(onResult)
            keyguardLauncher.launch(confirmIntent)
        } else if (PanicPinStore.hasPin(activity)) {
            promptOwnerPanicPinFallback(activity, title, subtitle, onResult)
        } else {
            onResult(false, "Unable to launch system credential prompt.")
        }
    }

    private fun promptOwnerPanicPinFallback(
        activity: Activity,
        title: String,
        subtitle: String,
        onResult: (Boolean, String) -> Unit
    ) {
        val input = EditText(activity).apply {
            hint = "Enter Owner PIN"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        }
        HudDialogBuilder(activity)
            .setTitle(title)
            .setMessage("$subtitle\n\n(Device screen lock is unset; enter your ARKITAK Owner PIN to confirm.)")
            .setView(input)
            .setPositiveButton("VERIFY") { _, _ ->
                val entered = input.text?.toString().orEmpty().trim()
                if (PanicPinStore.verifyPin(activity, entered)) {
                    onResult(true, "Owner PIN verified.")
                } else {
                    onResult(false, "Incorrect Owner PIN.")
                }
            }
            .setNegativeButton("CANCEL") { _, _ ->
                onResult(false, "Authentication cancelled.")
            }
            .show()
    }
}
