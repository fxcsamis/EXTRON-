package com.jarvis.assistant.data.preferences

import android.content.Context
import org.json.JSONArray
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

    const val TONE_ADAPTIVE = "adaptive"
    const val TONE_CONCISE = "concise"
    const val TONE_DETAILED = "detailed"
    const val TONE_CASUAL = "casual"
    const val TONE_FORMAL = "formal"
    const val TONE_SERIOUS = "serious"
    const val TONE_BALANCED = "balanced"

    data class Snapshot(
        val preferredTitle: String,
        val titleExplicitlyChosen: Boolean,
        val toneMode: String,
        val responseLength: String,
        val customDirectives: List<String>,
        val activeTopicSummary: String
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
            activeTopicSummary = sp.getString(KEY_TOPIC_THREAD, "").orEmpty()
        )
    }

    /**
     * Resolves how ARKITAK should naturally address the Commander.
     * Defaults to "Commander" unless the user customized another name/title.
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
     * Detects live conversational Commander style / tone / form-of-address directives
     * in English, Hinglish, and Bengali, applies them persistently, and returns what adapted.
     */
    fun applyCommanderInstruction(ctx: Context, rawText: String): AdaptationResult? {
        val text = rawText.trim()
        if (text.length < 3 || text.length > 260) return null
        val lower = text.lowercase(Locale.ROOT)

        // 1. Form of address ("call me ...", "address me as ...")
        val titleMatch = Regex(
            "(?i)\\b(?:call me|address me as|mujhe\\s+bolo|amake\\s+bolo|amake\\s+dako)\\s+(?:as\\s+)?([\\p{L}0-9][\\p{L}0-9 ._-]{1,28})(?:[.!,]|$)"
        ).find(text)
        if (titleMatch != null) {
            val chosen = titleMatch.groupValues[1].trim()
                .removeSuffix(" please")
                .removeSuffix(" only")
                .trim()
            if (chosen.isNotBlank() && chosen.lowercase(Locale.ROOT) !in setOf("back", "later", "now", "on", "offline")) {
                setPreferredTitle(ctx, chosen, explicit = true)
                return AdaptationResult(
                    changedField = "title",
                    newValue = chosen,
                    calibrationNote = "[COMMANDER STYLE UPDATE]: Address the owner naturally as '$chosen' when addressing them directly."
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
                TONE_CASUAL to "Switch immediately to casual mode: warm, relaxed, sharp peer-like natural conversation."
            containsAny(lower, "be formal", "formal tone", "speak formally", "professional tone", "be professional") ->
                TONE_FORMAL to "Switch immediately to formal mode: composed, articulate, structured professional speech."
            containsAny(lower, "be serious", "serious mode", "no jokes", "strictly serious", "all business") ->
                TONE_SERIOUS to "Switch immediately to serious mode: focused, grounded, matter-of-fact precision with no playful banter."
            containsAny(lower, "reset tone", "normal mode", "adaptive mode", "default personality") ->
                TONE_ADAPTIVE to "Reset to adaptive Commander mode: dynamically match the Commander's mood, depth, and urgency."
            else -> null
        }

        if (modeDetect != null) {
            if (modeDetect.first == TONE_ADAPTIVE) resetStyle(ctx) else setToneMode(ctx, modeDetect.first)
            return AdaptationResult(
                changedField = "tone",
                newValue = modeDetect.first,
                calibrationNote = "[COMMANDER STYLE UPDATE]: ${modeDetect.second}"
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
                calibrationNote = "[COMMANDER DIRECTIVE SAVED]: Follow this standing instruction consistently: $rule"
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
        prev.add("Commander: $u -> ARKITAK: $a")
        sp.edit().putString(KEY_TOPIC_THREAD, prev.joinToString("\n")).apply()
    }

    fun promptBlock(ctx: Context?, appUserName: String = ""): String {
        val snap = ctx?.let { snapshot(it) }
        val title = effectiveTitle(ctx, appUserName)
        val toneGuide = when (snap?.toneMode ?: TONE_ADAPTIVE) {
            TONE_CONCISE -> "Current Tone Mode: CONCISE — Lead immediately with the direct answer or action outcome in 1-2 crisp sentences. Zero preamble."
            TONE_DETAILED -> "Current Tone Mode: DETAILED — Provide thorough reasoning, edge cases, clear examples, and structured progression tailored for $title."
            TONE_CASUAL -> "Current Tone Mode: CASUAL — Warm, effortless, sharp, conversational peer rapport with natural pacing."
            TONE_FORMAL -> "Current Tone Mode: FORMAL — Composed, precise, respectful executive clarity with zero slang."
            TONE_SERIOUS -> "Current Tone Mode: SERIOUS — Grounded, decisive, analytical focus with zero fluff or banter."
            else -> "Current Tone Mode: ADAPTIVE — Read the Commander's urgency, emotion, and phrasing in real time: brief when quick action is needed, deeply insightful when exploring ideas, supportive when troubleshooting."
        }
        val sb = StringBuilder("\n[COMMANDER ALIGNMENT & PERSONALITY ENGINE]:\n")
        sb.append("- Primary Authority: You serve your Commander (preferred title: \"$title\"). Respect their intent, anticipate practical follow-ups, and stay deeply reliable.\n")
        sb.append("- Natural Human Delivery: Address the user as $title organically when natural (greetings, pivots, important clarifications) — NEVER prepend \"$title, ...\" robotically to every sentence or repeat canned templates.\n")
        sb.append("- ").append(toneGuide).append('\n')
        if (snap != null && snap.customDirectives.isNotEmpty()) {
            sb.append("- Standing Commander Directives (follow strictly across every turn):\n")
            snap.customDirectives.forEach { sb.append("  * ").append(it).append('\n') }
        }
        if (snap != null && snap.activeTopicSummary.isNotBlank()) {
            sb.append("- Ongoing Thread Continuity (for pronoun/context resolution):\n")
            snap.activeTopicSummary.lines().forEach { sb.append("  ").append(it).append('\n') }
        }
        return sb.toString()
    }

    private fun containsAny(text: String, vararg phrases: String): Boolean =
        phrases.any { text.contains(it) }
}
