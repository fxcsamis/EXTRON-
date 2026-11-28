package com.jarvis.assistant.data.model

import com.google.gson.annotations.SerializedName

object GeminiConstants {
    const val MODEL_3_1_FLASH = "models/gemini-3.1-flash-live-preview"
    const val MODEL_3_8_LIVE = "models/gemini-3.8-live"
    const val MODEL_3_1_FLASH_AGENT = "models/gemini-3.1-flash-agent"
    const val MODEL_2_5_FLASH_NATIVE_AUDIO = "models/gemini-2.5-flash-native-audio-preview-12-2025"
    const val MODEL_2_5_FLASH_NATIVE_AUDIO_LATEST = "models/gemini-2.5-flash-native-audio-latest"
    const val MODEL_2_5_FLASH_LIVE_PREVIEW = "models/gemini-live-2.5-flash-preview"
    const val MODEL_2_0_FLASH_LIVE = "models/gemini-2.0-flash-live-001"
    const val MODEL_2_0_FLASH = MODEL_2_5_FLASH_NATIVE_AUDIO
    const val MODEL_2_0_FLASH_REALTIME = MODEL_2_5_FLASH_NATIVE_AUDIO

    const val RELEASE_API_KEY = ""

    const val DEFAULT_MODEL = MODEL_2_5_FLASH_NATIVE_AUDIO

    val SUPPORTED_MODELS = listOf(
        MODEL_2_5_FLASH_NATIVE_AUDIO,
        MODEL_2_5_FLASH_NATIVE_AUDIO_LATEST,
        MODEL_2_5_FLASH_LIVE_PREVIEW,
        MODEL_2_0_FLASH_LIVE,
        MODEL_3_1_FLASH,
        MODEL_3_8_LIVE,
        MODEL_3_1_FLASH_AGENT
    )

    val LIVE_FALLBACK_MODELS = listOf(
        MODEL_2_5_FLASH_NATIVE_AUDIO,
        MODEL_2_5_FLASH_NATIVE_AUDIO_LATEST,
        MODEL_2_5_FLASH_LIVE_PREVIEW,
        MODEL_2_0_FLASH_LIVE,
        MODEL_3_1_FLASH
    )

    fun normalizeModelName(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return DEFAULT_MODEL
        return if (trimmed.startsWith("models/")) trimmed else "models/$trimmed"
    }

    fun isLegacyVirtualModel(model: String): Boolean {
        val norm = normalizeModelName(model)
        return norm == MODEL_3_8_LIVE || norm == MODEL_3_1_FLASH_AGENT
    }

    const val DEFAULT_LANGUAGE = "Auto"

    val SUPPORTED_LANGUAGES = listOf(
        "Auto",
        "English",
        "Hindi",
        "Hinglish",
        "Telugu",
        "Tamil",
        "Kannada",
        "Malayalam",
        "Bengali",
        "Marathi",
        "Gujarati",
        "Bhojpuri",
        "Punjabi",
        "Odia",
        "Urdu"
    )

    /** ARKITAK's four switchable voices: real Gemini voice ID -> nickname. */
    val ARKITAK_VOICES = linkedMapOf(
        "Algenib" to "Royal Voice",
        "Orus" to "Commander Voice",
        "Schedar" to "Friendly Voice",
        "Kore" to "Teacher Voice"
    )

    const val DEFAULT_VOICE = "Puck"

    val SUPPORTED_VOICES = listOf(
        "Aoede",
        "Charon",
        "Kore",
        "Fenrir",
        "Puck",
        "Leda",
        "Orus",
        "Zephyr"
    )

    const val PERSONALITY_ASSISTANT = "ARKITAK Pro"
    const val PERSONALITY_GIRLFRIEND = "Girlfriend Mode"
    const val PERSONALITY_BOYFRIEND = "Boyfriend Mode"
    const val PERSONALITY_ARKITAK = "ARKITAK Mode"
    const val PERSONALITY_ARCHITECT = "The Architect"
    const val PERSONALITY_COMPANION = "Companion Mode"
    const val PERSONALITY_PROFESSIONAL = "Professional Mode"
    const val PERSONALITY_FOCUS = "Focus Mode"

    val SUPPORTED_PERSONALITIES = listOf(
        PERSONALITY_ASSISTANT,
        PERSONALITY_ARCHITECT,
        PERSONALITY_GIRLFRIEND,
        PERSONALITY_BOYFRIEND,
        PERSONALITY_ARKITAK,
        PERSONALITY_COMPANION,
        PERSONALITY_FOCUS,
        PERSONALITY_PROFESSIONAL
    )

    const val WS_BASE_URL = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
    const val SESSION_RENEWAL_MS = 9 * 60 * 1000L // 9 minutes
}

