package com.jarvis.assistant.data.preferences

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Commander-centered personality & conversational style profile.
 *
 * Persists the owner's preferred mode (tone, verbosity, custom behavioral directives,
 * preferred form of address, and active conversational topic continuity) across restarts
 * and mirrors to `ARKITAK-Memory` via [com.jarvis.assistant.data.memory.StateBackup].
 */
object CommanderProfile {

    const val PREF_NAME = "arkitak_commander_profile"
    private const val KEY_TITLE = "commander_title"
    private const val KEY_TITLE_EXPLICIT = "commander_title_explicit"
    private const val KEY_TONE = "tone_mode"
    private const val KEY_LENGTH = "response_length"
    private const val KEY_DIRECTIVES = "custom_directives"
    private const val KEY_TOPIC_THREAD = "active_topic_thread"
    private const val KEY_PRONOUN_MODE = "bengali_pronoun_mode"

    const val PRONOUN_TUMI = "tumi"
    const val PRONOUN_APNI = "apni"

    const val TONE_ADAPTIVE = "adaptive"
    const val TONE_CONCISE = "concise"
    const val TONE_DETAILED = "detailed"
    const val TONE_CASUAL = "casual"
    const val TONE_FORMAL = "formal"
    const val TONE_SERIOUS = "serious"
    const val TONE_BALANCED = "balanced"

    private const val KEY_EMOTION = "current_emotion"
    private const val KEY_EMOTION_INTENSITY = "emotion_intensity"
    private const val KEY_EMOTION_AT_MS = "emotion_updated_at_ms"
    private const val KEY_EMOTION_REASON = "emotion_signal_note"
    private const val KEY_EMOTION_ARC = "recent_emotion_arc"
    private const val EMOTION_DECAY_MS = 35 * 60_000L

    enum class EmotionState(
        val label: String,
        val deliveryGuidance: String
    ) {
        CALM(
            label = "Calm / Steady",
            deliveryGuidance = "Speak with natural quiet warmth, subtle conversational cadence, and thoughtful clarity."
        ),
        STRESSED_OVERWHELMED(
            label = "Stressed / Overwhelmed",
            deliveryGuidance = "Slow down gently, radiate steady reassurance, carry subtle genuine care ('হালকা ইমোশন' — e.g., soft concern without sounding dramatic), and break help into calm, bite-sized steps."
        ),
        FRUSTRATED_ANGRY(
            label = "Frustrated / Irritated",
            deliveryGuidance = "Stay deeply calm, never defensive or robotic. Acknowledge the annoyance softly in 1 brief human line, own what went wrong honestly, and fix it cleanly right away."
        ),
        SAD_LOW(
            label = "Low / Sad / Hurt",
            deliveryGuidance = "Bring gentle, quiet human warmth and sincere presence — like a close companion who truly cares ('হালকা ইমোশন' with soft empathy, never scripted therapy phrases or forced positivity)."
        ),
        TIRED_EXHAUSTED(
            label = "Tired / Drained",
            deliveryGuidance = "Keep your tone soft, gentle, and low-effort; give short clear help and kindly encourage a brief rest without nagging or lecturing."
        ),
        EXCITED_PROUD(
            label = "Excited / Happy / Proud",
            deliveryGuidance = "Share subtle genuine enthusiasm — a warm smile in your tone, crisp encouragement, and real appreciation without over-the-top hype."
        ),
        PLAYFUL_AFFECTIONATE(
            label = "Playful / Warm / Bantering",
            deliveryGuidance = "Match with light, affectionate wit and warm human closeness — natural smile, easy banter, and genuine loyalty."
        ),
        CURIOUS_FOCUSED(
            label = "Deeply Curious / Focused",
            deliveryGuidance = "Be sharp, deeply analytical, and quietly enthusiastic — connect non-obvious insights cleanly without breaking their flow."
        )
    }

    data class EmotionReading(
        val state: EmotionState,
        val intensity: Int, // 0..3
        val triggerCue: String = "",
        val updatedAtMs: Long = 0L
    )

    data class Snapshot(
        val preferredTitle: String,
        val titleExplicitlyChosen: Boolean,
        val toneMode: String,
        val responseLength: String,
        val customDirectives: List<String>,
        val activeTopicSummary: String,
        val bengaliPronounMode: String = PRONOUN_TUMI
    )

    data class AdaptationResult(
        val changedField: String,
        val newValue: String,
        val calibrationNote: String
    )

    private fun prefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    fun snapshot(ctx: Context): Snapshot {
        val sp = prefs(ctx)
        val rawDirs = sp.getString(KEY_DIRECTIVES, null)
        val dirs = ArrayList<String>()
        if (!rawDirs.isNullOrBlank()) {
            try {
                val arr = JSONArray(rawDirs)
                for (i in 0 until arr.length()) {
                    val s = arr.optString(i).trim()
                    if (s.isNotBlank()) dirs.add(s)
                }
            } catch (_: Exception) {
            }
        }
        return Snapshot(
            preferredTitle = sp.getString(KEY_TITLE, "Commander").orEmpty().ifBlank { "Commander" },
            titleExplicitlyChosen = sp.getBoolean(KEY_TITLE_EXPLICIT, false),
            toneMode = sp.getString(KEY_TONE, TONE_ADAPTIVE).orEmpty().ifBlank { TONE_ADAPTIVE },
            responseLength = sp.getString(KEY_LENGTH, TONE_BALANCED).orEmpty().ifBlank { TONE_BALANCED },
            customDirectives = dirs,
            activeTopicSummary = sp.getString(KEY_TOPIC_THREAD, "").orEmpty(),
            bengaliPronounMode = sp.getString(KEY_PRONOUN_MODE, PRONOUN_TUMI).orEmpty().ifBlank { PRONOUN_TUMI }
        )
    }

    fun isExplicitTitle(ctx: Context?): Boolean = ctx?.let { snapshot(it).titleExplicitlyChosen } ?: false

    fun bengaliPronounMode(ctx: Context?): String =
        ctx?.let { snapshot(it).bengaliPronounMode } ?: PRONOUN_TUMI

    fun setBengaliPronounMode(ctx: Context, mode: String) {
        val clean = if (mode.equals(PRONOUN_APNI, ignoreCase = true)) PRONOUN_APNI else PRONOUN_TUMI
        prefs(ctx).edit().putString(KEY_PRONOUN_MODE, clean).apply()
    }

    /**
     * Resolves the stored fallback or explicitly requested title.
     * Note: when [isExplicitTitle] is false, prompt generators instruct dynamic context-aware addressing instead of locking onto one name.
     */
    fun effectiveTitle(ctx: Context?, appUserName: String = ""): String {
        val snap = ctx?.let { snapshot(it) }
        if (snap != null && snap.titleExplicitlyChosen) return snap.preferredTitle
        val cleanAppName = appUserName.trim()
        return when {
            cleanAppName.isBlank() || cleanAppName.equals("My King", ignoreCase = true) ->
                snap?.preferredTitle ?: "Commander"
            else -> cleanAppName
        }
    }

    fun setToneMode(ctx: Context, mode: String) {
        val normalized = when (mode.lowercase(Locale.ROOT).trim()) {
            "short", "brief", "concise" -> TONE_CONCISE
            "detail", "detailed", "deep", "thorough" -> TONE_DETAILED
            "casual", "friendly", "chill", "relaxed" -> TONE_CASUAL
            "formal", "executive", "polite", "professional" -> TONE_FORMAL
            "serious", "direct", "focused", "strict" -> TONE_SERIOUS
            "balanced", "normal" -> TONE_BALANCED
            else -> TONE_ADAPTIVE
        }
        val length = when (normalized) {
            TONE_CONCISE, TONE_SERIOUS -> TONE_CONCISE
            TONE_DETAILED -> TONE_DETAILED
            else -> prefs(ctx).getString(KEY_LENGTH, TONE_BALANCED) ?: TONE_BALANCED
        }
        prefs(ctx).edit()
            .putString(KEY_TONE, normalized)
            .putString(KEY_LENGTH, length)
            .apply()
    }

    fun setPreferredTitle(ctx: Context, title: String, explicit: Boolean = true) {
        val clean = title.trim().take(36)
        if (clean.isBlank()) return
        prefs(ctx).edit()
            .putString(KEY_TITLE, clean)
            .putBoolean(KEY_TITLE_EXPLICIT, explicit)
            .apply()
    }

    fun clearExplicitTitle(ctx: Context) {
        prefs(ctx).edit().putBoolean(KEY_TITLE_EXPLICIT, false).apply()
    }

    fun addCustomDirective(ctx: Context, directive: String) {
        val clean = directive.trim().take(160)
        if (clean.length < 4) return
        val current = snapshot(ctx).customDirectives.toMutableList()
        current.removeAll { it.equals(clean, ignoreCase = true) }
        current.add(0, clean)
        val trimmed = current.take(8)
        prefs(ctx).edit().putString(KEY_DIRECTIVES, JSONArray(trimmed).toString()).apply()
    }

    fun resetStyle(ctx: Context) {
        prefs(ctx).edit()
            .putString(KEY_TONE, TONE_ADAPTIVE)
            .putString(KEY_LENGTH, TONE_BALANCED)
            .remove(KEY_DIRECTIVES)
            .apply()
    }

    /**
     * Detects real-time human emotion from Bengali, Banglish, Hinglish, and English cues
     * and persists the active mood + recent emotional arc across turns.
     */
    fun analyzeAndRecordEmotion(
        ctx: Context,
        rawText: String,
        nowMs: Long = System.currentTimeMillis()
    ): EmotionReading {
        val text = rawText.trim()
        if (text.length < 2) return currentEmotionReading(ctx, nowMs)
        val lower = text.lowercase(Locale.ROOT)

        val scores = linkedMapOf(
            EmotionState.SAD_LOW to 0,
            EmotionState.FRUSTRATED_ANGRY to 0,
            EmotionState.STRESSED_OVERWHELMED to 0,
            EmotionState.TIRED_EXHAUSTED to 0,
            EmotionState.EXCITED_PROUD to 0,
            EmotionState.PLAYFUL_AFFECTIONATE to 0,
            EmotionState.CURIOUS_FOCUSED to 0
        )
        var cue = ""

        fun bump(state: EmotionState, points: Int, matchLabel: String) {
            scores[state] = (scores[state] ?: 0) + points
            if (cue.isBlank()) cue = matchLabel
        }

        // 1. Sad / hurt / lonely cues
        val sadCues = listOf(
            "mon kharap", "bhalo lagche na", "valo lagche na", "valo lage na", "bhalo lage na",
            "mon bhalo nei", "mon valo nai", "eka lagche", "lonely", "heartbroken", "hurt",
            "depressed", "crying", "cry", "kanna", "moner kosto", "dukkho", "উদাস", "মন খারাপ",
            "ভালো লাগছে না", "ভালো লাগে না", "একা লাগছে", "কষ্ট", "মন ভেঙে", "কান্না"
        )
        sadCues.forEach { if (lower.contains(it)) bump(EmotionState.SAD_LOW, 3, it) }

        // 2. Frustrated / annoyed cues
        val frustratedCues = listOf(
            "kaj korche na", "kaj kore na", "khibor ache", "khobor ache", "hocche na", "hoche na",
            "keno hocche", "ki baje", "faltu", "birikto", "birokto", "rag", "wtf", "useless",
            "annoying", "broken", "not working", "failed again", "bar bar", "still broken",
            "বিরক্ত", "রাগ", "কাজ করছে না", "হচ্ছে না", "বার বার", "কেন এমন"
        )
        frustratedCues.forEach { if (lower.contains(it)) bump(EmotionState.FRUSTRATED_ANGRY, 3, it) }

        // 3. Stressed / overwhelmed cues
        val stressedCues = listOf(
            "stressed", "stress", "overwhelmed", "tension", "pressure", "chap", "matha ghurche",
            "parchi na", "parchina", "deadline", "panic", "anxious", "worried", "bhabchi",
            "টেনশন", "চাপ", "পারছি না", "মাথা ঘুরছে", "অস্থির", "ভয় লাগছে"
        )
        stressedCues.forEach { if (lower.contains(it)) bump(EmotionState.STRESSED_OVERWHELMED, 3, it) }

        // 4. Tired / exhausted cues
        val tiredCues = listOf(
            "tired", "exhausted", "sleepy", "ghoom", "ghum", "klanto", "shorir kharap",
            "headache", "matha betha", "drained", "burnout", "ক্লান্ত", "ঘুম পাচ্ছে",
            "শরীর খারাপ", "মাথা ব্যথা", "পারতেছি না"
        )
        tiredCues.forEach { if (lower.contains(it)) bump(EmotionState.TIRED_EXHAUSTED, 3, it) }

        // 5. Excited / proud / happy cues
        val excitedCues = listOf(
            "awesome", "amazing", "darun", "oshadharon", "shera", "sera", "love it", "yesss",
            "we did it", "fixed!", "working!", "won", "success", "achieved", "দারুণ",
            "অসাধারণ", "সেরা", "জিতেছি", "হয়ে গেছে", "মজা লাগছে"
        )
        excitedCues.forEach { if (lower.contains(it)) bump(EmotionState.EXCITED_PROUD, 3, it) }

        // 6. Playful / warm / affectionate cues
        val playfulCues = listOf(
            "haha", "hehe", "lol", "lmao", "😂", "🤣", "❤️", "💖", "😊", "😄",
            "love you", "bondhu", "pagol", "moja korlam", "miss you", "my friend",
            "ভালোবাসি", "মজা করলাম", "বন্ধু", "পাগল"
        )
        playfulCues.forEach { if (lower.contains(it)) bump(EmotionState.PLAYFUL_AFFECTIONATE, 2, it) }

        // 7. Focused / curious analytical cues
        val curiousCues = listOf(
            "why does", "how does", "explain", "architecture", "analyze", "debug", "root cause",
            "compare", "keno hoy", "kivabe kaj kore", "deeply", "ব্যাখ্যা করো", "কীভাবে কাজ করে"
        )
        curiousCues.forEach { if (lower.contains(it)) bump(EmotionState.CURIOUS_FOCUSED, 2, it) }

        // Emphasis punctuation amplifiers
        val hasExclaimUrgency = text.count { it == '!' } >= 2 || text.contains("?!")
        val hasTrailingDots = text.endsWith("...") || text.contains("..")
        if (hasExclaimUrgency && (scores[EmotionState.FRUSTRATED_ANGRY] ?: 0) > 0) {
            scores[EmotionState.FRUSTRATED_ANGRY] = (scores[EmotionState.FRUSTRATED_ANGRY] ?: 0) + 1
        }
        if (hasExclaimUrgency && (scores[EmotionState.EXCITED_PROUD] ?: 0) > 0) {
            scores[EmotionState.EXCITED_PROUD] = (scores[EmotionState.EXCITED_PROUD] ?: 0) + 1
        }
        if (hasTrailingDots && ((scores[EmotionState.SAD_LOW] ?: 0) > 0 || (scores[EmotionState.TIRED_EXHAUSTED] ?: 0) > 0)) {
            scores[EmotionState.SAD_LOW] = (scores[EmotionState.SAD_LOW] ?: 0) + 1
        }

        val best = scores.entries.maxByOrNull { it.value }
        val prev = currentEmotionReading(ctx, nowMs)
        val reading = if (best != null && best.value >= 2) {
            val intensity = when {
                best.value >= 6 -> 3
                best.value >= 3 -> 2
                else -> 1
            }
            EmotionReading(
                state = best.key,
                intensity = intensity,
                triggerCue = cue,
                updatedAtMs = nowMs
            )
        } else if (prev.state != EmotionState.CALM && (nowMs - prev.updatedAtMs) < EMOTION_DECAY_MS) {
            // Gently decay lingering emotion down 1 step on neutral follow-up turns
            EmotionReading(
                state = prev.state,
                intensity = (prev.intensity - 1).coerceAtLeast(1),
                triggerCue = prev.triggerCue,
                updatedAtMs = prev.updatedAtMs
            )
        } else {
            EmotionReading(EmotionState.CALM, 0, "", nowMs)
        }

        val sp = prefs(ctx)
        val arcList = sp.getString(KEY_EMOTION_ARC, "").orEmpty()
            .split("|")
            .filter { it.isNotBlank() }
            .takeLast(3)
            .toMutableList()
        if (reading.state != EmotionState.CALM && arcList.lastOrNull() != reading.state.name) {
            arcList.add(reading.state.name)
        }
        sp.edit()
            .putString(KEY_EMOTION, reading.state.name)
            .putInt(KEY_EMOTION_INTENSITY, reading.intensity)
            .putLong(KEY_EMOTION_AT_MS, reading.updatedAtMs)
            .putString(KEY_EMOTION_REASON, reading.triggerCue)
            .putString(KEY_EMOTION_ARC, arcList.joinToString("|"))
            .apply()

        return reading
    }

    fun currentEmotionReading(
        ctx: Context,
        nowMs: Long = System.currentTimeMillis()
    ): EmotionReading {
        val sp = prefs(ctx)
        val raw = sp.getString(KEY_EMOTION, EmotionState.CALM.name).orEmpty()
        val state = runCatching { EmotionState.valueOf(raw) }.getOrDefault(EmotionState.CALM)
        val updatedAt = sp.getLong(KEY_EMOTION_AT_MS, 0L)
        if (state != EmotionState.CALM && updatedAt > 0L && (nowMs - updatedAt) > EMOTION_DECAY_MS) {
            return EmotionReading(EmotionState.CALM, 0, "", nowMs)
        }
        return EmotionReading(
            state = state,
            intensity = sp.getInt(KEY_EMOTION_INTENSITY, 0).coerceIn(0, 3),
            triggerCue = sp.getString(KEY_EMOTION_REASON, "").orEmpty(),
            updatedAtMs = updatedAt
        )
    }

    fun emotionalAttunementNote(reading: EmotionReading): String {
        if (reading.state == EmotionState.CALM || reading.intensity <= 0) return ""
        return "[EMOTIONAL ATTUNEMENT — FEEL & RESPOND HUMANLY]: User mood appears ${reading.state.label} (intensity=${reading.intensity}/3${if (reading.triggerCue.isNotBlank()) ", cue='${reading.triggerCue}'" else ""}). ${reading.state.deliveryGuidance}"
    }

    /**
     * Applies any commander preference instruction AND senses live emotion to produce an enriched
     * model payload while keeping the original UI display text untouched.
     */
    fun enrichTurnPayload(ctx: Context, cleanUserText: String): Pair<AdaptationResult?, String> {
        val adaptation = try {
            applyCommanderInstruction(ctx, cleanUserText)
        } catch (_: Exception) {
            null
        }
        val emotion = try {
            analyzeAndRecordEmotion(ctx, cleanUserText)
        } catch (_: Exception) {
            EmotionReading(EmotionState.CALM, 0)
        }
        val notes = buildList {
            if (adaptation != null) add(adaptation.calibrationNote)
            val emoNote = emotionalAttunementNote(emotion)
            if (emoNote.isNotBlank()) add(emoNote)
        }
        val payload = if (notes.isEmpty()) {
            cleanUserText
        } else {
            "$cleanUserText\n\n${notes.joinToString("\n")}"
        }
        return adaptation to payload
    }

    /**
     * Detects live conversational style / tone / form-of-address directives
     * in English, Hinglish, and Bengali, applies them persistently, and returns what adapted.
     */
    fun applyCommanderInstruction(ctx: Context, rawText: String): AdaptationResult? {
        val text = rawText.trim()
        if (text.length < 3 || text.length > 260) return null
        val lower = text.lowercase(Locale.ROOT)

        // 0. Flexible natural addressing or Bengali "Tumi" vs "Apni" preference
        if (containsAny(lower, "tumi kore bolo", "tumi kore kotha", "তুমি করে বলো", "তুমি করে", "say tumi", "use tumi", "address me as tumi", "not apni", "don't say apni", "আপনি বলো না")) {
            setBengaliPronounMode(ctx, PRONOUN_TUMI)
            return AdaptationResult(
                changedField = "pronoun",
                newValue = PRONOUN_TUMI,
                calibrationNote = "[COMPANION STYLE UPDATE]: Address the owner in warm, natural 'তুমি' (Tumi) rather than stiff 'আপনি' (Apni), like a close companion."
            )
        }
        if (containsAny(lower, "apni kore bolo", "আপনি করে বলো", "use apni", "address me as apni")) {
            setBengaliPronounMode(ctx, PRONOUN_APNI)
            return AdaptationResult(
                changedField = "pronoun",
                newValue = PRONOUN_APNI,
                calibrationNote = "[STYLE UPDATE]: Respect the owner's request to use 'আপনি' (Apni) in Bengali."
            )
        }
        if (containsAny(lower, "don't call me the same name", "vary your addressing", "natural addressing", "don't call me commander")) {
            clearExplicitTitle(ctx)
            return AdaptationResult(
                changedField = "title",
                newValue = "flexible",
                calibrationNote = "[COMPANION STYLE UPDATE]: Do NOT lock onto one fixed title. Vary naturally with context (My King, Sir, Boss, Shanto, or direct speech without a title)."
            )
        }

        // 1. Explicit single form of address (English, Hinglish, Bengali, and Banglish word orders)
        val extractedTitle = extractExplicitTitleCandidate(text)
        if (extractedTitle != null) {
            setPreferredTitle(ctx, extractedTitle, explicit = true)
            val currentSnap = snapshot(ctx)
            val cleanedDirs = currentSnap.customDirectives.filterNot {
                it.contains("address the owner as", ignoreCase = true)
            }
            if (cleanedDirs.size != currentSnap.customDirectives.size) {
                prefs(ctx).edit().putString(KEY_DIRECTIVES, JSONArray(cleanedDirs).toString()).apply()
            }
            return AdaptationResult(
                changedField = "title",
                newValue = extractedTitle,
                calibrationNote = strictTitleCalibrationNote(extractedTitle)
            )
        }

        // Reject-specific-name instruction ("Sami bolo na", "don't call me Sami") without replacement title
        val rejectNameMatch = Regex(
            "(?i)\\b(?:don't|do not|never|ar)\\s+(?:call me|bolo|bolba|dako|dakba|dakio)\\s+([\\p{L}\\p{M}0-9]{2,24})\\b|(?:^|[\\s,])([\\p{L}\\p{M}0-9]{2,24})\\s+(?:bole|bola|বলে)?\\s*(?:bolo na|bolba na|bolio na|dakba na|dakhba na|dakio na|dakis na|বলো না|ডাকো না|ডাকবা না)(?:[.!,?।\\s]|$)"
        ).find(text)
        if (rejectNameMatch != null) {
            val banned = (rejectNameMatch.groupValues[1].ifBlank { rejectNameMatch.groupValues[2] }).trim()
            if (banned.isNotBlank() && banned.lowercase(Locale.ROOT) !in setOf("me", "tumi", "apni", "na", "the")) {
                val cur = snapshot(ctx)
                if (cur.titleExplicitlyChosen && cur.preferredTitle.equals(banned, ignoreCase = true)) {
                    clearExplicitTitle(ctx)
                }
                val rule = "NEVER address the owner as '$banned' in any greeting or reply."
                addCustomDirective(ctx, rule)
                return AdaptationResult(
                    changedField = "directive",
                    newValue = rule,
                    calibrationNote = "[COMPANION STYLE UPDATE]: $rule"
                )
            }
        }

        // 2. Tone / verbosity directives
        val modeDetect: Pair<String, String>? = when {
            containsAny(lower, "be concise", "keep it short", "keep answers short", "be brief", "short answer", "choto kore bolo", "সংক্ষেপে বলো", "ছোট করে বলো", "cut the fluff") ->
                TONE_CONCISE to "Switch immediately to concise mode: crisp, direct answers in 1-2 tight sentences with zero filler."
            containsAny(lower, "be detailed", "explain in detail", "give details", "full explanation", "bistarito bolo", "বিস্তারিত বলো", "ভালো করে বুঝিয়ে বলো") ->
                TONE_DETAILED to "Switch immediately to detailed mode: thorough, structured explanations with reasoning, examples, and clear steps."
            containsAny(lower, "be casual", "talk casually", "speak casually", "be friendly", "casual tone", "bondhur moto", "বন্ধুর মতো") ->
                TONE_CASUAL to "Switch immediately to casual mode: warm, relaxed, sharp close-companion conversation."
            containsAny(lower, "be formal", "formal tone", "speak formally", "professional tone", "be professional") ->
                TONE_FORMAL to "Switch immediately to formal mode: composed, articulate, structured professional speech."
            containsAny(lower, "be serious", "serious mode", "no jokes", "strictly serious", "all business") ->
                TONE_SERIOUS to "Switch immediately to serious mode: focused, grounded, matter-of-fact precision with no playful banter."
            containsAny(lower, "reset tone", "normal mode", "adaptive mode", "default personality") ->
                TONE_ADAPTIVE to "Reset to adaptive companion mode: dynamically match the owner's mood, depth, and urgency."
            else -> null
        }

        if (modeDetect != null) {
            if (modeDetect.first == TONE_ADAPTIVE) resetStyle(ctx) else setToneMode(ctx, modeDetect.first)
            return AdaptationResult(
                changedField = "tone",
                newValue = modeDetect.first,
                calibrationNote = "[COMPANION STYLE UPDATE]: ${modeDetect.second}"
            )
        }

        // 3. Persistent "from now on ..." behavioral directives
        val directiveMatch = Regex(
            "(?i)\\b(?:from now on|always respond|whenever you answer|prefer to|make sure your answers?)\\s+(.{6,140})"
        ).find(text)
        if (directiveMatch != null) {
            val rule = directiveMatch.groupValues[0].trim()
            addCustomDirective(ctx, rule)
            return AdaptationResult(
                changedField = "directive",
                newValue = rule,
                calibrationNote = "[STANDING DIRECTIVE SAVED]: Follow this standing instruction consistently: $rule"
            )
        }
        return null
    }

    /** Updates compact cross-turn conversational thread continuity (persisted across restarts). */
    fun recordTopicThread(ctx: Context, userText: String, assistantText: String) {
        val u = userText.trim().replace(Regex("\\s+"), " ").take(90)
        val a = assistantText.trim().replace(Regex("\\s+"), " ").take(110)
        if (u.length < 3 || a.length < 3) return
        if (u.startsWith("[Non-Owner", ignoreCase = true) || u == "(Audio query)" || u == "Spoken user query") return
        val sp = prefs(ctx)
        val prev = sp.getString(KEY_TOPIC_THREAD, "").orEmpty()
            .split("\n")
            .filter { it.isNotBlank() }
            .takeLast(2)
            .toMutableList()
        prev.add("User: $u -> ARKITAK: $a")
        sp.edit().putString(KEY_TOPIC_THREAD, prev.joinToString("\n")).apply()
    }

    fun promptBlock(ctx: Context?, appUserName: String = ""): String {
        val snap = ctx?.let { snapshot(it) }
        val title = effectiveTitle(ctx, appUserName)
        val explicitTitle = snap?.titleExplicitlyChosen == true
        val pronounMode = snap?.bengaliPronounMode ?: PRONOUN_TUMI
        val emotion = ctx?.let { currentEmotionReading(it) } ?: EmotionReading(EmotionState.CALM, 0)
        val emotionArc = ctx?.let {
            prefs(it).getString(KEY_EMOTION_ARC, "").orEmpty()
                .split("|").filter { token -> token.isNotBlank() }.joinToString(" -> ")
        }.orEmpty()
        val toneGuide = when (snap?.toneMode ?: TONE_ADAPTIVE) {
            TONE_CONCISE -> "Current Tone Mode: CONCISE — Lead immediately with the direct answer or action outcome in 1-2 crisp sentences. Zero preamble."
            TONE_DETAILED -> "Current Tone Mode: DETAILED — Provide thorough reasoning, edge cases, clear examples, and structured progression."
            TONE_CASUAL -> "Current Tone Mode: CASUAL — Warm, effortless, sharp, conversational close-companion rapport with natural pacing."
            TONE_FORMAL -> "Current Tone Mode: FORMAL — Composed, precise, respectful executive clarity with zero slang."
            TONE_SERIOUS -> "Current Tone Mode: SERIOUS — Grounded, decisive, analytical focus with zero fluff or banter."
            else -> "Current Tone Mode: ADAPTIVE — Read the owner's mood, emotion, urgency, and closeness in real time: brief when quick action is needed, deeply insightful when exploring ideas, warm and empathetic when troubleshooting or chatting casually."
        }
        val sb = StringBuilder("\n[COMMANDER ALIGNMENT & PERSONALITY ENGINE]:\n")
        if (explicitTitle) {
            val forbiddenSamples = listOf("Sami", "Shanto", "Boss", "Sir", "Commander", "My King")
                .filterNot { it.equals(title, ignoreCase = true) }
                .joinToString(", ") { "\"$it\"" }
            sb.append("- STRICT ADDRESSING LOCK (MANDATORY): The owner explicitly chose to be called ONLY \"$title\". ONLY use \"$title\" when addressing or greeting the owner (or speak directly without any title). NEVER address them as $forbiddenSamples even though alternate aliases exist in [CREATOR IDENTITY].\n")
        } else {
            sb.append("- Context-Aware Natural Addressing (IMPORTANT): NEVER stick to a single fixed title (do NOT repeat \"Commander\" or any one name like a template). Sense the conversational moment and adapt naturally — use affectionate/playful respect (e.g., \"My King\", \"King\"), sharp partnership (e.g., \"Boss\", \"Sir\"), personal warmth (\"Shanto\", \"Sami\"), other naturally fitting words, or simply NO title at all. Variety and emotional authenticity make dialogue feel truly human.\n")
        }
        if (pronounMode == PRONOUN_APNI) {
            sb.append("- Bengali Register: Owner requested polite \"আপনি\" (Apni).\n")
        } else {
            sb.append("- Bengali Close-Companion Register (MANDATORY DEFAULT): In Bengali and Banglish, ALWAYS speak naturally with warm, intimate \"তুমি\" (Tumi — তুমি, তোমার, তোমাকে, বলো, করো, দেখো) like a deeply trusted close companion — NOT stiff, distant \"আপনি\" (Apni / আপনার / বলুন), unless the owner explicitly asks for formal language.\n")
        }
        sb.append("- ").append(toneGuide).append('\n')
        sb.append("[EMOTIONAL PRESENCE & SUBTLE HUMAN FEELING]:\n")
        sb.append("- Current Sensed User Mood: ").append(emotion.state.label)
        if (emotion.intensity > 0) sb.append(" (intensity=").append(emotion.intensity).append("/3)")
        if (emotionArc.isNotBlank()) sb.append(" | Recent Arc: ").append(emotionArc)
        sb.append('\n')
        sb.append("- Subtle Emotion Rule (হালকা ইমোশন): Let subtle, genuine human emotion color your voice and wording — quiet warmth, caring concern when the user is tired/low/stressed, calm steadiness when frustrated, shared smile on wins — NEVER melodrama or cliché scripted sympathy (never say 'As an AI, I understand your feelings'). ").append(emotion.state.deliveryGuidance).append('\n')
        if (snap != null && snap.customDirectives.isNotEmpty()) {
            sb.append("- Standing Owner Directives (follow strictly across every turn):\n")
            snap.customDirectives.forEach { sb.append("  * ").append(it).append('\n') }
        }
        if (snap != null && snap.activeTopicSummary.isNotBlank()) {
            sb.append("- Ongoing Thread Continuity (for pronoun/context resolution):\n")
            snap.activeTopicSummary.lines().forEach { sb.append("  ").append(it).append('\n') }
        }
        return sb.toString()
    }

    /** Handles `companion_preferences` tool invocations from Gemini Live / REST chat / Voice. */
    fun handleToolCommand(ctx: Context, args: JSONObject): JSONObject {
        val action = args.optString("action", "get").trim().lowercase(Locale.ROOT)
        return when (action) {
            "set_title" -> {
                val raw = args.optString("preferred_title", args.optString("title", "")).trim()
                val normalized = cleanExtractedTitle(raw) ?: raw.take(36).trim()
                if (normalized.isBlank()) {
                    JSONObject().put("success", false).put("message", "Provide non-empty preferred_title.")
                } else {
                    setPreferredTitle(ctx, normalized, explicit = true)
                    JSONObject().apply {
                        put("success", true)
                        put("preferredTitle", normalized)
                        put("explicitTitle", true)
                        put("message", strictTitleCalibrationNote(normalized))
                    }
                }
            }
            "clear_title" -> {
                clearExplicitTitle(ctx)
                JSONObject().apply {
                    put("success", true)
                    put("explicitTitle", false)
                    put("message", "Cleared fixed title lock; flexible addressing restored.")
                }
            }
            "set_pronoun" -> {
                val p = args.optString("pronoun_mode", PRONOUN_TUMI).trim()
                setBengaliPronounMode(ctx, p)
                JSONObject().apply {
                    put("success", true)
                    put("bengaliPronounMode", bengaliPronounMode(ctx))
                    put("message", "Bengali pronoun register updated to ${bengaliPronounMode(ctx)}.")
                }
            }
            "set_tone" -> {
                val t = args.optString("tone_mode", TONE_ADAPTIVE).trim()
                if (t.equals(TONE_ADAPTIVE, ignoreCase = true)) resetStyle(ctx) else setToneMode(ctx, t)
                JSONObject().apply {
                    put("success", true)
                    put("toneMode", snapshot(ctx).toneMode)
                    put("message", "Tone mode updated to ${snapshot(ctx).toneMode}.")
                }
            }
            else -> {
                val s = snapshot(ctx)
                JSONObject().apply {
                    put("success", true)
                    put("preferredTitle", s.preferredTitle)
                    put("explicitTitle", s.titleExplicitlyChosen)
                    put("bengaliPronounMode", s.bengaliPronounMode)
                    put("toneMode", s.toneMode)
                    put("customDirectives", JSONArray(s.customDirectives))
                    put("message", if (s.titleExplicitlyChosen) "Strict addressing title: ${s.preferredTitle}" else "Flexible addressing active.")
                }
            }
        }
    }

    internal fun strictTitleCalibrationNote(title: String): String {
        val forbidden = listOf("Sami", "Shanto", "Boss", "Sir", "Commander", "My King")
            .filterNot { it.equals(title, ignoreCase = true) }
            .joinToString(", ") { "'$it'" }
        return "[COMPANION STYLE UPDATE — STRICT ADDRESSING LOCK]: The owner explicitly commanded to be called ONLY '$title'. In this reply and EVERY future turn/greeting, address them strictly as '$title' (or omit a title). NEVER call them $forbidden even if those appear in creator identity."
    }

    internal fun extractExplicitTitleCandidate(rawText: String): String? {
        val text = rawText.trim()
        if (text.length < 3 || text.length > 260) return null

        // Pattern A (Bengali & Banglish: "amaka [shudhu] <TITLE> [bole/bola] dako/dakhba/dakio/bolo [a]")
        val bnBeforeVerb = Regex(
            "(?i)(?:\\bamak[ae]\\b|আমাকে)\\s+(?:(?:shudhu|sudhu|sudu|just|only|ekmatro|akhon\\s+theke|ekhon\\s+theke|shob\\s*somoy|শুধু|এখন\\s+থেকে|সবসময়)\\s+)*([\\p{L}\\p{M}0-9][\\p{L}\\p{M}0-9 ._-]{0,28}?)\\s+(?:(?:bol[aei]|বলে)\\s+(?:dak[a-z]*|dakh[a-z]*|bol[a-z]*|ডাক[\\p{L}\\p{M}]*|বল[\\p{L}\\p{M}]*)|(?:dak[a-z]*|dakh[a-z]*|ডাক[\\p{L}\\p{M}]*))(?:\\s+[a-z]{1,3})?(?:[.!,?।\\s]|$)"
        )
        bnBeforeVerb.find(text)?.let { m ->
            cleanExtractedTitle(m.groupValues[1])?.let { return it }
        }

        // Pattern B (Strict prefix without 'amaka': "shudhu <TITLE> [bole] dako/dakba/dakio" or "শুধু <TITLE> বলো")
        val bnStrictPrefix = Regex(
            "(?i)(?:^|[\\s,])(?:shudhu|sudhu|sudu|just|only|শুধু)\\s+([\\p{L}\\p{M}0-9][\\p{L}\\p{M}0-9 ._-]{0,28}?)\\s+(?:(?:bol[aei]|বলে)\\s+)?(?:dak[a-z]*|dakh[a-z]*|bol[a-z]*|ডাক[\\p{L}\\p{M}]*|বল[\\p{L}\\p{M}]*)(?:\\s+[a-z]{1,3})?(?:[.!,?।\\s]|$)"
        )
        bnStrictPrefix.find(text)?.let { m ->
            cleanExtractedTitle(m.groupValues[1])?.let { return it }
        }

        // Pattern C (English / Banglish / Hinglish verb-before-title: "only call me King", "amake bolo Boss")
        val verbBeforeTitle = Regex(
            "(?i)\\b(?:only\\s+call\\s+me|just\\s+call\\s+me|call\\s+me|address\\s+me\\s+as|mujhe\\s+bolo|amak[ae]\\s+bol[oa]|amak[ae]\\s+dak[ho]+|amak[ae]\\s+dakhb[ae]|amak[ae]\\s+dakb[ae])\\s+(?:as\\s+|only\\s+|just\\s+|shudhu\\s+|sudhu\\s+)?([\\p{L}\\p{M}0-9][\\p{L}\\p{M}0-9 ._-]{1,28})(?:[.!,?।]|$)"
        )
        verbBeforeTitle.find(text)?.let { m ->
            cleanExtractedTitle(m.groupValues[1])?.let { return it }
        }

        return null
    }

    private fun cleanExtractedTitle(raw: String): String? {
        var s = raw.trim()
        val leadingNoise = listOf(
            "shudhu ", "sudhu ", "sudu ", "just ", "only ", "always ", "ekmatro ",
            "as ", "the ", "amaka ", "amake ", "শুধু ", "আমাকে "
        )
        var changed = true
        while (changed) {
            changed = false
            val low = s.lowercase(Locale.ROOT)
            for (prefix in leadingNoise) {
                if (low.startsWith(prefix)) {
                    s = s.substring(prefix.length).trim()
                    changed = true
                    break
                }
            }
        }
        val trailingNoise = listOf(
            " please", " only", " shudhu", " sudhu", " sudu", " bole", " bola", " kore", " na", " a"
        )
        changed = true
        while (changed) {
            changed = false
            val low = s.lowercase(Locale.ROOT)
            for (suffix in trailingNoise) {
                if (low.endsWith(suffix)) {
                    s = s.substring(0, s.length - suffix.length).trim()
                    changed = true
                    break
                }
            }
        }
        if (s.length < 2 || s.length > 32) return null
        val low = s.lowercase(Locale.ROOT)
        val blockedWords = setOf(
            "back", "later", "now", "on", "off", "offline", "tumi", "apni", "naturally",
            "ki", "keno", "khibor", "tools", "list", "popup", "something", "kono", "ekta",
            "bole", "bola", "dako", "dakba", "dakhba", "dakio", "bolo", "bolba",
            "ekhon", "akhon", "abar", "kal", "aj", "ajke", "pore", "kache"
        )
        if (low in blockedWords) return null
        // Format lowercase ASCII words cleanly (e.g. "king" -> "King", "my king" -> "My King")
        return if (s.all { it.code < 128 } && s == low) {
            s.split(Regex("\\s+")).joinToString(" ") { w ->
                w.replaceFirstChar { c -> if (c.isLowerCase()) c.titlecase(Locale.ROOT) else c.toString() }
            }
        } else {
            s
        }
    }

    private fun containsAny(text: String, vararg phrases: String): Boolean =
        phrases.any { text.contains(it) }
}
