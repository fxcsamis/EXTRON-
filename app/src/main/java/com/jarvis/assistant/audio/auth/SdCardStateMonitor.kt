package com.jarvis.assistant.audio.auth

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
import androidx.core.content.ContextCompat
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.data.preferences.AppPreferences
import java.io.File

/**
 * Monitors external SD card eject/unmount/bad-removal and reinsertion events.
 * - Immediately deactivates SD-backed Voice Authentication on registered SD card removal,
 *   keeps sensitive operations locked, leaves backup cards untouched, and notifies the owner via Telegram:
 *   "SD card removed, voice lock inactive."
 * - Re-verifies card identity, device binding, and AES-GCM/HMAC integrity on reinsertion before restoring.
 */
class SdCardStateMonitor : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val app = context.applicationContext
        val prefs = try { JarvisApp.instance.preferences } catch (_: Exception) { AppPreferences(app) }
        handleMediaAction(app, action, prefs)
    }

    companion object {
        private const val TAG = "SdCardStateMonitor"
        @Volatile private var registeredAppReceiver: SdCardStateMonitor? = null

        fun registerRuntimeMonitor(ctx: Context) {
            val app = ctx.applicationContext
            if (registeredAppReceiver != null) return
            val receiver = SdCardStateMonitor()
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_MEDIA_EJECT)
                addAction(Intent.ACTION_MEDIA_UNMOUNTED)
                addAction(Intent.ACTION_MEDIA_BAD_REMOVAL)
                addAction(Intent.ACTION_MEDIA_REMOVED)
                addAction(Intent.ACTION_MEDIA_MOUNTED)
                addDataScheme("file")
            }
            try {
                ContextCompat.registerReceiver(app, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
                registeredAppReceiver = receiver
            } catch (e: Exception) {
                Log.w(TAG, "Failed registering dynamic SD card monitor: ${e.message}")
            }
        }

        fun unregisterRuntimeMonitor(ctx: Context) {
            val r = registeredAppReceiver ?: return
            registeredAppReceiver = null
            try { ctx.applicationContext.unregisterReceiver(r) } catch (_: Exception) {}
        }

        fun handleMediaAction(ctx: Context, action: String, prefs: AppPreferences) {
            val app = ctx.applicationContext
            when (action) {
                Intent.ACTION_MEDIA_EJECT,
                Intent.ACTION_MEDIA_UNMOUNTED,
                Intent.ACTION_MEDIA_BAD_REMOVAL,
                Intent.ACTION_MEDIA_REMOVED -> {
                    Log.w(TAG, "SD card media removal event ($action)")
                    checkStorageHealth(app, prefs, triggeredByRemovalEvent = true)
                }
                Intent.ACTION_MEDIA_MOUNTED -> {
                    Log.i(TAG, "SD card mounted event; re-verifying voice profile")
                    val wasUnavailable = VoiceCryptoStore.isVoiceLockExpected(app) && !VoiceCryptoStore.isVoiceAuthUsable(app, prefs)
                    val outcome = VoiceCryptoStore.tryRestoreAuthorizedProfile(app, prefs)
                    if (outcome.restored && wasUnavailable) {
                        VoiceSecurityNotifier.notify(app, VoiceSecurityEvent.SD_CARD_RESTORED, outcome.restoredCardId.orEmpty())
                    } else if (!outcome.restored && VoiceCryptoStore.isVoiceLockExpected(app)) {
                        VoiceSecurityNotifier.notify(app, VoiceSecurityEvent.VOICE_PROFILE_UNAVAILABLE)
                    }
                }
            }
        }

        /**
         * Verifies whether an SD-backed Owner Voice Profile is currently healthy and present.
         * If Voice Lock is expected yet no valid registered SD profile is reachable, immediately
         * sets Voice Auth INACTIVE and alerts the owner.
         */
        fun checkStorageHealth(
            ctx: Context,
            prefs: AppPreferences,
            triggeredByRemovalEvent: Boolean = false
        ): VoiceStorageHealth {
            val app = ctx.applicationContext
            if (!VoiceCryptoStore.isVoiceLockExpected(app)) {
                return VoiceStorageHealth.INACTIVE_NOT_ENROLLED
            }
            val registeredCards = VoiceCryptoStore.getRegisteredCards(app)
            if (registeredCards.isEmpty()) {
                val vault = VoiceCryptoStore.loadVerifiedVault(app)
                return if (vault != null) VoiceStorageHealth.ACTIVE_VERIFIED else VoiceStorageHealth.UNAVAILABLE_CORRUPTED_OR_TAMPERED
            }

            val mountedDirs = VoiceCryptoStore.discoverRemovableSdVoiceDirs(app)
            val anyPresent = mountedDirs.any { File(it, "voice_profile.enc").exists() }
            if (!anyPresent || triggeredByRemovalEvent) {
                // Verify explicitly if an active registered backup card is still mounted
                val stillVerified = if (anyPresent) VoiceCryptoStore.loadVerifiedVault(app) != null else false
                if (!stillVerified) {
                    VoiceCryptoStore.markSdCardRemovedState(app)
                    return VoiceStorageHealth.UNAVAILABLE_SD_REMOVED
                }
                return VoiceStorageHealth.ACTIVE_VERIFIED
            }

            val restored = VoiceCryptoStore.tryRestoreAuthorizedProfile(app, prefs)
            if (!restored.restored && restored.health != VoiceStorageHealth.ACTIVE_VERIFIED) {
                VoiceSecurityNotifier.notify(app, VoiceSecurityEvent.VOICE_PROFILE_UNAVAILABLE)
            }
            return restored.health
        }
    }
}
