package com.jarvis.assistant.panic

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.admin.DeviceOwnerManager
import com.jarvis.assistant.audio.OwnerVoiceManager
import com.jarvis.assistant.automation.notifications.ArkitakNotificationListenerService
import com.jarvis.assistant.background.JarvisConversationService
import com.jarvis.assistant.background.KeepAlive
import com.jarvis.assistant.data.preferences.AppPreferences
import com.jarvis.assistant.remote.TelegramBridge
import com.jarvis.assistant.remote.TelegramRemote
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

data class ConnectivityRecoveryResult(
    val wifiAttempted: Boolean,
    val wifiEnabledOrRequested: Boolean,
    val isDeviceOwner: Boolean,
    val mobileDataPossible: Boolean = false,
    val note: String
)

/**
 * Central Android coordinator bridging [PanicPolicy.PanicStateMachine], [PanicPinStore],
 * [PanicService], [PanicLockActivity], [PanicOverlayWindow], [DeviceOwnerManager],
 * [ArkitakNotificationListenerService], [TelegramBridge], [SmsCommandReceiver], and [OwnerVoiceManager].
 */
object PanicController {

    private const val TAG = "PanicController"
    val stateMachine = PanicPolicy.PanicStateMachine()

    private val _armedFlow = MutableStateFlow(false)
    val armedFlow: StateFlow<Boolean> = _armedFlow.asStateFlow()

    private val _emergencyActiveFlow = MutableStateFlow(false)
    val emergencyActiveFlow: StateFlow<Boolean> = _emergencyActiveFlow.asStateFlow()

    @Volatile
    var lastConnectivityResult: ConnectivityRecoveryResult? = null
        private set

    private val telegramSessions = ConcurrentHashMap<String, TelegramPanicSession>()

    fun isArmed(): Boolean = stateMachine.isArmed()

    fun isArmed(ctx: Context): Boolean {
        val app = ctx.applicationContext
        if (!stateMachine.isArmed() && PanicPinStore.isArmedPersisted(app)) {
            val now = System.currentTimeMillis()
            val until = PanicPinStore.armedUntilMs(app)
            if (PanicPolicy.isTimedPanicExpired(until, now)) {
                PanicPinStore.setArmedPersisted(app, false)
                _armedFlow.value = false
                return false
            }
            val remaining = if (until > 0L) (until - now).coerceAtLeast(1_000L) else 0L
            stateMachine.arm(ArmSource.LOCAL_OWNER, authorized = true, nowMs = now, durationMs = remaining)
            _armedFlow.value = true
        }
        return stateMachine.isArmed()
    }

    fun isEmergencyWindowActive(): Boolean = stateMachine.isEmergencyWindowActive()

    fun hasPendingTelegramPanicPrompt(chatId: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val key = chatId.trim()
        if (key.isEmpty()) return false
        val session = telegramSessions[key] ?: return false
        if (session.stage == TelegramPanicPromptStage.IDLE) return false
        if (nowMs - session.updatedAtMs > PanicPolicy.TELEGRAM_PROMPT_TIMEOUT_MS) {
            telegramSessions.remove(key)
            return false
        }
        return true
    }

    fun onEmergencyUiVisible() {
        stateMachine.allowEmergencyWindow()
        _emergencyActiveFlow.value = true
        PanicOverlayWindow.suspendForEmergency()
    }

    fun onNonEmergencyWindowVisible(ctx: Context) {
        val app = ctx.applicationContext
        if (!isArmed(app)) return
        if (!stateMachine.isEmergencyWindowActive() || stateMachine.clearEmergencyWindowIfSettled()) {
            _emergencyActiveFlow.value = false
            DeviceOwnerManager.setStatusBarDisabledIfDeviceOwner(app, true)
            DeviceOwnerManager.setKeyguardDisabledIfDeviceOwner(app, true)
            bringPanicUiToFront(app)
        }
    }

    fun restoreIfArmed(ctx: Context) {
        restoreOnBoot(ctx, lockedBoot = false)
    }

    fun restoreOnBoot(ctx: Context, lockedBoot: Boolean) {
        val app = ctx.applicationContext
        if (!PanicPinStore.isArmedPersisted(app)) return

        val bootElapsedMs = SystemClock.elapsedRealtime()
        val now = System.currentTimeMillis()
        val until = PanicPinStore.armedUntilMs(app)
        val totalDur = PanicPinStore.armedDurationMs(app)

        if (PanicPolicy.isTimedPanicExpired(until, now)) {
            Log.i(TAG, "Timed Panic Mode expired while powered off (boot+${bootElapsedMs}ms); disarming cleanly.")
            stateMachine.disarm(DisarmSource.TIMER_EXPIRED, authorized = true, nowMs = now)
            PanicPinStore.setArmedPersisted(app, false)
            _armedFlow.value = false
            DeviceOwnerManager.setStatusBarDisabledIfDeviceOwner(app, false)
            DeviceOwnerManager.setKeyguardDisabledIfDeviceOwner(app, false)
            if (!lockedBoot) {
                restoreDndSuppression(app)
                val label = PanicPolicy.formatDurationLabel(totalDur)
                TelegramBridge.notifyOwner(app, "Panic mode auto-ended after $label (completed while phone was off).")
            }
            return
        }

        val remaining = if (until > 0L) (until - now).coerceAtLeast(1_000L) else 0L
        stateMachine.arm(ArmSource.LOCAL_OWNER, authorized = true, nowMs = now, durationMs = remaining)
        _armedFlow.value = true
        Log.i(TAG, "Panic Mode restored on boot (locked=$lockedBoot, boot+${bootElapsedMs}ms, remainingMs=$remaining)")

        DeviceOwnerManager.setStatusBarDisabledIfDeviceOwner(app, true)
        DeviceOwnerManager.setKeyguardDisabledIfDeviceOwner(app, true)
        applyDndAndNotificationSuppression(app)
        PanicService.start(app)
        bringPanicUiToFront(app)
        if (!lockedBoot) {
            restoreWifiOnArmIfPossible(app)
        }
    }

    /**
     * PART A entry point for Telegram `"panic"` / `"panic <N>"` commands:
     * - If an in-app PIN is already stored: NEVER ask for a raw PIN immediately; instead confirm yes/no.
     * - If no PIN is stored: prompt the owner to set a temporary session PIN via `"set pin <digits>"`.
     * - Never logs or echoes raw PIN digits in any Telegram reply or Logcat.
     */
    fun armFromTelegram(ctx: Context, senderChatId: String, rawCommand: String = "panic"): String {
        val app = ctx.applicationContext
        val linkedChat = TelegramRemote.chatId(app)
        if (!PanicPolicy.isSenderAllowed(senderChatId, linkedChat)) {
            Log.w(TAG, "Rejected panic arm attempt from non-allowlisted chat")
            return "Not authorized: only the linked owner chat can trigger Panic Mode."
        }
        return when (val durRes = PanicPolicy.parsePanicDurationResult(rawCommand)) {
            is DurationParseResult.Invalid -> durRes.reason
            DurationParseResult.Indefinite, is DurationParseResult.Timed -> {
                handleTelegramPanicInput(app, senderChatId, rawCommand)
            }
        }
    }

    /**
     * Processes Telegram `"panic..."` AND follow-up `"yes"` / `"no"` / `"set pin <digits>"` replies
     * strictly for the allowlisted owner chat. Never logs or echoes raw PIN digits.
     */
    fun handlePendingTelegramPanicReply(ctx: Context, senderChatId: String, rawText: String): String? {
        val app = ctx.applicationContext
        val key = senderChatId.trim()
        if (!PanicPolicy.isSenderAllowed(key, TelegramRemote.chatId(app))) {
            telegramSessions.remove(key)
            return null
        }
        if (!hasPendingTelegramPanicPrompt(key) && !PanicPolicy.isPanicArmCommand(rawText)) {
            return null
        }
        return handleTelegramPanicInput(app, key, rawText)
    }

    /**
     * Handles standalone `"set pin <4-12 digits>"` from the allowlisted owner chat (for example after Chat LLM
     * instructed the owner to configure a Panic PIN) without passing PIN digits to any LLM or echoing/logging them.
     */
    fun handleStandaloneSetPinFromTelegram(ctx: Context, senderChatId: String, rawText: String): String? {
        val app = ctx.applicationContext
        val key = senderChatId.trim()
        if (!PanicPolicy.isSenderAllowed(key, TelegramRemote.chatId(app))) return null
        val candidate = PanicPolicy.extractStandaloneSetPinCandidate(rawText) ?: return null
        return when (PanicPinStore.savePinCheckingCollision(app, candidate)) {
            SecretSaveResult.COLLIDES_WITH_OTHER_SECRET ->
                "That PIN/password cannot match your Offline SMS Panic password. Choose a different 4-32 character PIN or password using: set pin <value>"
            SecretSaveResult.INVALID_FORMAT ->
                "Invalid format. Send 4-32 non-space characters (PIN or password), e.g.: set pin <value>"
            SecretSaveResult.SAVED ->
                "Panic PIN saved securely (never logged or echoed). Tell me how long to activate Panic Mode (e.g., 'panic 30 minutes' or 'panic' until disarmed)."
        }
    }

    private fun handleTelegramPanicInput(app: Context, senderChatId: String, rawInput: String): String {
        val key = senderChatId.trim()
        val now = System.currentTimeMillis()
        val existing = telegramSessions[key] ?: TelegramPanicSession()
        val hasPin = PanicPinStore.hasPin(app)
        val (nextSession, decision) = PanicPolicy.stepTelegramPanicCommand(
            session = existing,
            hasExistingPin = hasPin,
            rawInput = rawInput,
            nowMs = now
        )

        if (nextSession.stage == TelegramPanicPromptStage.IDLE) {
            telegramSessions.remove(key)
        } else {
            telegramSessions[key] = nextSession
        }

        return when (decision) {
            is TelegramPanicDecision.AskUseExistingPin -> {
                val durNote = if (decision.durationMs > 0L) {
                    " (for ${PanicPolicy.formatDurationLabel(decision.durationMs)})"
                } else {
                    ""
                }
                "An in-app PIN is already set$durNote. Use that PIN to disarm? Reply yes/no."
            }
            is TelegramPanicDecision.PromptForTempPin -> {
                if (decision.noExistingPin) {
                    "No in-app Panic PIN/password is set yet. Send a temporary 4-32 character PIN or password for this session using: set pin <value> (never logged or echoed)."
                } else {
                    "Send a temporary 4-32 character PIN or password for this session using: set pin <value> (it replaces the disarm slot using the same salted-hash vault and is never logged or echoed)."
                }
            }
            TelegramPanicDecision.PromptYesNo ->
                "Please reply yes or no (or send cancel)."
            TelegramPanicDecision.InvalidPinFormat ->
                "Invalid format. Send 4-32 non-space characters, e.g.: set pin <value>"
            TelegramPanicDecision.Cancelled ->
                "Panic arm cancelled."
            is TelegramPanicDecision.ArmWithExistingPin -> {
                armAndSummarizeForTelegram(
                    app = app,
                    source = ArmSource.TELEGRAM_OWNER,
                    durationMs = decision.durationMs,
                    tempPinSession = false,
                    prefix = null
                )
            }
            is TelegramPanicDecision.SaveTempPinAndArm -> {
                when (PanicPinStore.savePinCheckingCollision(app, decision.newPin)) {
                    SecretSaveResult.COLLIDES_WITH_OTHER_SECRET -> {
                        telegramSessions[key] = TelegramPanicSession(
                            stage = TelegramPanicPromptStage.AWAITING_NEW_PIN,
                            requestedDurationMs = decision.durationMs,
                            updatedAtMs = System.currentTimeMillis()
                        )
                        "That PIN/password cannot match your Offline SMS Panic password. Choose a different 4-32 character secret: set pin <value>"
                    }
                    SecretSaveResult.INVALID_FORMAT -> {
                        telegramSessions[key] = TelegramPanicSession(
                            stage = TelegramPanicPromptStage.AWAITING_NEW_PIN,
                            requestedDurationMs = decision.durationMs,
                            updatedAtMs = System.currentTimeMillis()
                        )
                        "Invalid format. Send 4-32 non-space characters: set pin <value>"
                    }
                    SecretSaveResult.SAVED -> {
                        // CRITICAL: NEVER echo the raw PIN digits in reply or logs.
                        armAndSummarizeForTelegram(
                            app = app,
                            source = ArmSource.TELEGRAM_OWNER,
                            durationMs = decision.durationMs,
                            tempPinSession = true,
                            prefix = "PIN set."
                        )
                    }
                }
            }
            TelegramPanicDecision.PassThrough ->
                "To activate Panic Mode, specify a duration (e.g., 'panic 10' for 10 minutes or 'panic' until disarmed), or send 'disarm' to turn it off."
        }
    }

    private fun armAndSummarizeForTelegram(
        app: Context,
        source: ArmSource,
        durationMs: Long,
        tempPinSession: Boolean,
        prefix: String?
    ): String {
        val now = System.currentTimeMillis()
        if (!stateMachine.arm(source, authorized = true, nowMs = now, durationMs = durationMs)) {
            return "Could not arm Panic Mode."
        }
        onArmedTransition(app, now, durationMs, tempPinSession)
        val durLine = if (durationMs > 0L) {
            "Auto-ends in ${PanicPolicy.formatDurationLabel(durationMs)} unless disarmed earlier."
        } else {
            "Stays armed until disarmed via PIN, strict owner voice, or Telegram 'disarm'."
        }
        val wifiLine = lastConnectivityResult?.note?.let { " Connectivity: $it." }.orEmpty()
        return buildString {
            if (!prefix.isNullOrBlank()) {
                append(prefix)
                append(" ")
            }
            append("Panic mode activated. $durLine Live status and location tracking started.$wifiLine Send 'disarm' to turn it off.")
        }
    }

    fun armLocally(ctx: Context, durationMs: Long = 0L, source: ArmSource = ArmSource.LOCAL_OWNER): Pair<Boolean, String> {
        val app = ctx.applicationContext
        if (!PanicPinStore.hasPin(app)) {
            return false to "No owner Panic PIN is set yet. Ask the owner to set a PIN in ARKITAK Settings or reply 'set pin <4-12 digits>' in Telegram first."
        }
        val now = System.currentTimeMillis()
        stateMachine.arm(source, authorized = true, nowMs = now, durationMs = durationMs)
        onArmedTransition(app, now, durationMs, tempPinSession = false)
        val suffix = if (durationMs > 0L) " for ${PanicPolicy.formatDurationLabel(durationMs)}" else " (until disarmed)"
        return true to "Panic Mode activated$suffix."
    }

    fun armFromOfflineSms(ctx: Context, durationMs: Long = 0L): Boolean {
        val app = ctx.applicationContext
        val now = System.currentTimeMillis()
        if (!stateMachine.arm(ArmSource.OFFLINE_SMS, authorized = true, nowMs = now, durationMs = durationMs)) {
            return false
        }
        onArmedTransition(app, now, durationMs, tempPinSession = false)
        return true
    }

    fun disarmByTelegram(ctx: Context, senderChatId: String): String {
        val app = ctx.applicationContext
        val linkedChat = TelegramRemote.chatId(app)
        val authorized = PanicPolicy.isSenderAllowed(senderChatId, linkedChat)
        if (!authorized) {
            Log.w(TAG, "Rejected panic disarm attempt from non-allowlisted chat")
            return "Not authorized: only the linked owner chat can disarm Panic Mode."
        }
        telegramSessions.remove(senderChatId.trim())
        val wasArmed = stateMachine.isArmed() || PanicPinStore.isArmedPersisted(app)
        stateMachine.disarm(DisarmSource.TELEGRAM_OWNER, authorized = true)
        onDisarmedTransition(app)
        return if (wasArmed) {
            "Panic mode disarmed. Overlay, lock screen, and live tracking stopped."
        } else {
            "Panic mode is already disarmed."
        }
    }

    fun disarmOnTimerExpiry(ctx: Context) {
        val app = ctx.applicationContext
        val totalDur = PanicPinStore.armedDurationMs(app).takeIf { it > 0L }
            ?: stateMachine.armedDurationMs()
        if (!stateMachine.isArmed() && !PanicPinStore.isArmedPersisted(app)) return
        stateMachine.disarm(DisarmSource.TIMER_EXPIRED, authorized = true)
        onDisarmedTransition(app)
        val durLabel = PanicPolicy.formatDurationLabel(totalDur)
        TelegramBridge.notifyOwner(app, "Panic mode auto-ended after $durLabel.")
    }

    fun remainingPinLockoutMs(ctx: Context, nowMs: Long = System.currentTimeMillis()): Long {
        val app = ctx.applicationContext
        val persistedUntil = PanicPinStore.pinLockedUntilMs(app)
        val persistedRem = if (persistedUntil > nowMs) persistedUntil - nowMs else 0L
        val machineRem = stateMachine.pinCooldownRemainingMs(nowMs)
        return maxOf(persistedRem, machineRem)
    }

    fun formatPinLockoutWarning(waitMs: Long): String {
        val totalSecs = ((waitMs + 999L) / 1000L).coerceAtLeast(1L)
        val mins = totalSecs / 60L
        val secs = totalSecs % 60L
        val mmss = String.format(Locale.US, "%02d:%02d", mins, secs)
        return "Warning: PIN option disabled for 30 minutes after 5 wrong attempts. Try again in $mmss or use Voice/Telegram."
    }

    fun attemptPinDisarm(
        ctx: Context,
        enteredPin: String,
        nowMs: Long = System.currentTimeMillis()
    ): Pair<Boolean, String> {
        val app = ctx.applicationContext
        val waitMs = remainingPinLockoutMs(app, nowMs)
        if (waitMs > 0L) {
            return false to formatPinLockoutWarning(waitMs)
        }
        val clean = enteredPin.trim()
        if (clean.isEmpty()) {
            return false to "Warning: Enter your owner PIN or password."
        }
        val ok = PanicPinStore.verifyPin(app, clean)
        if (!ok) {
            stateMachine.recordFailedPin(nowMs)
            val (count, lockedUntil) = PanicPinStore.recordFailedPinAttempt(app, nowMs)
            return if (lockedUntil > nowMs) {
                TelegramBridge.notifyOwner(
                    app,
                    "ARKITAK Panic Security Alert: $count wrong PIN/password attempts. On-screen PIN option disabled for 30 minutes."
                )
                false to "Warning: Wrong PIN/password (5/5). PIN option is now disabled for 30 minutes."
            } else {
                val cycleCount = ((count - 1) % PanicPolicy.PIN_COOLDOWN_THRESHOLD) + 1
                val left = PanicPolicy.PIN_COOLDOWN_THRESHOLD - cycleCount
                false to "Warning: Wrong PIN/password ($cycleCount/${PanicPolicy.PIN_COOLDOWN_THRESHOLD}). $left attempt(s) left before 30-min PIN lockout."
            }
        }
        PanicPinStore.clearPinLockout(app)
        stateMachine.disarm(DisarmSource.PIN, authorized = true, nowMs = nowMs)
        onDisarmedTransition(app)
        TelegramBridge.notifyOwner(app, "ARKITAK Panic Mode DISARMED via owner PIN.")
        return true to "Disarmed"
    }

    fun verifyVoiceSampleAndDisarm(ctx: Context, pcmAudio: ByteArray): Pair<Boolean, String> {
        val app = ctx.applicationContext
        val prefs = try {
            JarvisApp.instance.preferences
        } catch (_: Throwable) {
            AppPreferences(app)
        }
        val avail = com.jarvis.assistant.audio.auth.VoiceSecurityGate.checkAvailability(app, prefs)
        if (!avail.allowed) {
            return false to avail.message
        }
        if (!prefs.hasOwnerVoiceProfile()) {
            return false to "Owner voice profile not enrolled. Use PIN or Telegram disarm."
        }
        val vec = OwnerVoiceManager.extractSpeakerVector(pcmAudio)
            ?: return false to "Voice not clear enough. Speak again or use PIN."
        val spoof = com.jarvis.assistant.audio.auth.VoiceAntiSpoofingEngine.analyzeLiveAudio(pcmAudio, vec, recordHistory = true)
        if (!spoof.passed) {
            com.jarvis.assistant.audio.auth.VoiceSecurityNotifier.notify(
                app,
                com.jarvis.assistant.audio.auth.VoiceSecurityEvent.SUSPICIOUS_OR_REPLAY_DETECTED,
                "Panic disarm spoof rejected: ${spoof.message}"
            )
            return false to "Suspicious or recorded audio detected. Use PIN or Telegram disarm."
        }
        val match = OwnerVoiceManager.verifySpeakerVector(vec, prefs, wake = false)
        val vault = com.jarvis.assistant.audio.auth.VoiceCryptoStore.loadVerifiedVault(app)
        val anchorDist = vault?.primaryOwner?.let { OwnerVoiceManager.calculateCosineDistance(vec, it.anchorEmbedding) } ?: match.distance
        val strictOk = PanicPolicy.isStrictVoiceMatch(
            hasProfile = true,
            hasExtractedVector = match.hasExtractedVector,
            distance = match.distance,
            effectiveThreshold = OwnerVoiceManager.effectiveThreshold(prefs),
            strictConstant = OwnerVoiceManager.STRICT_THRESHOLD,
            ageMs = 0L
        ) && anchorDist <= OwnerVoiceManager.SENSITIVE_ANCHOR_MAX_DISTANCE
        if (!strictOk) {
            com.jarvis.assistant.audio.auth.VoiceSecurityGate.recordAuthResult(app, false, "Panic disarm voice mismatch d=${match.distance}")
            com.jarvis.assistant.audio.auth.VoiceSecurityNotifier.notify(
                app,
                com.jarvis.assistant.audio.auth.VoiceSecurityEvent.UNAUTHORIZED_PROTECTED_ACTION,
                "Rejected Panic Mode voice disarm attempt."
            )
            Log.w(TAG, "Panic voice disarm rejected (distance=${match.distance}, anchor=$anchorDist)")
            return false to "Rejected"
        }
        com.jarvis.assistant.audio.auth.VoiceSecurityGate.recordAuthResult(app, true)
        stateMachine.disarm(DisarmSource.STRICT_OWNER_VOICE, authorized = true)
        onDisarmedTransition(app)
        TelegramBridge.notifyOwner(app, "ARKITAK Panic Mode DISARMED via strict owner voice.")
        return true to "Disarmed"
    }

    /**
     * Voice assistant tool handler (`panic_mode`).
     * Supports arming locally (`action="arm"`, optional `duration_minutes`) only when an owner PIN is set,
     * and reading status. Disarming through unauthenticated chat/tool is never bypassed; voice disarm runs
     * strictly through `PanicScreenView`'s biometric sample verification (`verifyVoiceSampleAndDisarm`).
     */
    fun handleVoiceTool(ctx: Context, args: JSONObject): JSONObject {
        val app = ctx.applicationContext
        return when (val action = args.optString("action", "status").trim().lowercase(Locale.ROOT)) {
            "arm", "on" -> {
                val prefs = try { JarvisApp.instance.preferences } catch (_: Throwable) { AppPreferences(app) }
                val avail = com.jarvis.assistant.audio.auth.VoiceSecurityGate.checkAvailability(app, prefs)
                if (!avail.allowed) {
                    return JSONObject().put("success", false).put("message", avail.message)
                }
                val mins = args.optInt("duration_minutes", 0)
                val durMs = if (mins > 0) {
                    (mins.toLong() * 60_000L).coerceIn(PanicPolicy.MIN_PANIC_DURATION_MS, PanicPolicy.MAX_PANIC_DURATION_MS)
                } else {
                    0L
                }
                val src = if (com.jarvis.assistant.background.SilentTaskPolicy.isSilentTaskActive) {
                    ArmSource.TELEGRAM_OWNER
                } else {
                    ArmSource.LOCAL_OWNER
                }
                val (ok, msg) = armLocally(app, durMs, source = src)
                JSONObject().put("success", ok).put("message", msg)
            }
            "status" -> {
                val armed = isArmed(app)
                val until = PanicPinStore.armedUntilMs(app)
                val remMin = if (armed && until > System.currentTimeMillis()) {
                    ((until - System.currentTimeMillis() + 59_999L) / 60_000L).coerceAtLeast(1L)
                } else 0L
                val desc = when {
                    !armed -> "Panic Mode is disarmed."
                    remMin > 0L -> "Panic Mode is ARMED (auto-ends in about $remMin minute(s))."
                    else -> "Panic Mode is ARMED (until manually disarmed)."
                }
                JSONObject().put("success", true).put("armed", armed).put("message", desc)
            }
            else -> JSONObject()
                .put("success", false)
                .put("message", "Action '$action' is not permitted via assistant tool; use the lock-screen PIN, Verify Owner Voice button, or Telegram 'disarm'.")
        }
    }

    fun declaration(): JSONObject = JSONObject()
        .put("name", "panic_mode")
        .put(
            "description",
            "Activates or checks ARKITAK anti-theft Panic Mode for the owner (for example 'panic mode on' or 'panic mode on for 10 minutes'). " +
                "Requires an owner Panic PIN to be configured in Settings first. " +
                "Disarming is never performed via this tool; disarm uses the on-device PIN, the Panic screen Verify Owner Voice button, or linked Telegram 'disarm'."
        )
        .put(
            "parameters",
            JSONObject()
                .put("type", "OBJECT")
                .put(
                    "properties",
                    JSONObject()
                        .put(
                            "action",
                            JSONObject().put("type", "STRING").put("description", "arm or status")
                        )
                        .put(
                            "duration_minutes",
                            JSONObject().put("type", "INTEGER").put("description", "Optional auto-disarm duration in minutes (omit or 0 for indefinite)")
                        )
                )
        )

    fun launchEmergencyDialer(ctx: Context) {
        val app = ctx.applicationContext
        stateMachine.allowEmergencyWindow()
        _emergencyActiveFlow.value = true
        PanicOverlayWindow.suspendForEmergency()
        DeviceOwnerManager.setStatusBarDisabledIfDeviceOwner(app, false)
        if (ctx is PanicLockActivity) {
            DeviceOwnerManager.exitLockTaskSafely(ctx)
            if (!ctx.isFinishing) {
                try { ctx.finish() } catch (_: Throwable) {}
            }
        }
        val resumed = try { JarvisApp.instance.currentResumedActivity } catch (_: Throwable) { null }
        if (resumed is PanicLockActivity && resumed !== ctx) {
            DeviceOwnerManager.exitLockTaskSafely(resumed)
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

    /**
     * PART E: Best-effort connectivity restore when Panic Mode arms:
     * - Wi-Fi: calls `WifiManager.setWifiEnabled(true)`, which succeeds when Device Owner (or < API 29)
     *   and returns `false` cleanly on stock non-DO Android 10+.
     * - Mobile data: genuinely NOT POSSIBLE on non-system/non-carrier Android (`MODIFY_PHONE_STATE` required).
     */
    @Suppress("DEPRECATION")
    fun restoreWifiOnArmIfPossible(ctx: Context): ConnectivityRecoveryResult {
        val app = ctx.applicationContext
        val isDo = DeviceOwnerManager.isDeviceOwnerApp(app)
        val wm = app.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        if (wm == null) {
            val res = ConnectivityRecoveryResult(
                wifiAttempted = false,
                wifiEnabledOrRequested = false,
                isDeviceOwner = isDo,
                note = "WifiManager unavailable; mobile data toggle requires system privileges (not possible)"
            )
            lastConnectivityResult = res
            return res
        }
        val alreadyOn = try { wm.isWifiEnabled } catch (_: Throwable) { false }
        if (alreadyOn) {
            val res = ConnectivityRecoveryResult(
                wifiAttempted = false,
                wifiEnabledOrRequested = true,
                isDeviceOwner = isDo,
                note = "Wi-Fi already ON (mobile data cannot be toggled by apps)"
            )
            lastConnectivityResult = res
            return res
        }
        val enabledResult = try {
            wm.setWifiEnabled(true)
        } catch (t: Throwable) {
            Log.w(TAG, "setWifiEnabled(true) threw ${t.javaClass.simpleName}: ${t.message}")
            false
        }
        Log.i(TAG, "Wi-Fi enable attempt during Panic arm -> result=$enabledResult (deviceOwner=$isDo, sdk=${Build.VERSION.SDK_INT})")
        val note = if (enabledResult) {
            if (isDo) "Wi-Fi enable requested via Device Owner" else "Wi-Fi enable requested"
        } else {
            "Wi-Fi toggle blocked by Android 10+ (requires Device Owner); mobile data cannot be toggled"
        }
        val res = ConnectivityRecoveryResult(
            wifiAttempted = true,
            wifiEnabledOrRequested = enabledResult,
            isDeviceOwner = isDo,
            note = note
        )
        lastConnectivityResult = res
        return res
    }

    private fun applyDndAndNotificationSuppression(app: Context) {
        try {
            ArkitakNotificationListenerService.cancelAllNonSelfOnPanic(app)
        } catch (_: Throwable) {}
        try {
            val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (nm.isNotificationPolicyAccessGranted) {
                if (PanicPinStore.previousDndFilter(app) < 0) {
                    PanicPinStore.setPreviousDndFilter(app, nm.currentInterruptionFilter)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    val curPolicy = nm.notificationPolicy
                    if (PanicPinStore.previousDndSuppressedEffects(app) < 0 && curPolicy != null) {
                        PanicPinStore.setPreviousDndSuppressedEffects(app, curPolicy.suppressedVisualEffects)
                    }
                    val suppressAllVisuals =
                        NotificationManager.Policy.SUPPRESSED_EFFECT_FULL_SCREEN_INTENT or
                            NotificationManager.Policy.SUPPRESSED_EFFECT_LIGHTS or
                            NotificationManager.Policy.SUPPRESSED_EFFECT_PEEK or
                            NotificationManager.Policy.SUPPRESSED_EFFECT_STATUS_BAR or
                            NotificationManager.Policy.SUPPRESSED_EFFECT_BADGE or
                            NotificationManager.Policy.SUPPRESSED_EFFECT_AMBIENT or
                            NotificationManager.Policy.SUPPRESSED_EFFECT_NOTIFICATION_LIST or
                            NotificationManager.Policy.SUPPRESSED_EFFECT_SCREEN_ON
                    val strictPolicy = NotificationManager.Policy(
                        curPolicy?.priorityCategories ?: 0,
                        curPolicy?.priorityCallSenders ?: NotificationManager.Policy.PRIORITY_SENDERS_STARRED,
                        curPolicy?.priorityMessageSenders ?: NotificationManager.Policy.PRIORITY_SENDERS_STARRED,
                        suppressAllVisuals
                    )
                    try {
                        nm.notificationPolicy = strictPolicy
                    } catch (pt: Throwable) {
                        Log.w(TAG, "Failed setting strict DND visual policy: ${pt.message}")
                    }
                }
                nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALARMS)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed enabling DND during Panic: ${t.message}")
        }
    }

    private fun restoreDndSuppression(app: Context) {
        try {
            val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            val prevEffects = PanicPinStore.previousDndSuppressedEffects(app)
            if (prevEffects >= 0) {
                PanicPinStore.setPreviousDndSuppressedEffects(app, -1)
                if (nm != null && nm.isNotificationPolicyAccessGranted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    val cur = nm.notificationPolicy
                    val restored = NotificationManager.Policy(
                        cur?.priorityCategories ?: 0,
                        cur?.priorityCallSenders ?: NotificationManager.Policy.PRIORITY_SENDERS_ANY,
                        cur?.priorityMessageSenders ?: NotificationManager.Policy.PRIORITY_SENDERS_ANY,
                        prevEffects
                    )
                    try {
                        nm.notificationPolicy = restored
                    } catch (_: Throwable) {}
                }
            }
            val prev = PanicPinStore.previousDndFilter(app)
            if (prev >= 0) {
                PanicPinStore.setPreviousDndFilter(app, -1)
                if (nm != null && nm.isNotificationPolicyAccessGranted) {
                    nm.setInterruptionFilter(prev)
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed restoring previous DND filter: ${t.message}")
        }
    }

    private fun onArmedTransition(app: Context, nowMs: Long, durationMs: Long, tempPinSession: Boolean) {
        val untilMs = if (durationMs > 0L) nowMs + durationMs else 0L
        PanicPinStore.setArmedPersisted(
            app,
            armed = true,
            atMs = nowMs,
            untilMs = untilMs,
            durationMs = durationMs,
            tempPinSession = tempPinSession
        )
        _armedFlow.value = true
        // Stop active voice session so mic hardware is free for strict voice disarm and assistant cannot act while locked.
        try {
            if (JarvisConversationService.isServiceRunning()) {
                app.stopService(Intent(app, JarvisConversationService::class.java))
            }
        } catch (_: Throwable) {}
        applyDndAndNotificationSuppression(app)
        DeviceOwnerManager.setStatusBarDisabledIfDeviceOwner(app, true)
        DeviceOwnerManager.setKeyguardDisabledIfDeviceOwner(app, true)
        DeviceOwnerManager.setSafeBootDisabledIfDeviceOwner(app, true)
        restoreWifiOnArmIfPossible(app)
        PanicService.start(app)
        bringPanicUiToFront(app)
    }

    private fun onDisarmedTransition(app: Context) {
        PanicPinStore.setArmedPersisted(app, false)
        PanicPinStore.clearPinLockout(app)
        _emergencyActiveFlow.value = false
        _armedFlow.value = false
        DeviceOwnerManager.setStatusBarDisabledIfDeviceOwner(app, false)
        DeviceOwnerManager.setKeyguardDisabledIfDeviceOwner(app, false)
        DeviceOwnerManager.setSafeBootDisabledIfDeviceOwner(app, false)
        restoreDndSuppression(app)
        PanicOverlayWindow.dismiss()
        PanicService.stop(app)
        try {
            KeepAlive.ensureRunning(app, "panic-disarm")
        } catch (_: Throwable) {}
    }
}
