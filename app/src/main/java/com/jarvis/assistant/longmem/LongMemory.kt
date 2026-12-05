package com.jarvis.assistant.longmem

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.jarvis.assistant.data.memory.SdCardMemory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.zip.GZIPInputStream

/** The memory categories (the 15 of the spec + daily activity), each stored in one of the spec's storage files. */
enum class Cat(val key: String, val file: String, val title: String) {
    IDENTITY("personal_identity", "personality_profile", "Personal identity"),
    PERSONALITY("personality_profile", "personality_profile", "Personality profile"),
    FAVORITE("favorite_things", "user_preferences", "Favorite things"),
    UNFAVORITE("unfavorite_things", "user_preferences", "Unfavorite things"),
    LIFE_EVENT("important_life_events", "important_events", "Important life events"),
    EXPERIENCE("important_experiences", "important_events", "Important experiences"),
    CONVERSATION("important_conversations", "important_conversations", "Important conversations"),
    RELATIONSHIP("relationship_context", "relationship_context", "Relationship context"),
    GOAL("goals_and_dreams", "goals_and_dreams", "Goals and dreams"),
    DECISION("important_decisions", "important_events", "Important decisions"),
    PROJECT("personal_projects", "project_memory", "Personal projects"),
    LEARNING("learning_history", "important_events", "Learning history"),
    WORK_PREF("work_preferences", "user_preferences", "Work preferences"),
    IDEA("important_ideas", "important_events", "Important ideas"),
    DAILY("daily_activity", "daily_activity", "Daily activity"),
    PRIVATE("approved_private_memory", "approved_private_memory", "Approved private memories");

    companion object {
        fun from(s: String?): Cat? {
            val t = s?.trim()?.lowercase(Locale.ROOT)?.replace(' ', '_') ?: return null
            return values().firstOrNull { it.key == t || it.name.lowercase(Locale.ROOT) == t }
        }
        val FILES = values().map { it.file }.distinct().filter { it != "approved_private_memory" }
    }
}

/** One memory. Every memory carries date, context, source, importance and a verification status. */
data class Mem(
    val id: String = UUID.randomUUID().toString().take(8),
    val cat: String,
    var text: String,
    var importance: Int = 3,
    var source: String = "user_said",   // user_said | conversation | inferred | approved
    var verified: Boolean = true,
    val createdAt: Long = System.currentTimeMillis(),
    var updatedAt: Long = System.currentTimeMillis(),
    var context: String = "",
    var subject: String = "",
    var data: JSONObject = JSONObject()
) {
    fun toJson(): JSONObject = JSONObject().put("id", id).put("cat", cat).put("text", text).put("importance", importance)
        .put("source", source).put("verified", verified).put("createdAt", createdAt).put("updatedAt", updatedAt)
        .put("context", context).put("subject", subject).put("data", data)

    companion object {
        fun fromJson(o: JSONObject): Mem = Mem(
            id = o.optString("id", UUID.randomUUID().toString().take(8)), cat = o.optString("cat"), text = o.optString("text"),
            importance = o.optInt("importance", 3), source = o.optString("source", "user_said"), verified = o.optBoolean("verified", true),
            createdAt = o.optLong("createdAt", System.currentTimeMillis()), updatedAt = o.optLong("updatedAt", System.currentTimeMillis()),
            context = o.optString("context"), subject = o.optString("subject"), data = o.optJSONObject("data") ?: JSONObject()
        )
    }
}

/**
 * ARKITAK's long-term memory (spec sections 3, 4, 7, 8, 10, 12, 14).
 *
 * Layout on the phone: files/ARKITAK_MEMORY/{personality_profile, user_preferences, important_events,
 * important_conversations, relationship_context, goals_and_dreams, project_memory, daily_activity}.json,
 * conversation_history/<date>.jsonl (the last 15 days in full), archive/ (older days, gzip), audit_log.jsonl, backup/.
 * Approved private memories live only in an encrypted store. Nothing is ever invented: a recall that finds nothing says so.
 */
object LongMemory {
    private const val TAG = "LongMemory"
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val items = ArrayList<Mem>()
    private val pending = ArrayList<Mem>()
    private var loaded = false
    private var backupJob: Job? = null
    const val HISTORY_DAYS = 15

    /** Tools that act on the phone or on other people: each call is written to the audit log (spec 14.6). */
    val AUDITED_TOOLS = setOf(
        "send_sms", "call_contact", "whatsapp_call", "send_whatsapp_message", "file_manager", "download_file", "terminal_run", "terminal_task",
        "unlock_phone", "unlock_app", "set_alarm", "set_timer", "ringer_mode", "do_not_disturb", "close_app", "set_system_setting",
        "device_action", "clipboard_set", "memory_forget", "memory_export", "chat_proxy", "control_device_setting", "lock_screen",
        "camera_look", "screen_monitor", "open_facebook_story", "add_contact", "calendar_event", "go_offline_mode", "sleep_mode", "snooze_arkitak",
        "notifications_list", "open_telegram_chat", "ask_claude_code",
        "shizuku", "shizuku_system_control", "shizuku_app_intelligence", "shizuku_permissions_audit",
        "shizuku_hardware_battery", "shizuku_storage_network", "shizuku_diagnostics_ui_media", "shizuku_automation",
        "schedule_task", "pause_scheduled_task", "resume_scheduled_task", "cancel_scheduled_task", "analyze_image",
        "execute_tool_batch", "plan_and_execute", "browse_and_extract", "run_remote_command", "autonomous_intelligence",
        "gaming_mode_control", "gaming_app_freeze", "gaming_command_center", "gaming_smart_cooling"
    )

    // ------------------------------------------------------------------ storage

    fun root(ctx: Context): File = File(ctx.applicationContext.filesDir, "ARKITAK_MEMORY").also { it.mkdirs() }
    private fun histDir(ctx: Context) = File(root(ctx), "conversation_history").also { it.mkdirs() }
    private fun archiveDir(ctx: Context) = File(root(ctx), "archive").also { it.mkdirs() }

    private var privatePrefs: SharedPreferences? = null
    private fun priv(ctx: Context): SharedPreferences? {
        privatePrefs?.let { return it }
        return try {
            val app = ctx.applicationContext
            val key = MasterKey.Builder(app, "arkitak_private_memory_key").setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
            EncryptedSharedPreferences.create(
                app, "arkitak_private_memory", key,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV, EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            ).also { privatePrefs = it }
        } catch (e: Exception) {
            Log.w(TAG, "private store unavailable: ${e.javaClass.simpleName}")
            null
        }
    }

    /**
     * After an update or reinstall: merges LongMemory items and copies missing history/archive files from ALL readable
     * SD / phone storage backup folders (not just a single target and never skipping files whose local JSON already exists).
     */
    fun restoreFromBackupNow(ctx: Context): Int {
        var n = 0
        try {
            val sources = sdReadableDirs(ctx)
            if (sources.isEmpty()) return 0
            val local = root(ctx)
            ensureLoaded(ctx)
            val mergedMemFiles = ArrayList<File>()
            synchronized(lock) {
                for (src in sources) {
                    src.walkTopDown().filter { it.isFile }.forEach { f ->
                        val rel = f.relativeTo(src).path
                        if (f.name.endsWith(".json") && !rel.contains("pending_approvals")) {
                            mergedMemFiles.add(f)
                        } else {
                            val out = File(local, rel)
                            if (!out.exists()) {
                                out.parentFile?.mkdirs()
                                f.copyTo(out, overwrite = false)
                                n++
                            }
                        }
                    }
                }
                for (f in mergedMemFiles.sortedBy { it.lastModified() }) {
                    try {
                        val rootObj = JSONObject(f.readText(Charsets.UTF_8))
                        val arr = rootObj.optJSONArray("memories") ?: continue
                        for (i in 0 until arr.length()) {
                            val o = arr.optJSONObject(i) ?: continue
                            val m = Mem.fromJson(o)
                            if (m.text.isBlank() || neverStore(m.text)) continue
                            val cat = Cat.from(m.cat) ?: continue
                            val dup = items.any {
                                it.id == m.id || (it.cat == cat.key && (norm(it.text) == norm(m.text) || similar(it.text, m.text)))
                            }
                            if (!dup) {
                                items.add(m.copy(cat = cat.key))
                                n++
                            }
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "merge ${f.name} skipped: ${e.message}")
                    }
                }
            }
            if (n > 0) {
                persist(ctx)
            }
        } catch (e: Exception) { Log.w(TAG, "long memory restore failed: ${e.message}") }
        return n
    }

    fun ensureLoaded(ctx: Context) {
        synchronized(lock) {
            if (loaded) return
            restoreFromSdIfEmpty(ctx)
            items.clear(); pending.clear()
            for (f in Cat.FILES) {
                val file = File(root(ctx), "$f.json")
                if (!file.exists()) continue
                try {
                    val arr = JSONObject(file.readText(Charsets.UTF_8)).optJSONArray("memories") ?: continue
                    for (i in 0 until arr.length()) items.add(Mem.fromJson(arr.getJSONObject(i)))
                } catch (e: Exception) { Log.w(TAG, "could not read $f: ${e.message}") }
            }
            try {
                val pf = File(root(ctx), "pending_approvals.json")
                if (pf.exists()) {
                    val arr = JSONObject(pf.readText(Charsets.UTF_8)).optJSONArray("pending") ?: JSONArray()
                    for (i in 0 until arr.length()) pending.add(Mem.fromJson(arr.getJSONObject(i)))
                }
            } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("LongMemory", e) }
            priv(ctx)?.all?.forEach { (k, v) ->
                if (k.startsWith("m:") && v is String) try { items.add(Mem.fromJson(JSONObject(v))) } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("LongMemory", e) }
            }
            loaded = true
        }
    }

    private fun persist(ctx: Context) {
        val app = ctx.applicationContext
        synchronized(lock) {
            for (f in Cat.FILES) {
                val arr = JSONArray()
                items.filter { it.cat != Cat.PRIVATE.key && (Cat.from(it.cat)?.file ?: "important_events") == f }.forEach { arr.put(it.toJson()) }
                val file = File(root(app), "$f.json")
                try {
                    val tmp = File(root(app), "$f.json.tmp")
                    tmp.writeText(JSONObject().put("memories", arr).toString(1), Charsets.UTF_8)
                    if (!tmp.renameTo(file)) { file.writeText(tmp.readText(Charsets.UTF_8), Charsets.UTF_8); tmp.delete() }
                } catch (e: Exception) { Log.w(TAG, "write $f failed: ${e.message}") }
            }
            try {
                val pa = JSONArray(); pending.forEach { pa.put(it.toJson()) }
                File(root(app), "pending_approvals.json").writeText(JSONObject().put("pending", pa).toString(1), Charsets.UTF_8)
            } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("LongMemory", e) }
            priv(app)?.let { p ->
                val e = p.edit()
                p.all.keys.filter { it.startsWith("m:") }.forEach { e.remove(it) }
                items.filter { it.cat == Cat.PRIVATE.key }.forEach { e.putString("m:${it.id}", it.toJson().toString()) }
                e.commit()
            }
        }
        scheduleBackup(app)
    }

    /** A copy of everything (never the private store) goes to a dated backup and, if on, to the SD card, a little later. */
    private fun scheduleBackup(app: Context) {
        backupJob?.cancel()
        backupJob = io.launch {
            delay(5_000L)
            try {
                val stamp = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
                val bdir = File(root(app), "backup").also { it.mkdirs() }
                File(bdir, "memory-$stamp.json").writeText(exportJson(app, includePrivate = false), Charsets.UTF_8)
                bdir.listFiles()?.sortedByDescending { it.name }?.drop(7)?.forEach { it.delete() }
                mirrorToSd(app)
            } catch (e: Exception) { Log.w(TAG, "backup failed: ${e.message}") }
        }
    }

    private fun sdDir(ctx: Context): File? {
        if (!SdCardMemory.isEnabled(ctx)) return null
        val t = SdCardMemory.target(ctx) ?: return null
        return File(t.dir, "longmem").also { it.mkdirs() }
    }

    private fun sdReadableDirs(ctx: Context): List<File> {
        val out = ArrayList<File>()
        val seen = HashSet<String>()
        for (base in SdCardMemory.readableDirs(ctx)) {
            val lm = File(base, "longmem")
            if (lm.isDirectory && seen.add(lm.absolutePath)) out.add(lm)
            val legacyLm = File(base, "ARKITAK_MEMORY")
            if (legacyLm.isDirectory && seen.add(legacyLm.absolutePath)) out.add(legacyLm)
            val hasDirectLongMemFiles = Cat.FILES.any { File(base, "$it.json").exists() } ||
                File(base, "conversation_history").isDirectory ||
                File(base, "archive").isDirectory
            if (hasDirectLongMemFiles && seen.add(base.absolutePath)) out.add(base)
        }
        return out
    }

    private fun mirrorToSd(app: Context) {
        if (!SdCardMemory.restoreDone(app)) return // never write over an old copy before it was brought back
        val dst = sdDir(app) ?: return
        val src = root(app)
        src.walkTopDown().filter { it.isFile && !it.path.contains("/backup/") }.forEach { f ->
            val rel = f.relativeTo(src)
            val out = File(dst, rel.path); out.parentFile?.mkdirs()
            if (!out.exists() || out.lastModified() < f.lastModified()) f.copyTo(out, overwrite = true)
        }
    }

    private fun restoreFromSdIfEmpty(ctx: Context) {
        try {
            val local = root(ctx)
            if (Cat.FILES.any { File(local, "$it.json").exists() }) return
            val sources = sdReadableDirs(ctx)
            if (sources.isEmpty()) return
            for (src in sources) {
                if (src.listFiles().isNullOrEmpty()) continue
                src.walkTopDown().filter { it.isFile }.forEach { f ->
                    val out = File(local, f.relativeTo(src).path)
                    if (!out.exists()) {
                        out.parentFile?.mkdirs()
                        f.copyTo(out, overwrite = false)
                    }
                }
            }
            Log.i(TAG, "memory restored from the SD card")
        } catch (e: Exception) { Log.w(TAG, "SD restore failed: ${e.message}") }
    }

    // ------------------------------------------------------------------ rules

    /** Secrets (passwords, PINs, OTPs, payment cards, API keys, gov IDs) never go into memory (the Vault is for those). */
    fun neverStore(text: String): Boolean =
        com.jarvis.assistant.data.memory.MemorySecretScanner.looksLikeSecret(text)

    /** Sensitive topics are kept only after the user said yes to saving them. */
    fun isSensitive(text: String): Boolean =
        Regex("""(?i)(\bhealth\b|disease|diagnos|medicine|therapy|depress|religio|political|party member|sexual|salary|income|\bdebt\b|\bloan\b|bank account|passport|\bnid\b|স্বাস্থ্য|রোগ|চিকিৎসা|ওষুধ|ধর্ম|রাজনীতি|বেতন|আয়|ঋণ|ব্যাংক)""").containsMatchIn(text)

    private fun norm(s: String) = s.lowercase(Locale.ROOT).replace(Regex("""[^\p{L}\p{M}\p{N}]+"""), " ").trim()
    private fun tokens(s: String) = norm(s).split(' ').filter { it.length >= 2 }.toSet()
    private fun similar(a: String, b: String): Boolean {
        val x = tokens(a); val y = tokens(b)
        if (x.isEmpty() || y.isEmpty()) return false
        val inter = x.intersect(y).size.toDouble()
        return inter / (x.size + y.size - inter) >= 0.8
    }

    // ------------------------------------------------------------------ add / change / find

    sealed class AddResult {
        data class Saved(val mem: Mem) : AddResult()
        data class Updated(val mem: Mem) : AddResult()
        data class NeedsApproval(val mem: Mem) : AddResult()
        data class Refused(val why: String) : AddResult()
    }

    fun add(ctx: Context, m: Mem, approved: Boolean = false): AddResult {
        ensureLoaded(ctx)
        val text = m.text.trim()
        if (text.isEmpty()) return AddResult.Refused("There is nothing to save.")
        if (neverStore(text) || neverStore(m.subject) || neverStore(m.context) || neverStore(m.data.toString())) {
            return AddResult.Refused("Passwords, PINs, OTP codes, payment cards, API keys, and government IDs are never kept in memory. They belong in the Vault.")
        }
        val cat = Cat.from(m.cat) ?: return AddResult.Refused("Unknown category '${m.cat}'.")
        m.text = text
        val toPrivate = cat == Cat.PRIVATE
        val sensitive = toPrivate || isSensitive(text)
        if (sensitive && !approved) {
            synchronized(lock) { if (pending.none { similar(it.text, text) }) pending.add(m.copy(cat = if (toPrivate) Cat.PRIVATE.key else cat.key)) }
            persist(ctx)
            return AddResult.NeedsApproval(m)
        }
        val finalCat = if (sensitive) Cat.PRIVATE.key else cat.key
        synchronized(lock) {
            // a project/person entry is one memory per name: update it, do not create another
            val existing = items.firstOrNull {
                it.cat == finalCat && ((m.subject.isNotBlank() && (cat == Cat.PROJECT || cat == Cat.RELATIONSHIP) && it.subject.equals(m.subject, true)) || similar(it.text, text))
            }
            if (existing != null) {
                existing.updatedAt = System.currentTimeMillis()
                existing.importance = maxOf(existing.importance, m.importance)
                if (!existing.verified && m.verified) { existing.verified = true; existing.source = m.source }
                if (existing.text != text && (cat == Cat.PROJECT || cat == Cat.RELATIONSHIP)) existing.text = text
                if (m.context.isNotBlank()) existing.context = m.context
                m.data.keys().forEach { k -> existing.data.put(k, m.data.get(k)) }
                persist(ctx)
                return AddResult.Updated(existing)
            }
            val saved = m.copy(cat = finalCat, importance = m.importance.coerceIn(1, 5), source = if (approved && sensitive) "approved" else m.source)
            items.add(saved)
            persist(ctx)
            return AddResult.Saved(saved)
        }
    }

    fun approve(ctx: Context, id: String): AddResult {
        ensureLoaded(ctx)
        val m = synchronized(lock) { pending.firstOrNull { it.id == id }?.also { pending.remove(it) } } ?: return AddResult.Refused("No such pending item.")
        return add(ctx, m, approved = true)
    }

    fun reject(ctx: Context, id: String) { ensureLoaded(ctx); synchronized(lock) { pending.removeAll { it.id == id } }; persist(ctx) }

    fun pendingList(ctx: Context): List<Mem> { ensureLoaded(ctx); return synchronized(lock) { pending.toList() } }

    fun all(ctx: Context): List<Mem> { ensureLoaded(ctx); return synchronized(lock) { items.toList() } }

    fun byCat(ctx: Context, c: Cat): List<Mem> = all(ctx).filter { it.cat == c.key }.sortedWith(compareByDescending<Mem> { it.importance }.thenByDescending { it.updatedAt })

    fun delete(ctx: Context, id: String): Boolean {
        ensureLoaded(ctx)
        val ok = synchronized(lock) { items.removeAll { it.id == id } }
        if (ok) persist(ctx)
        return ok
    }

    fun deleteAll(ctx: Context) {
        ensureLoaded(ctx)
        synchronized(lock) { items.clear(); pending.clear() }
        persist(ctx)
    }

    fun update(ctx: Context, id: String, newText: String): Boolean {
        ensureLoaded(ctx)
        val m = synchronized(lock) { items.firstOrNull { it.id == id } } ?: return false
        if (neverStore(newText)) return false
        m.text = newText.trim(); m.updatedAt = System.currentTimeMillis()
        persist(ctx)
        return true
    }

    fun search(ctx: Context, query: String, cat: Cat? = null, limit: Int = 8): List<Mem> {
        val q = tokens(query)
        if (q.isEmpty()) return emptyList()
        return all(ctx).filter { cat == null || it.cat == cat.key }
            .map { m -> m to (tokens(m.text + " " + m.subject + " " + m.context).intersect(q).size) }
            .filter { it.second > 0 }
            .sortedWith(compareByDescending<Pair<Mem, Int>> { it.second }.thenByDescending { it.first.importance })
            .take(limit).map { it.first }
    }

    // ------------------------------------------------------------------ conversation history (last 15 days in full)

    private fun dayName(ms: Long) = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(ms))

    fun appendTurn(ctx: Context, user: String, assistant: String, ts: Long = System.currentTimeMillis()) {
        if (user.isBlank() && assistant.isBlank()) return
        val safeUser = com.jarvis.assistant.data.memory.MemorySecretScanner.redactSecrets(user)
        val safeAssistant = com.jarvis.assistant.data.memory.MemorySecretScanner.redactSecrets(assistant)
        try {
            File(histDir(ctx), "${dayName(ts)}.jsonl").appendText(
                JSONObject().put("t", ts).put("u", safeUser).put("a", safeAssistant).toString() + "\n",
                Charsets.UTF_8
            )
        } catch (e: Exception) { Log.w(TAG, "history write failed: ${e.message}") }
    }

    data class Turn(val t: Long, val user: String, val assistant: String)

    fun readDay(ctx: Context, day: String): List<Turn> {
        val f = File(histDir(ctx), "$day.jsonl")
        if (!f.exists()) return emptyList()
        return f.readLines(Charsets.UTF_8).mapNotNull { l -> try { JSONObject(l).let { Turn(it.optLong("t"), it.optString("u"), it.optString("a")) } } catch (_: Exception) { null } }
    }

    private fun readArchiveDay(file: File): List<Turn> {
        if (!file.exists()) return emptyList()
        return try {
            GZIPInputStream(file.inputStream()).bufferedReader(Charsets.UTF_8).use { reader ->
                reader.lineSequence().mapNotNull { line ->
                    try {
                        JSONObject(line).let { o -> Turn(o.optLong("t"), o.optString("u"), o.optString("a")) }
                    } catch (_: Exception) {
                        null
                    }
                }.toList()
            }
        } catch (e: Exception) {
            Log.w(TAG, "archive read failed for ${file.name}: ${e.message}")
            emptyList()
        }
    }

    /** (date, number of turns) for every day still kept in full, newest first. */
    fun historyDays(ctx: Context): List<Pair<String, Int>> =
        (histDir(ctx).listFiles() ?: emptyArray()).filter { it.name.endsWith(".jsonl") }.map { it.name.removeSuffix(".jsonl") }
            .sortedDescending().map { it to readDay(ctx, it).size }

    fun historyFiles(ctx: Context): List<String> = historyDays(ctx).map { it.first }
    fun archiveDirPublic(ctx: Context) = archiveDir(ctx)

    fun searchHistory(ctx: Context, query: String, days: Int = HISTORY_DAYS, limit: Int = 6): List<Pair<String, Turn>> {
        val q = tokens(query)
        if (q.isEmpty()) return emptyList()
        val out = ArrayList<Triple<String, Turn, Int>>()
        for ((day, _) in historyDays(ctx).take(days)) for (t in readDay(ctx, day)) {
            val sc = tokens(t.user + " " + t.assistant).intersect(q).size
            if (sc > 0) out.add(Triple(day, t, sc))
        }
        return out.sortedByDescending { it.third }.take(limit).map { it.first to it.second }
    }

    /**
     * Searches across all existing conversation stores:
     * 1) active `conversation_history/<day>.jsonl` files,
     * 2) compressed `archive/<day>.jsonl.gz` files, and
     * 3) `ChatRepository` turns persisted in `AppPreferences`.
     */
    fun searchAllHistory(
        ctx: Context,
        query: String,
        dateRange: String? = null,
        limit: Int = 8
    ): Result<List<ConversationSearchEngine.SearchHit>> {
        val records = ArrayList<ConversationSearchEngine.TranscriptRecord>()

        (histDir(ctx).listFiles() ?: emptyArray())
            .filter { it.isFile && it.name.endsWith(".jsonl") }
            .sortedByDescending { it.name }
            .forEach { file ->
                val dayKey = file.name.removeSuffix(".jsonl")
                readDay(ctx, dayKey).forEach { turn ->
                    records += ConversationSearchEngine.TranscriptRecord(
                        dayKey = dayKey,
                        timestampMs = turn.t,
                        userText = turn.user,
                        assistantText = turn.assistant,
                        source = "longmem_jsonl"
                    )
                }
            }

        (archiveDir(ctx).listFiles() ?: emptyArray())
            .filter { it.isFile && it.name.endsWith(".jsonl.gz") }
            .sortedByDescending { it.name }
            .forEach { gz ->
                val dayKey = gz.name.removeSuffix(".jsonl.gz")
                readArchiveDay(gz).forEach { turn ->
                    records += ConversationSearchEngine.TranscriptRecord(
                        dayKey = dayKey,
                        timestampMs = turn.t,
                        userText = turn.user,
                        assistantText = turn.assistant,
                        source = "longmem_archive"
                    )
                }
            }

        try {
            val prefsTurns = com.jarvis.assistant.data.preferences.AppPreferences(ctx).loadChatHistory()
            prefsTurns.forEach { t ->
                val u = t.userTranscript.takeIf { it != "(Audio query)" && it != "Spoken user query" }.orEmpty()
                val a = t.jarvisResponse.takeIf { it != "(Audio response)" }.orEmpty()
                if (u.isNotBlank() || a.isNotBlank()) {
                    records += ConversationSearchEngine.TranscriptRecord(
                        dayKey = dayName(t.timestamp),
                        timestampMs = t.timestamp,
                        userText = u,
                        assistantText = a,
                        source = "chat_history"
                    )
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "prefs chat history read failed: ${e.message}")
        }

        return ConversationSearchEngine.search(
            records = records,
            query = query,
            dateRange = dateRange,
            limit = limit
        )
    }

    // ------------------------------------------------------------------ audit log (spec 14.6)

    fun audit(ctx: Context, tool: String, ok: Boolean, note: String) {
        try {
            val f = File(root(ctx), "audit_log.jsonl")
            f.appendText(JSONObject().put("t", System.currentTimeMillis()).put("tool", tool).put("ok", ok).put("note", note.take(120)).toString() + "\n", Charsets.UTF_8)
            if (f.length() > 600_000L) { val keep = f.readLines().takeLast(800); f.writeText(keep.joinToString("\n") + "\n") }
        } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("LongMemory", e) }
    }

    fun auditTail(ctx: Context, n: Int = 30): List<String> = try {
        File(root(ctx), "audit_log.jsonl").takeIf { it.exists() }?.readLines()?.takeLast(n)?.mapNotNull {
            try { JSONObject(it).let { o -> "${SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date(o.optLong("t")))}  ${o.optString("tool")}  ${if (o.optBoolean("ok")) "ok" else "failed"}  ${o.optString("note")}" } } catch (_: Exception) { null }
        }.orEmpty()
    } catch (_: Exception) { emptyList() }

    // ------------------------------------------------------------------ stats / export

    fun storageBytes(ctx: Context): Long = root(ctx).walkTopDown().filter { it.isFile }.sumOf { it.length() }

    fun exportJson(ctx: Context, includePrivate: Boolean): String {
        ensureLoaded(ctx)
        val arr = JSONArray()
        synchronized(lock) { items.filter { includePrivate || it.cat != Cat.PRIVATE.key }.forEach { arr.put(it.toJson()) } }
        return JSONObject().put("app", "ARKITAK").put("exportedAt", System.currentTimeMillis()).put("memories", arr).toString(1)
    }

    // ------------------------------------------------------------------ what the AI is shown at the start of a conversation

    private fun clip(s: String, n: Int) = if (s.length <= n) s else s.take(n - 1) + "…"

    fun promptContext(ctx: Context): String {
        ensureLoaded(ctx)
        val sb = StringBuilder("\n[ARKITAK LONG-TERM MEMORY]\n")
        fun lines(title: String, cats: List<Cat>, n: Int) {
            val l = cats.flatMap { c -> byCat(ctx, c) }.filter { it.verified }.sortedByDescending { it.importance }.take(n)
            if (l.isNotEmpty()) { sb.append(title).append(":\n"); l.forEach { sb.append("- ").append(clip(it.text, 160)).append('\n') } }
        }
        lines("Who the user is / personality / work style", listOf(Cat.IDENTITY, Cat.PERSONALITY, Cat.WORK_PREF), 10)
        lines("Likes", listOf(Cat.FAVORITE), 8)
        lines("Dislikes", listOf(Cat.UNFAVORITE), 6)
        lines("Goals and dreams", listOf(Cat.GOAL), 5)
        lines("Important decisions and events", listOf(Cat.DECISION, Cat.LIFE_EVENT), 5)
        val projects = byCat(ctx, Cat.PROJECT).take(6)
        if (projects.isNotEmpty()) {
            sb.append("Projects:\n")
            projects.forEach { p -> sb.append("- ").append(clip(p.text, 200)).append('\n') }
        }
        val people = byCat(ctx, Cat.RELATIONSHIP).take(8)
        if (people.isNotEmpty()) {
            sb.append("People the user told you about (approved context only):\n")
            people.forEach { sb.append("- ").append(clip(it.text, 160)).append('\n') }
        }
        val since = System.currentTimeMillis() - 48 * 3_600_000L
        val recent = byCat(ctx, Cat.DAILY).filter { it.updatedAt >= since }.take(8)
        if (recent.isNotEmpty()) { sb.append("Last 2 days (activity and unfinished things):\n"); recent.forEach { sb.append("- ").append(clip(it.text, 160)).append('\n') } }
        // the last two days of conversation, a few lines, so "that thing" / "it is done" can be understood
        val dayKeys = historyDays(ctx).map { it.first }.take(2)
        val today = dayName(System.currentTimeMillis())
        val chat = dayKeys.sorted().flatMap { d -> readDay(ctx, d).takeLast(if (d == today) 6 else 4).map { d to it } }
        if (chat.isNotEmpty()) {
            sb.append("Recent chat (older first; use it for context only, never recite it unasked):\n")
            chat.forEach { (d, t) -> sb.append("- [").append(if (d == today) "today" else "earlier").append("] user: ").append(clip(t.user, 100)).append(" | you: ").append(clip(t.assistant, 100)).append('\n') }
        }
        val unconfirmed = all(ctx).filter { !it.verified && it.cat != Cat.PRIVATE.key }.sortedByDescending { it.updatedAt }.take(4)
        if (unconfirmed.isNotEmpty()) {
            sb.append("Unconfirmed observations (NOT facts: never state them as true; if relevant, ask politely to confirm):\n")
            unconfirmed.forEach { sb.append("- ").append(clip(it.text, 140)).append('\n') }
        }
        val pend = pendingList(ctx).take(2)
        if (pend.isNotEmpty()) {
            sb.append("Waiting for the user's permission (ask ONCE at a natural moment: 'may I remember this?'): \n")
            pend.forEach { sb.append("- id ").append(it.id).append(": ").append(clip(it.text, 120)).append('\n') }
        }
        sb.append(
            "Memory rules: use what is listed here naturally and never ask again for something you already know. Do not bring up old private matters unprompted. " +
                "If you do not know or find something, say so; never invent a memory. When the user states a new lasting fact, preference, plan, decision or project update, call memory_save / project_update / person_note " +
                "and say it is saved only if the tool reports success. For 'do you remember...' call memory_recall. Sensitive facts need the user's yes first. If two things could be meant, ask one short clear question. " +
                "Feelings: notice what the user says they feel (happy, worried, frustrated, proud) and answer with matching warmth and help; if you are not sure how they feel, ask instead of assuming; never steer their decisions through their emotions. " +
                "Follow-up: when it fits naturally, gently ask about something unfinished from the last 2 days or a project's progress, and offer useful ideas; never create reminders, messages or other outside actions without the user's permission.\n"
        )
        val body = clip(sb.toString(), 5200)
        return body + try { com.jarvis.assistant.selfimprove.SelfImprove.promptBlock(ctx) } catch (_: Exception) { "" }
    }
}
