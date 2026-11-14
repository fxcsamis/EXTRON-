package com.jarvis.assistant.panic

import android.content.Context
import android.content.Intent
import android.util.Log
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.audio.OwnerVoiceManager
import com.jarvis.assistant.background.JarvisConversationService
import com.jarvis.assistant.background.KeepAlive
import com.jarvis.assistant.remote.TelegramBridge
import com.jarvis.assistant.remote.TelegramRemote
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Central Android coordinator bridging [PanicPolicy.PanicStateMachine], [PanicPinStore],
 * [PanicService], [PanicLockActivity], [PanicOverlayWindow], [TelegramBridge], and [OwnerVoiceManager].
 */
object PanicController {

    private const val TAG = "PanicController"
    val stateMachine = PanicPolicy.PanicStateMachine()

    private val _armedFlow = MutableStateFlow(false)
    val armedFlow: StateFlow<Boolean> = _armedFlow.asStateFlow()

    private val _emergencyActiveFlow = MutableStateFlow(false)
    val emergencyActiveFlow: StateFlow<Boolean> = _emergencyActiveFlow.asStateFlow()

    fun isArmed(): Boolean = stateMachine.isArmed()

    fun isArmed(ctx: Context): Boolean {
        if (!stateMachine.isArmed() && PanicPinStore.isArmedPersisted(ctx)) {
            stateMachine.arm(ArmSource.LOCAL_OWNER, authorized = true)
            _armedFlow.value = true
        }
        return stateMachine.isArmed()
    }

    fun isEmergencyWindowActive(): Boolean = stateMachine.isEmergencyWindowActive()

    fun onEmergencyUiVisible() {
        stateMachine.allowEmergencyWindow()
        _emergencyActiveFlow.value = true
        PanicOverlayWindow.suspendForEmergency()
    }

    fun onNonEmergencyWindowVisible(ctx: Context) {
        if (!stateMachine.isArmed()) return
        if (!stateMachine.isEmergencyWindowActive() || stateMachine.clearEmergencyWindowIfSettled()) {
            _emergencyActiveFlow.value = false
            bringPanicUiToFront(ctx)
        }
    }

    fun restoreIfArmed(ctx: Context) {
        val app = ctx.applicationContext
        if (PanicPinStore.isArmedPersisted(app)) {
            stateMachine.arm(ArmSource.LOCAL_OWNER, authorized = true)
            _armedFlow.value = true
            PanicService.start(app)
            bringPanicUiToFront(app)
        }
    }

    fun armFromTelegram(ctx: Context, senderChatId: String): String {
        val app = ctx.applicationContext
        val linkedChat = TelegramRemote.chatId(app)
        val authorized = PanicPolicy.isSenderAllowed(senderChatId, linkedChat)
        if (!authorized) {
            Log.w(TAG, "Rejected panic arm attempt from non-allowlisted chat")
            return "Not authorized: only the linked owner chat can trigger Panic Mode."
        }
        if (!stateMachine.arm(ArmSource.TELEGRAM_OWNER, authorized = true)) {
            return "Could not arm Panic Mode."
        }
        onArmedTransition(app)
        val pinStatus = if (PanicPinStore.hasPin(app)) {
            "Owner PIN is set."
        } else {
            "Note: no Panic PIN is saved yet; use 'disarm' here or enrolled strict owner voice to unlock."
        }
        return "Panic mode activated. Live status and location tracking started. $pinStatus Send 'disarm' to turn it off."
    }

    fun armLocally(ctx: Context): Pair<Boolean, String> {
        val app = ctx.applicationContext
        if (!PanicPinStore.hasPin(app)) {
            return false to "Set an owner Panic PIN first before arming locally."
        }
        stateMachine.arm(ArmSource.LOCAL_OWNER, authorized = true)
        onArmedTransition(app)
        return true to "Panic Mode activated."
    }

    fun disarmByTelegram(ctx: Context, senderChatId: String): String {
        val app = ctx.applicationContext
        val linkedChat = TelegramRemote.chatId(app)
        val authorized = PanicPolicy.isSenderAllowed(senderChatId, linkedChat)
        if (!authorized) {
            Log.w(TAG, "Rejected panic disarm attempt from non-allowlisted chat")
            return "Not authorized: only the linked owner chat can disarm Panic Mode."
        }
        val wasArmed = stateMachine.isArmed() || PanicPinStore.isArmedPersisted(app)
        stateMachine.disarm(DisarmSource.TELEGRAM_OWNER, authorized = true)
        onDisarmedTransition(app)
        return if (wasArmed) {
            "Panic mode disarmed. Overlay, lock screen, and live tracking stopped."
        } else {
            "Panic mode is already disarmed."
        }
    }

    fun attemptPinDisarm(ctx: Context, enteredPin: String): Pair<Boolean, String> {
        val app = ctx.applicationContext
        val now = System.currentTimeMillis()
        val waitMs = stateMachine.pinCooldownRemainingMs(now)
        if (waitMs > 0L) {
            val secs = ((waitMs + 999L) / 1000L).coerceAtLeast(1L)
            return false to "Rejected. Wait ${secs}s."
        }
        val ok = PanicPinStore.verifyPin(app, enteredPin)
        if (!ok) {
            stateMachine.recordFailedPin(now)
            return false to "Rejected"
        }
        stateMachine.disarm(DisarmSource.PIN, authorized = true, nowMs = now)
        onDisarmedTransition(app)
        TelegramBridge.notifyOwner(app, "ARKITAK Panic Mode DISARMED via owner PIN.")
        return true to "Disarmed"
    }

    fun verifyVoiceSampleAndDisarm(ctx: Context, pcmAudio: ByteArray): Pair<Boolean, String> {
        val app = ctx.applicationContext
        val prefs = try {
            JarvisApp.instance.preferences
        } catch (_: Throwable) {
            return false to "Voice service unavailable. Use PIN or Telegram disarm."
        }
        if (!prefs.hasOwnerVoiceProfile()) {
            return false to "Owner voice profile not enrolled. Use PIN or Telegram disarm."
        }
        val vec = OwnerVoiceManager.extractSpeakerVector(pcmAudio)
            ?: return false to "Voice not clear enough. Speak again or use PIN."
        val match = OwnerVoiceManager.verifySpeakerVector(vec, prefs, wake = false)
        val strictOk = PanicPolicy.isStrictVoiceMatch(
            hasProfile = true,
            hasExtractedVector = match.hasExtractedVector,
            distance = match.distance,
            effectiveThreshold = OwnerVoiceManager.effectiveThreshold(prefs),
            strictConstant = OwnerVoiceManager.STRICT_THRESHOLD,
            ageMs = 0L
        )
        if (!strictOk) {
            Log.w(TAG, "Panic voice disarm rejected (distance=${match.distance})")
            return false to "Rejected"
        }
        stateMachine.disarm(DisarmSource.STRICT_OWNER_VOICE, authorized = true)
        onDisarmedTransition(app)
        TelegramBridge.notifyOwner(app, "ARKITAK Panic Mode DISARMED via strict owner voice.")
        return true to "Disarmed"
    }

    fun launchEmergencyDialer(ctx: Context) {
        val app = ctx.applicationContext
        stateMachine.allowEmergencyWindow()
        _emergencyActiveFlow.value = true
        PanicOverlayWindow.suspendForEmergency()
        if (ctx is PanicLockActivity) {
            com.jarvis.assistant.admin.DeviceOwnerManager.exitLockTaskSafely(ctx)
            if (!ctx.isFinishing) {
                try { ctx.finish() } catch (_: Throwable) {}
            }
        }
        val resumed = try { JarvisApp.instance.currentResumedActivity } catch (_: Throwable) { null }
        if (resumed is PanicLockActivity && resumed !== ctx) {
            com.jarvis.assistant.admin.DeviceOwnerManager.exitLockTaskSafely(resumed)
            if (!resumed.isFinishing) {
                try { resumed.finish() } catch (_: Throwable) {}
            }
        }

        try {
            val pm = app.packageManager
            val emergencyIntent = Intent("com.android.phone.EmergencyDialer.DIAL").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val chosen = if (emergencyIntent.resolveActivity(pm) != null) {
                emergencyIntent
            } else {
                Intent(Intent.ACTION_DIAL).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            app.startActivity(chosen)
        } catch (e: Throwable) {
            Log.w(TAG, "EmergencyDialer intent failed, falling back to ACTION_DIAL: ${e.message}")
            try {
                app.startActivity(Intent(Intent.ACTION_DIAL).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: Throwable) {}
        }
    }

    fun bringPanicUiToFront(ctx: Context) {
        if (!stateMachine.isArmed() || stateMachine.isEmergencyWindowActive()) return
        _emergencyActiveFlow.value = false
        val app = ctx.applicationContext
        PanicLockActivity.launch(app)
        PanicOverlayWindow.resumeAfterEmergency(app)
    }

    private fun onArmedTransition(app: Context) {
        PanicPinStore.setArmedPersisted(app, true, System.currentTimeMillis())
        _armedFlow.value = true
        // Stop active voice session so mic hardware is free for strict voice disarm and assistant cannot act while locked.
        try {
            if (JarvisConversationService.isServiceRunning()) {
                app.stopService(Intent(app, JarvisConversationService::class.java))
            }
        } catch (_: Throwable) {}
        PanicService.start(app)
        bringPanicUiToFront(app)
    }

    private fun onDisarmedTransition(app: Context) {
        PanicPinStore.setArmedPersisted(app, false)
        _emergencyActiveFlow.value = false
        _armedFlow.value = false
        PanicOverlayWindow.dismiss()
        PanicService.stop(app)
        try {
            KeepAlive.ensureRunning(app, "panic-disarm")
        } catch (_: Throwable) {}
    }
}
