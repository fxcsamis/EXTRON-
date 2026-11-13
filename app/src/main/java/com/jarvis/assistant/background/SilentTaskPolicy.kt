package com.jarvis.assistant.background

import com.jarvis.assistant.remote.VoiceAppState

/**
 * Immutable set of hardware/UI output permissions allowed for a given [VoiceAppState].
 */
data class SilentTaskFlags(
    val micEnabled: Boolean,
    val wakeListenerEnabled: Boolean,
    val geminiAudioOutputEnabled: Boolean,
    val ttsEnabled: Boolean,
    val soundEffectsEnabled: Boolean,
    val overlaysEnabled: Boolean,
    val vibrationEnabled: Boolean,
    val micForegroundServiceRequired: Boolean
)

/**
 * Coordinates hardware silence during [VoiceAppState.SILENT_TASK] execution requested via Telegram.
 * Pure flag calculation can be unit-tested on the JVM without Android dependencies.
 */
object SilentTaskPolicy {

    @Volatile
    var isSilentTaskActive: Boolean = false

    fun flagsFor(state: VoiceAppState): SilentTaskFlags = when (state) {
        VoiceAppState.SILENT_TASK -> SilentTaskFlags(
            micEnabled = false,
            wakeListenerEnabled = false,
            geminiAudioOutputEnabled = false,
            ttsEnabled = false,
            soundEffectsEnabled = false,
            overlaysEnabled = false,
            vibrationEnabled = false,
            micForegroundServiceRequired = false
        )
        VoiceAppState.VOICE_ACTIVE -> SilentTaskFlags(
            micEnabled = true,
            wakeListenerEnabled = false,
            geminiAudioOutputEnabled = true,
            ttsEnabled = true,
            soundEffectsEnabled = true,
            overlaysEnabled = true,
            vibrationEnabled = true,
            micForegroundServiceRequired = true
        )
        VoiceAppState.SLEEP -> SilentTaskFlags(
            micEnabled = false,
            wakeListenerEnabled = true,
            geminiAudioOutputEnabled = false,
            ttsEnabled = false,
            soundEffectsEnabled = false,
            overlaysEnabled = true,
            vibrationEnabled = false,
            micForegroundServiceRequired = false
        )
    }

    fun isAudioSuppressed(): Boolean = isSilentTaskActive

    fun isOverlaySuppressed(): Boolean = isSilentTaskActive

    fun isMicSuppressed(): Boolean = isSilentTaskActive
}
