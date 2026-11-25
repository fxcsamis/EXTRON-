package com.jarvis.assistant.longmem

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.jarvis.assistant.util.ActivityLauncherHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** The voice/chat tools for the memory system. Every answer is what the store really holds, or an honest "nothing found". */
object LongMemoryTools {

    val TOOL_NAMES = setOf(
        "memory_save", "memory_recall", "search_past_conversations", "memory_forget", "memory_update", "project_update", "person_note",
        "profile_get", "memory_stats", "memory_export", "memory_approve", "open_memory_dashboard"
    )

    private fun ok(m: String) = JSONObject().put("success", true).put("message", m)
    private fun fail(m: String) = JSONObject().put("success", false).put("message", m)
    private fun fmt(ms: Long) = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date(ms))

    private fun describe(r: LongMemory.AddResult): JSONObject = when (r) {
        is LongMemory.AddResult.Saved -> ok("Saved (id ${r.mem.id}) under ${r.mem.cat}.").put("id", r.mem.id)
        is LongMemory.AddResult.Updated -> ok("Already known: updated the existing memory (id ${r.mem.id}) instead of making a copy.").put("id", r.mem.id)
        is LongMemory.AddResult.NeedsApproval -> fail("This is sensitive, so it is NOT saved yet. Ask the user: \"May I remember this: ${r.mem.text}?\" After a clear yes call memory_approve with id ${r.mem.id}.")
            .put("requires_confirmation", true).put("pending_id", r.mem.id)
        is LongMemory.AddResult.Refused -> fail(r.why)
    }

    private fun memJson(m: Mem) = JSONObject().put("id", m.id).put("category", m.cat).put("text", m.text).put("importance", m.importance)
        .put("verified", m.verified).put("source", m.source).put("saved", fmt(m.createdAt)).put("updated", fmt(m.updatedAt))
        .put("subject", m.subject).put("context", m.context)

    suspend fun handle(name: String, context: Context, args: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        val ctx = context.applicationContext
        try {
            when (name) {
                "memory_save" -> {
                    val cat = Cat.from(args.optString("category")) ?: return@withContext fail("Unknown category. Use one of: ${Cat.values().joinToString { it.key }}.")
                    val verified = args.optBoolean("verified", true)
                    val m = Mem(
                        cat = cat.key, text = args.optString("text"), importance = args.optInt("importance", 3).coerceIn(1, 5),
                        source = if (verified) "user_said" else "inferred", verified = verified,
                        context = args.optString("context"), subject = args.optString("subject")
                    )
                    describe(LongMemory.add(ctx, m, approved = args.optBoolean("confirmed", false)))
                }
                "memory_approve" -> {
                    val id = args.optString("id")
                    if (args.optBoolean("approve", true)) describe(LongMemory.approve(ctx, id)) else { LongMemory.reject(ctx, id); ok("Not saved, as the user decided.") }
                }
                "memory_recall" -> {
                    val q = args.optString("query")
                    if (q.isBlank()) return@withContext fail("What should I look for?")
                    val cat = Cat.from(args.optString("category"))
                    val mem = LongMemory.search(ctx, q, cat, 8)
                    val hist = LongMemory.searchHistory(ctx, q, args.optInt("days", LongMemory.HISTORY_DAYS).coerceIn(1, 15), 6)
                    if (mem.isEmpty() && hist.isEmpty()) return@withContext ok("Nothing matching '$q' was found in the memory or the last 15 days of conversation. Say so honestly; do not guess.").put("found", false)
                    val a = JSONArray(); mem.forEach { a.put(memJson(it)) }
                    val h = JSONArray(); hist.forEach { (d, t) -> h.put(JSONObject().put("date", d).put("user_said", t.user.take(300)).put("arkitak_said", t.assistant.take(300))) }
                    ok("Found ${mem.size} saved memory(ies) and ${hist.size} conversation moment(s).").put("found", true).put("memories", a).put("conversations", h)
                }
                "search_past_conversations" -> {
                    val q = args.optString("query").trim()
                    if (q.isBlank()) return@withContext fail("What should I search past conversations for?")
                    val dateRange = args.optString("date_range").trim().ifBlank { null }
                    val limit = args.optInt("limit", 8).coerceIn(1, 20)
                    val searchResult = LongMemory.searchAllHistory(ctx, q, dateRange, limit)
                    val hits = searchResult.getOrElse { err ->
                        return@withContext fail(err.message ?: "Invalid conversation search parameters.")
                    }
                    if (hits.isEmpty()) {
                        return@withContext ok(
                            "No past conversation moments matching '$q'${if (dateRange != null) " in '$dateRange'" else ""} were found. Say so honestly; do not guess."
                        ).put("found", false).put("matches", JSONArray())
                    }
                    val arr = JSONArray()
                    val timeFmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
                    hits.forEach { hit ->
                        arr.put(
                            JSONObject()
                                .put("date", hit.record.dayKey)
                                .put("time", if (hit.record.timestampMs > 0L) timeFmt.format(Date(hit.record.timestampMs)) else hit.record.dayKey)
                                .put("source", hit.record.source)
                                .put("score", kotlin.math.round(hit.score * 100.0) / 100.0)
                                .put("snippet", hit.snippet)
                                .put("user_said", hit.record.userText.take(350))
                                .put("arkitak_said", hit.record.assistantText.take(350))
                        )
                    }
                    ok("Found ${hits.size} matching conversation moment(s).")
                        .put("found", true)
                        .put("count", hits.size)
                        .put("matches", arr)
                }
                "memory_forget" -> {
                    val id = args.optString("id"); val q = args.optString("query")
                    val targets = if (id.isNotBlank()) LongMemory.all(ctx).filter { it.id == id } else LongMemory.search(ctx, q, null, 5)
                    if (targets.isEmpty()) return@withContext fail("No saved memory matches that.")
                    if (!args.optBoolean("confirmed", false)) {
                        val a = JSONArray(); targets.forEach { a.put(memJson(it)) }
                        return@withContext fail("Not deleted yet. Read these to the user and ask for a clear yes, then call again with confirmed=true.").put("requires_confirmation", true).put("would_delete", a)
                    }
                    targets.forEach { LongMemory.delete(ctx, it.id) }
                    LongMemory.audit(ctx, "memory_forget", true, "${targets.size} deleted")
                    ok("Deleted ${targets.size} memory(ies).")
                }
                "memory_update" -> if (LongMemory.update(ctx, args.optString("id"), args.optString("text"))) ok("Updated.") else fail("Could not update (unknown id, or the text contains a secret such as a password, PIN, card number, API key, or government ID).")
                "project_update" -> {
                    val pname = args.optString("name").trim()
                    if (pname.isEmpty()) return@withContext fail("Which project?")
                    val old = LongMemory.byCat(ctx, Cat.PROJECT).firstOrNull { it.subject.equals(pname, true) }
                    val d = old?.data ?: JSONObject()
                    fun merge(key: String, v: String) { if (v.isNotBlank()) d.put(key, if (key in setOf("completed", "pending", "decisions", "plans")) listOf(d.optString(key), v).filter { it.isNotBlank() }.joinToString("; ") else v) }
                    merge("description", args.optString("description")); merge("status", args.optString("status"))
                    merge("completed", args.optString("completed")); merge("pending", args.optString("pending"))
                    merge("decisions", args.optString("decision")); merge("plans", args.optString("plan"))
                    if (!d.has("started")) d.put("started", fmt(System.currentTimeMillis()))
                    val text = "Project $pname" + listOf("description", "status", "completed", "pending", "decisions", "plans").mapNotNull { k ->
                        d.optString(k).takeIf { it.isNotBlank() }?.let { "$k: $it" }
                    }.joinToString(" | ", prefix = " — ")
                    describe(LongMemory.add(ctx, Mem(cat = Cat.PROJECT.key, text = text, importance = 4, subject = pname, data = d)))
                }
                "person_note" -> {
                    val who = args.optString("name").trim()
                    if (who.isEmpty()) return@withContext fail("Who is the person?")
                    val old = LongMemory.byCat(ctx, Cat.RELATIONSHIP).firstOrNull { it.subject.equals(who, true) }
                    val d = old?.data ?: JSONObject()
                    args.optString("relation").takeIf { it.isNotBlank() }?.let { d.put("relation", it) }
                    args.optString("note").takeIf { it.isNotBlank() }?.let { d.put("notes", listOf(d.optString("notes"), it).filter { s -> s.isNotBlank() }.joinToString("; ")) }
                    args.optString("followup").takeIf { it.isNotBlank() }?.let { d.put("followup", it) }
                    val text = "$who" + listOf("relation", "notes", "followup").mapNotNull { k -> d.optString(k).takeIf { it.isNotBlank() }?.let { "$k: $it" } }.joinToString(" | ", prefix = " — ")
                    describe(LongMemory.add(ctx, Mem(cat = Cat.RELATIONSHIP.key, text = text, importance = 3, subject = who, data = d)))
                }
                "profile_get" -> {
                    val a = JSONArray()
                    listOf(Cat.IDENTITY, Cat.PERSONALITY, Cat.WORK_PREF, Cat.FAVORITE, Cat.UNFAVORITE, Cat.GOAL).forEach { c -> LongMemory.byCat(ctx, c).filter { it.verified }.take(12).forEach { a.put(memJson(it)) } }
                    ok(if (a.length() == 0) "Nothing is saved about the user yet." else "${a.length()} profile item(s).").put("profile", a)
                }
                "memory_stats" -> {
                    val per = JSONObject(); LongMemory.all(ctx).groupBy { it.cat }.forEach { (k, v) -> per.put(k, v.size) }
                    val days = LongMemory.historyDays(ctx)
                    ok("Memory uses ${LongMemory.storageBytes(ctx) / 1024} KB.").put("memories_by_category", per).put("total", LongMemory.all(ctx).size)
                        .put("conversation_days_kept", days.size).put("conversation_turns_kept", days.sumOf { it.second }).put("waiting_for_permission", LongMemory.pendingList(ctx).size)
                }
                "memory_export" -> {
                    val priv = args.optBoolean("include_private", false)
                    if (priv && !args.optBoolean("confirmed", false)) return@withContext fail("Private memories are only exported after a clear yes. Ask, then call again with confirmed=true.").put("requires_confirmation", true)
                    val fileName = "ARKITAK-memory-${SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())}.json"
                    val json = LongMemory.exportJson(ctx, priv)
                    val where = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val cv = ContentValues().apply {
                            put(MediaStore.Downloads.DISPLAY_NAME, fileName); put(MediaStore.Downloads.MIME_TYPE, "application/json")
                            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                        }
                        val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv) ?: return@withContext fail("Android would not create the file.")
                        ctx.contentResolver.openOutputStream(uri)?.use { it.write(json.toByteArray()) }
                        "Downloads/$fileName"
                    } else {
                        val f = File(ctx.getExternalFilesDir("exports"), fileName); f.writeText(json); f.path
                    }
                    LongMemory.audit(ctx, "memory_export", true, where)
                    ok("Exported to $where.")
                }
                "open_memory_dashboard" -> {
                    ActivityLauncherHelper.startActivitySafely(ctx, Intent(ctx, MemoryDashboardActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    ok("The Memory Dashboard is open: the user can see, edit, export or delete anything there.")
                }
                else -> fail("Unknown tool: $name")
            }
        } catch (e: Exception) {
            fail("${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun tool(name: String, desc: String, props: List<Triple<String, String, String>> = emptyList(), required: List<String> = emptyList()): JSONObject {
        val p = JSONObject()
        props.forEach { (k, type, d) -> p.put(k, JSONObject().put("type", type).put("description", d)) }
        val params = JSONObject().put("type", "OBJECT").put("properties", p)
        if (required.isNotEmpty()) params.put("required", JSONArray(required))
        return JSONObject().put("name", name).put("description", desc).put("parameters", params)
    }

    fun declarations(): List<JSONObject> = listOf(
        tool("memory_save", "Saves one lasting thing the user told you (a fact about them, a preference, a plan, a decision, an event, a goal, an idea, something they are learning). Do not save small talk. Categories: ${Cat.values().joinToString { it.key }}. Duplicates are merged. Sensitive topics (health, money, religion, politics) are held until the user says yes (then memory_approve). Passwords/PINs are refused. Say 'saved' only if the tool says success.",
            listOf(Triple("category", "STRING", "One of the categories"), Triple("text", "STRING", "The memory as one short sentence in the user's language"),
                Triple("importance", "INTEGER", "1 (minor) to 5 (very important)"), Triple("subject", "STRING", "Person or project name if relevant"),
                Triple("context", "STRING", "Why/when it came up"), Triple("verified", "BOOLEAN", "True only if the user clearly said it; false for your own guess"),
                Triple("confirmed", "BOOLEAN", "True only if the user already said yes to saving this sensitive thing")), listOf("category", "text")),
        tool("memory_approve", "After the user answers whether a held (sensitive) memory may be remembered: approve=true saves it, approve=false drops it.",
            listOf(Triple("id", "STRING", "The pending id"), Triple("approve", "BOOLEAN", "True to save, false to drop")), listOf("id")),
        tool("memory_recall", "Searches the saved memories AND the last 15 days of conversation. Use for 'do you remember...', 'what did I say about...', 'when did we talk about...'. If it finds nothing, say so; never invent.",
            listOf(Triple("query", "STRING", "What to look for"), Triple("category", "STRING", "Optional category"), Triple("days", "INTEGER", "How many days of conversation to search (1-15)")), listOf("query")),
        tool("search_past_conversations", "Searches full past conversation history (active JSONL logs, archived gzip logs, and recent chat history) by keywords and optional date_range ('today', 'yesterday', 'last_7_days', 'YYYY-MM-DD', 'YYYY-MM-DD..YYYY-MM-DD'). Returns chronological snippets and dates. Never invent results if nothing matches.",
            listOf(
                Triple("query", "STRING", "Keywords or phrase from the past discussion"),
                Triple("date_range", "STRING", "Optional filter: today, yesterday, last_7_days, last_week, YYYY-MM-DD, or YYYY-MM-DD..YYYY-MM-DD"),
                Triple("limit", "INTEGER", "Max results to return (1-20, default 8)")
            ), listOf("query")),
        tool("memory_forget", "Deletes saved memories that match. NEVER on the first call: it returns what would be deleted. Read it to the user, get a clear yes, then call again with confirmed=true.",
            listOf(Triple("id", "STRING", "Memory id"), Triple("query", "STRING", "Or words describing it"), Triple("confirmed", "BOOLEAN", "True only after the user said yes"))),
        tool("memory_update", "Corrects the text of a saved memory.", listOf(Triple("id", "STRING", "Memory id"), Triple("text", "STRING", "New text")), listOf("id", "text")),
        tool("project_update", "Creates or updates the memory of ONE project (one entry per project, never a duplicate): description, status, what is completed, what is pending, decisions, plans. Call it whenever the user tells you news about a project.",
            listOf(Triple("name", "STRING", "Project name"), Triple("description", "STRING", "What it is"), Triple("status", "STRING", "Current progress"), Triple("completed", "STRING", "A task just completed"),
                Triple("pending", "STRING", "A pending task"), Triple("decision", "STRING", "An important decision"), Triple("plan", "STRING", "A future plan")), listOf("name")),
        tool("person_note", "Saves context about a person the user chose to tell you about (friend, family, client): relation, a note, a follow-up. One entry per person. Never collect sensitive details they did not offer.",
            listOf(Triple("name", "STRING", "Person"), Triple("relation", "STRING", "friend, client, ..."), Triple("note", "STRING", "What is worth remembering"), Triple("followup", "STRING", "A follow-up to do")), listOf("name")),
        tool("profile_get", "Returns what is saved about the user (identity, personality, work style, likes, dislikes, goals). Use for 'what do you know about me'."),
        tool("memory_stats", "Shows how many memories there are per category, how many days of conversation are kept, storage used, and what waits for permission."),
        tool("memory_export", "Exports all memories (not the private ones unless include_private and a clear yes) as a JSON file in Downloads.",
            listOf(Triple("include_private", "BOOLEAN", "Also export approved private memories"), Triple("confirmed", "BOOLEAN", "True only after the user said yes to exporting private memories"))),
        tool("open_memory_dashboard", "Opens the Memory Dashboard: personality profile, likes/dislikes, last 15 days of conversation, permanent memories, events, relationships, projects, daily activity, storage use. The user can edit, export or delete anything there.")
    )
}
