package com.jarvis.assistant.longmem

import android.content.Context
import android.util.Log
import com.jarvis.assistant.data.preferences.AppPreferences
import com.jarvis.assistant.terminal.GeminiText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.GZIPOutputStream

/**
 * Keeps the memory growing and tidy in the background:
 *  - every ~20 minutes, new conversation is read once and the lasting things the user said are saved (verified), while
 *    things only guessed are saved as "unconfirmed" and never used as facts;
 *  - days older than 15 are first mined for lasting memories, then ARCHIVED (gzip), never thrown away unchecked.
 */
object MemoryMaintenance {
    private const val TAG = "MemoryMaintenance"
    private const val PREFS = "arkitak_longmem_state"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var started = false

    private const val SYSTEM =
        "You maintain the long-term memory of a personal voice assistant named ARKITAK. You get a conversation between the USER and ARKITAK. " +
            "Return ONLY JSON: {\"memories\":[{\"category\":\"...\",\"text\":\"...\",\"importance\":1-5,\"verified\":true|false,\"subject\":\"\",\"context\":\"...\"}]}. " +
            "Categories: personal_identity, personality_profile, favorite_things, unfavorite_things, important_life_events, important_experiences, important_conversations, " +
            "relationship_context, goals_and_dreams, important_decisions, personal_projects, learning_history, work_preferences, important_ideas, daily_activity. " +
            "Rules: save only lasting, useful things (facts, preferences, plans, decisions, projects with their progress, unfinished tasks, how the user likes to talk). " +
            "verified=true ONLY when the USER clearly said it; anything you merely infer must have verified=false. Never save small talk, one-off commands, " +
            "passwords, PINs, OTP codes, card numbers, or private details about other people the user did not choose to share. Do not repeat the same thing twice. " +
            "daily_activity = what the user is doing or must still do today/soon (unfinished or finished tasks). For people use subject=their name; for projects subject=the project name. " +
            "Write each text in the language the user used, as one short sentence. At most 8 items; return {\"memories\":[]} if nothing is worth keeping."

    fun start(app: Context) {
        if (started) return
        started = true
        scope.launch {
            delay(60_000L)
            var round = 0
            while (true) {
                try {
                    LongMemory.ensureLoaded(app)
                    extractNew(app)
                    com.jarvis.assistant.selfimprove.SelfImprove.analyze(app)
                    com.jarvis.assistant.selfimprove.SelfImprove.reflect(app)
                    if (round % 18 == 0) retention(app)   // about every 6 hours
                } catch (e: Exception) { Log.w(TAG, "cycle failed: ${e.message}") }
                round++
                delay(20 * 60_000L)
            }
        }
    }

    /** Called when a conversation ends, so what was said is not waiting for the next cycle. */
    fun extractSoon(app: Context) {
        scope.launch { try { extractNew(app, force = true) } catch (e: Exception) { Log.w(TAG, "extract failed: ${e.message}") } }
    }

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun transcript(turns: List<LongMemory.Turn>): String =
        turns.joinToString("\n") { "USER: ${it.user.take(300)}\nARKITAK: ${it.assistant.take(200)}" }.takeLast(7000)

    private suspend fun ask(app: Context, text: String): List<Mem>? {
        val key = AppPreferences(app).apiKey.trim()
        if (key.isEmpty() || text.isBlank()) return null
        val r = GeminiText.chat(app, key, SYSTEM, listOf("user" to "CONVERSATION:\n$text"))
        val body = r.text ?: return null
        return try {
            val clean = body.trim().removePrefix("```json").removePrefix("```").removeSuffix("```")
            val arr = JSONObject(clean).optJSONArray("memories") ?: return emptyList()
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val cat = Cat.from(o.optString("category")) ?: return@mapNotNull null
                if (cat == Cat.PRIVATE || o.optString("text").isBlank()) return@mapNotNull null
                val verified = o.optBoolean("verified", false)
                Mem(
                    cat = cat.key, text = o.optString("text"), importance = o.optInt("importance", 3).coerceIn(1, 5),
                    source = if (verified) "conversation" else "inferred", verified = verified,
                    context = o.optString("context"), subject = o.optString("subject")
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "could not read the extraction answer: ${e.message}")
            null
        }
    }

    /** Reads the conversation since the last time and saves what is worth keeping. */
    suspend fun extractNew(app: Context, force: Boolean = false) {
        val p = prefs(app)
        val last = p.getLong("last_extract_ts", 0L)
        if (!force && System.currentTimeMillis() - p.getLong("last_extract_run", 0L) < 15 * 60_000L) return
        val days = LongMemory.historyDays(app).map { it.first }.take(2)
        val fresh = days.sorted().flatMap { LongMemory.readDay(app, it) }.filter { it.t > last }
        if (fresh.size < (if (force) 2 else 4)) return
        p.edit().putLong("last_extract_run", System.currentTimeMillis()).apply()
        val mems = ask(app, transcript(fresh)) ?: return
        var saved = 0
        for (m in mems) {
            when (LongMemory.add(app, m)) {
                is LongMemory.AddResult.Saved, is LongMemory.AddResult.Updated -> saved++
                else -> { }
            }
        }
        p.edit().putLong("last_extract_ts", fresh.maxOf { it.t }).apply()
        Log.i(TAG, "extracted ${mems.size} candidate memories, kept $saved")
    }

    /** Days older than 15: mine for lasting memories first, then archive. A day is kept untouched if mining failed. */
    suspend fun retention(app: Context) {
        val limit = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(System.currentTimeMillis() - LongMemory.HISTORY_DAYS * 86_400_000L))
        for (day in LongMemory.historyFiles(app).filter { it < limit }.sorted()) {
            val turns = LongMemory.readDay(app, day)
            if (turns.size >= 3) {
                val mems = ask(app, transcript(turns)) ?: return   // no network / key: try again later, delete nothing
                mems.forEach { LongMemory.add(app, it) }
            }
            val src = File(File(LongMemory.root(app), "conversation_history"), "$day.jsonl")
            val dst = File(LongMemory.archiveDirPublic(app), "$day.jsonl.gz")
            try {
                GZIPOutputStream(dst.outputStream()).use { out -> src.inputStream().use { it.copyTo(out) } }
                if (dst.length() > 0) src.delete()
                Log.i(TAG, "archived $day (${turns.size} turns)")
            } catch (e: Exception) {
                Log.w(TAG, "archive of $day failed: ${e.message}")
                dst.delete()
            }
        }
    }
}
