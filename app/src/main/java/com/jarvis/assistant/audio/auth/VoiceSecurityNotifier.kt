package com.jarvis.assistant.audio.auth

import android.content.Context
import android.util.Log
import com.jarvis.assistant.chat.ChatLlm
import com.jarvis.assistant.remote.TelegramBridge
import com.jarvis.assistant.remote.TelegramRemote
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

enum class VoiceSecurityEvent {
    VOICE_TRAINING_STARTED,
    VOICE_TRAINING_COMPLETE,
    VOICE_LOCK_ACTIVATED,
    VOICE_LOCK_RESET,
    REPEATED_FAILED_AUTH,
    SUSPICIOUS_OR_REPLAY_DETECTED,
    UNAUTHORIZED_PROTECTED_ACTION,
    VOICE_PROFILE_UNAVAILABLE,
    SD_CARD_REMOVED,
    SD_CARD_RESTORED,
    BACKUP_CARD_REGISTERED
}

data class SecurityAlertRecord(
    val event: VoiceSecurityEvent,
    val message: String,
    val timestampMs: Long = System.currentTimeMillis()
)

/**
 * Delivers security notifications to the owner's linked Telegram chat via the Chat LLM (LLM #2),
 * strictly preserving Two-LLM separation (Main LLM never composes or takes over Telegram alerts).
 * Falls back cleanly to exact deterministic security messages when Chat LLM is offline or unconfigured.
 */
object VoiceSecurityNotifier {
    private const val TAG = "VoiceSecurityNotifier"
    const val MSG_SD_CARD_REMOVED = "SD card removed, voice lock inactive."
    const val MSG_PROFILE_UNAVAILABLE =
        "Voice profile unavailable. Please insert your registered SD card or restore your authorized voice profile."
    const val MSG_TRAINING_COMPLETE = "Voice training complete, My King."

    private val SYSTEM_PROMPT =
        "You are ARKITAK's Chat LLM Telegram security reporter (developed by ${com.jarvis.assistant.security.DeveloperInfo.DEVELOPER_BRAND}, " +
            "owner ${com.jarvis.assistant.security.DeveloperInfo.OWNER_FULL_NAME} / ${com.jarvis.assistant.security.DeveloperInfo.OWNER_ALIAS}). " +
            "Address the user respectfully as My King. " +
            "Write ONE crisp, factual 1-2 sentence security alert in English summarizing the event provided. " +
            "You MUST include any required exact status phrase verbatim when specified. " +
            "Never invent permissions, actions, or claims that did not happen."

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val historyLock = Any()
    private val recentAlerts = ArrayDeque<SecurityAlertRecord>()

    @Volatile var testSink: ((VoiceSecurityEvent, String) -> Unit)? = null

    fun notify(
        ctx: Context,
        event: VoiceSecurityEvent,
        details: String = "",
        useChatLlmPolish: Boolean = true
    ) {
        val app = ctx.applicationContext
        val mandatoryExact = when (event) {
            VoiceSecurityEvent.SD_CARD_REMOVED -> MSG_SD_CARD_REMOVED
            VoiceSecurityEvent.VOICE_PROFILE_UNAVAILABLE -> MSG_PROFILE_UNAVAILABLE
            VoiceSecurityEvent.VOICE_TRAINING_COMPLETE -> MSG_TRAINING_COMPLETE
            else -> null
        }
        val fallbackText = buildDeterministicMessage(event, details)
        recordAlert(event, fallbackText)

        // Dispatch synchronously to test sink or asynchronously through ChatLlm -> TelegramBridge
        testSink?.invoke(event, fallbackText)

        if (!TelegramRemote.isLinked(app) || !TelegramRemote.isEnabled(app)) return

        scope.launch {
            val composed = if (useChatLlmPolish && ChatLlm.isConfigured(app)) {
                val prompt = buildString {
                    append("Security Event: ").append(event.name)
                    if (details.isNotBlank()) append("\nDetails: ").append(details.take(240))
                    if (mandatoryExact != null) append("\nRequired verbatim phrase to keep intact: \"").append(mandatoryExact).append("\"")
                }
                val reply = try {
                    ChatLlm.chat(app, SYSTEM_PROMPT, listOf("user" to prompt), json = false)
                } catch (e: Exception) {
                    Log.w(TAG, "ChatLlm security compose failed: ${e.message}")
                    null
                }
                val polished = reply?.text?.trim().orEmpty()
                when {
                    polished.isBlank() -> fallbackText
                    mandatoryExact != null && !polished.contains(mandatoryExact) -> "$mandatoryExact $polished"
                    else -> polished
                }
            } else {
                fallbackText
            }
            TelegramBridge.notifyOwner(app, composed)
        }
    }

    internal fun buildDeterministicMessage(event: VoiceSecurityEvent, details: String): String = when (event) {
        VoiceSecurityEvent.VOICE_TRAINING_STARTED ->
            "Voice training mode activated. Collecting owner voice samples." + suffix(details)
        VoiceSecurityEvent.VOICE_TRAINING_COMPLETE ->
            "$MSG_TRAINING_COMPLETE Owner Voice Lock is now secured."
        VoiceSecurityEvent.VOICE_LOCK_ACTIVATED ->
            "Strict Voice Lock Mode activated on this device." + suffix(details)
        VoiceSecurityEvent.VOICE_LOCK_RESET ->
            "Voice Lock was reset via authenticated Settings access. Owner voice enrollment is required before re-activating." + suffix(details)
        VoiceSecurityEvent.REPEATED_FAILED_AUTH ->
            "Security alert: Repeated failed voice authentication attempts detected." + suffix(details)
        VoiceSecurityEvent.SUSPICIOUS_OR_REPLAY_DETECTED ->
            "Security alert: Suspicious, replayed, or synthetic voice attempt blocked." + suffix(details)
        VoiceSecurityEvent.UNAUTHORIZED_PROTECTED_ACTION ->
            "Security alert: Unauthorized voice attempt blocked on a protected operation." + suffix(details)
        VoiceSecurityEvent.VOICE_PROFILE_UNAVAILABLE ->
            "$MSG_PROFILE_UNAVAILABLE" + suffix(details)
        VoiceSecurityEvent.SD_CARD_REMOVED ->
            MSG_SD_CARD_REMOVED
        VoiceSecurityEvent.SD_CARD_RESTORED ->
            "Registered SD card re-verified and voice lock restored." + suffix(details)
        VoiceSecurityEvent.BACKUP_CARD_REGISTERED ->
            "Authorized backup SD card registered for encrypted voice recovery." + suffix(details)
    }

    private fun suffix(details: String): String =
        if (details.isBlank()) "" else " ($details)"

    private fun recordAlert(event: VoiceSecurityEvent, msg: String) {
        synchronized(historyLock) {
            if (recentAlerts.size >= 40) recentAlerts.removeFirst()
            recentAlerts.addLast(SecurityAlertRecord(event, msg))
        }
    }

    fun recentHistory(): List<SecurityAlertRecord> = synchronized(historyLock) { recentAlerts.toList() }

    fun clearHistoryForTest() = synchronized(historyLock) { recentAlerts.clear() }
}
