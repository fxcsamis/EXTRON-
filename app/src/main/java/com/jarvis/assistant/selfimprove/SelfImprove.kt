package com.jarvis.assistant.selfimprove

import android.content.Context
import android.util.Log
import com.jarvis.assistant.data.model.ChatTurn
import com.jarvis.assistant.data.preferences.AppPreferences
import com.jarvis.assistant.longmem.LongMemory
import com.jarvis.assistant.terminal.GeminiText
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

/**
 * Self-improvement (spec section 13): ARKITAK measures which of its answers helped, and changes HOW it answers because of it.
 *
 * What is measured (all from real events, nothing invented):
 *  - explicit feedback: the 👍/👎 on a reply, and the user's own words ("darun", "vul", "abar bolo", "choto kore bolo"...);
 *  - implicit signals: the same question asked again within 3 minutes, the user talking over ARKITAK, corrections;
 *  - tool reliability: how often each tool succeeded or failed.
 * What it does with it: turns repeated evidence into short "lessons" about how to answer (shorter, Bengali, simpler, be careful with tool X)
 * that are shown to the model at the start of every conversation. All lessons are visible and can be switched off or deleted.
 *
 * What it can never do by itself: change permissions, security settings or how long data is kept. A suggestion that touches those
 * is dropped, never applied.
 */
object SelfImprove {
    private const val TAG = "SelfImprove"
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private var saveJob: Job? = null

    private class CatStat(var total: Int = 0, var good: Int = 0, var bad: Int = 0, var repeats: Int = 0, var interrupts: Int = 0,
                          var goodLen: Long = 0, var badLen: Long = 0)
    private class ToolStat(var calls: Int = 0, var fails: Int = 0, var lastError: String = "")
    data class Lesson(val id: String, val key: String, var text: String, val kind: String, var evidence: Int,
                      var status: String, val source: String, val createdAt: Long, var updatedAt: Long)

    private val cats = HashMap<String, CatStat>()
    private val tools = HashMap<String, ToolStat>()
    private val lessons = ArrayList<Lesson>()
    private val ratings = HashMap<String, Int>()
    private val snapshots = ArrayList<JSONObject>()
    private var enabled = true
    private var memCorrections = 0
    private var lastReflect = 0L
    private var signalsSinceReflect = 0
    private var loaded = false

    private class Last(val cat: String, val len: Int, val user: String, val ts: Long)
    @Volatile private var last: Last? = null
    @Volatile private var lastTool: Pair<String, Long>? = null

    // ------------------------------------------------------------------ storage

    private fun file(ctx: Context) = File(File(LongMemory.root(ctx), "self_improvement").also { it.mkdirs() }, "state.json")

    private fun ensure(ctx: Context) {
        synchronized(lock) {
            if (loaded) return
            loaded = true
            try {
                val f = file(ctx)
                if (!f.exists()) return
                val o = JSONObject(f.readText(Charsets.UTF_8))
                enabled = o.optBoolean("enabled", true); memCorrections = o.optInt("memCorrections"); lastReflect = o.optLong("lastReflect")
                signalsSinceReflect = o.optInt("signalsSinceReflect")
                o.optJSONObject("cats")?.let { c -> c.keys().forEach { k -> c.getJSONObject(k).let { j ->
                    cats[k] = CatStat(j.optInt("total"), j.optInt("good"), j.optInt("bad"), j.optInt("repeats"), j.optInt("interrupts"), j.optLong("goodLen"), j.optLong("badLen")) } } }
                o.optJSONObject("tools")?.let { c -> c.keys().forEach { k -> c.getJSONObject(k).let { j -> tools[k] = ToolStat(j.optInt("calls"), j.optInt("fails"), j.optString("lastError")) } } }
                o.optJSONObject("ratings")?.let { r -> r.keys().forEach { k -> ratings[k] = r.optInt(k) } }
                o.optJSONArray("lessons")?.let { a -> for (i in 0 until a.length()) a.getJSONObject(i).let { j ->
                    lessons.add(Lesson(j.optString("id"), j.optString("key"), j.optString("text"), j.optString("kind"), j.optInt("evidence"),
                        j.optString("status"), j.optString("source"), j.optLong("createdAt"), j.optLong("updatedAt"))) } }
                o.optJSONArray("snapshots")?.let { a -> for (i in 0 until a.length()) snapshots.add(a.getJSONObject(i)) }
            } catch (e: Exception) { Log.w(TAG, "could not read state: ${e.message}") }
        }
    }

    private fun scheduleSave(ctx: Context) {
        val app = ctx.applicationContext
        saveJob?.cancel()
        saveJob = io.launch {
            delay(3_000L)
            synchronized(lock) {
                try {
                    val c = JSONObject(); cats.forEach { (k, v) -> c.put(k, JSONObject().put("total", v.total).put("good", v.good).put("bad", v.bad).put("repeats", v.repeats).put("interrupts", v.interrupts).put("goodLen", v.goodLen).put("badLen", v.badLen)) }
                    val t = JSONObject(); tools.forEach { (k, v) -> t.put(k, JSONObject().put("calls", v.calls).put("fails", v.fails).put("lastError", v.lastError)) }
                    val r = JSONObject(); ratings.forEach { (k, v) -> r.put(k, v) }
                    val l = JSONArray(); lessons.forEach { l.put(JSONObject().put("id", it.id).put("key", it.key).put("text", it.text).put("kind", it.kind).put("evidence", it.evidence).put("status", it.status).put("source", it.source).put("createdAt", it.createdAt).put("updatedAt", it.updatedAt)) }
                    val s = JSONArray(); snapshots.takeLast(26).forEach { s.put(it) }
                    val o = JSONObject().put("enabled", enabled).put("memCorrections", memCorrections).put("lastReflect", lastReflect).put("signalsSinceReflect", signalsSinceReflect)
                        .put("cats", c).put("tools", t).put("ratings", r).put("lessons", l).put("snapshots", s)
                    val f = file(app); val tmp = File(f.parentFile, "state.json.tmp")
                    tmp.writeText(o.toString(1), Charsets.UTF_8); if (!tmp.renameTo(f)) { f.writeText(tmp.readText(Charsets.UTF_8), Charsets.UTF_8); tmp.delete() }
                } catch (e: Exception) { Log.w(TAG, "save failed: ${e.message}") }
            }
        }
    }

    fun isEnabled(ctx: Context): Boolean { ensure(ctx); return enabled }
    fun setEnabled(ctx: Context, on: Boolean) { ensure(ctx); synchronized(lock) { enabled = on }; scheduleSave(ctx) }

    // ------------------------------------------------------------------ reading what the user says

    private fun norm(s: String) = s.lowercase(Locale.ROOT).replace(Regex("""[^\p{L}\p{M}\p{N}\s]"""), " ").replace(Regex("""\s+"""), " ").trim()
    private fun words(s: String) = norm(s).split(' ').filter { it.length >= 2 }.toSet()
    private fun any(t: String, vararg keys: String) = keys.any { k -> if (k.all { it.code < 128 }) Regex("(^| )" + Regex.escape(k) + "( |$)").containsMatchIn(t) else t.contains(k) }

    private enum class Fb { POS, NEG, NONE }

    private fun feedback(user: String): Fb {
        val t = norm(user)
        if (t.isEmpty() || t.split(' ').size > 12) return Fb.NONE
        val neg = any(t, "hoy ni", "hoyni", "hoy nai", "vul", "bhul", "ভুল", "হয়নি", "হয় নি", "ঠিক হয়নি", "eta noy", "এটা না", "এটা নয়", "wrong", "incorrect", "not what i",
            "bujhini", "bujhlam na", "বুঝিনি", "বুঝলাম না", "abar bolo", "আবার বলো", "try again", "useless", "kaj korche na", "kaj kore ni", "কাজ করেনি", "কাজ করছে না", "ami bolechi", "ami bolsi", "আমি বলেছি", "na ami", "না আমি")
        if (neg) return Fb.NEG
        val pos = any(t, "darun", "dhonnobad", "thanks", "thank you", "khub bhalo", "perfect", "great", "nice", "good job", "excellent", "awesome", "bah", "দারুণ", "ধন্যবাদ", "খুব ভালো", "চমৎকার", "বাহ", "দুর্দান্ত", "thik ache", "ঠিক আছে", "valo hoyeche", "ভালো হয়েছে")
        return if (pos) Fb.POS else Fb.NONE
    }

    private fun similar(a: String, b: String): Boolean {
        val x = words(a); val y = words(b)
        if (x.size < 2 || y.size < 2) return false
        val i = x.intersect(y).size.toDouble()
        return i / (x.size + y.size - i) >= 0.6
    }

    /** Things the user explicitly asks for about HOW to answer. Strong evidence, applied after the first clear request. */
    private fun styleRequest(user: String): Pair<String, String>? {
        val t = norm(user)
        return when {
            any(t, "choto kore", "short e", "short answer", "songkhep", "সংক্ষেপে", "ছোট করে", "brief", "ektu choto", "কম কথায়") ->
                "short" to "Keep answers short: one to three sentences, unless the user asks for details."
            any(t, "details e", "bistarito", "বিস্তারিত", "puro bujhiye", "explain fully", "in detail", "ভালো করে বুঝিয়ে") ->
                "detail" to "When the user wants to understand something, explain step by step and give a short example."
            any(t, "banglay bolo", "banglay", "বাংলায় বলো", "বাংলায়") ->
                "bangla" to "Answer in Bengali unless the user writes in another language."
            any(t, "english e bolo", "in english", "english e") ->
                "english" to "Answer in English when the user asks for English."
            any(t, "sohoj kore", "সহজ করে", "simple kore", "easy language") ->
                "simple" to "Use simple everyday words and a short example."
            any(t, "dhire", "ধীরে", "slowly", "ekta ekta kore") ->
                "slow" to "Go slowly: one idea at a time."
            else -> null
        }
    }

    private fun group(tool: String) = when {
        tool in setOf("send_sms", "read_sms", "call_contact", "whatsapp_call", "send_whatsapp_message", "read_unread_messages", "check_messenger_unread", "contact_lookup", "add_contact", "read_call_log", "call_control", "chat_proxy", "open_telegram_chat") -> "messaging_calls"
        tool.startsWith("memory_") || tool in setOf("project_update", "person_note", "profile_get", "remember_fact", "forget_fact") -> "memory"
        tool.startsWith("terminal_") || tool in setOf("ask_claude_code", "file_manager", "download_file") -> "terminal_files"
        tool in setOf("camera_look", "camera_window", "look_at_screen", "screen_monitor", "inspect_screen") -> "vision"
        tool in setOf("click_ui_element", "type_text", "scroll_screen", "press_key", "unlock_phone", "unlock_app", "open_app", "open_website", "search_in_chrome", "search_and_play_youtube", "media_playback_control", "play_music") -> "phone_control"
        else -> "settings_info"
    }

    private fun categoryFor(user: String, assistant: String): String {
        lastTool?.let { (n, at) -> if (System.currentTimeMillis() - at < 60_000L) return group(n) }
        val t = norm(user)
        return when {
            assistant.contains("```") || any(t, "code", "script", "function") -> "code"
            any(t, "kivabe", "keno", "why", "how", "explain", "কেন", "কীভাবে", "কিভাবে", "বুঝিয়ে") && assistant.length > 150 -> "explanation"
            assistant.length < 140 -> "chat_short"
            else -> "chat_long"
        }
    }

    // ------------------------------------------------------------------ events

    /** Called for every finished exchange (user said / ARKITAK answered). */
    fun onTurn(ctx: Context, user: String, assistant: String, ts: Long = System.currentTimeMillis()) {
        ensure(ctx)
        if (!enabled) return
        val prev = last
        synchronized(lock) {
            if (prev != null && user.isNotBlank() && ts - prev.ts < 10 * 60_000L) {
                val c = cats.getOrPut(prev.cat) { CatStat() }
                when (feedback(user)) {
                    Fb.POS -> { c.good++; c.goodLen += prev.len; signalsSinceReflect++ }
                    Fb.NEG -> { c.bad++; c.badLen += prev.len; memCorrections += if (any(norm(user), "ami bolechi", "ami bolsi", "আমি বলেছি", "na ami", "না আমি", "wrong", "ভুল", "vul", "bhul")) 1 else 0; signalsSinceReflect++ }
                    Fb.NONE -> if (ts - prev.ts < 3 * 60_000L && similar(user, prev.user)) { c.repeats++; c.bad++; c.badLen += prev.len; signalsSinceReflect++ }
                }
            }
            styleRequest(user)?.let { (key, text) -> bump(key, text, "style", 3, "local") }
            if (assistant.isNotBlank()) {
                val cat = categoryFor(user, assistant)
                cats.getOrPut(cat) { CatStat() }.total++
                last = Last(cat, assistant.length, user, ts)
            }
        }
        scheduleSave(ctx)
    }

    fun onTool(ctx: Context, name: String, success: Boolean, message: String) {
        ensure(ctx)
        if (!enabled || name.startsWith("self_") || name == "feedback_note" || name == "improvement_lessons") return
        synchronized(lock) {
            val t = tools.getOrPut(name) { ToolStat() }
            t.calls++
            if (!success) { t.fails++; t.lastError = message.take(100) }
        }
        lastTool = name to System.currentTimeMillis()
        scheduleSave(ctx)
    }

    /** The user talked over ARKITAK. */
    fun onInterrupted(ctx: Context) {
        ensure(ctx)
        val l = last ?: return
        if (!enabled || System.currentTimeMillis() - l.ts > 40_000L) return
        synchronized(lock) { cats.getOrPut(l.cat) { CatStat() }.let { it.interrupts++; if (l.len > 300) { it.bad++; it.badLen += l.len } } }
        scheduleSave(ctx)
    }

    /** 👍 (+1) or 👎 (-1) on one reply. The strongest signal: counts double. */
    fun rate(ctx: Context, turn: ChatTurn, value: Int) {
        ensure(ctx)
        if (!enabled) return
        synchronized(lock) {
            val before = ratings[turn.id]
            if (before == value) return
            ratings[turn.id] = value
            val c = cats.getOrPut(categoryFor(turn.userTranscript, turn.jarvisResponse)) { CatStat() }
            // undo the old rating of the same reply, then count the new one twice
            if (before == 1) { c.good -= 2; c.goodLen -= 2L * turn.jarvisResponse.length } else if (before == -1) { c.bad -= 2; c.badLen -= 2L * turn.jarvisResponse.length }
            if (value > 0) { c.good += 2; c.goodLen += 2L * turn.jarvisResponse.length } else { c.bad += 2; c.badLen += 2L * turn.jarvisResponse.length }
            c.good = maxOf(c.good, 0); c.bad = maxOf(c.bad, 0)
            signalsSinceReflect += 2
        }
        scheduleSave(ctx)
    }

    fun ratingFor(ctx: Context, turnId: String): Int { ensure(ctx); return synchronized(lock) { ratings[turnId] ?: 0 } }

    /** The model reports feedback it heard ("that was wrong", "perfect"). */
    fun feedbackNote(ctx: Context, rating: String, topic: String, reason: String): JSONObject {
        ensure(ctx)
        if (!enabled) return JSONObject().put("success", false).put("message", "Self-improvement is switched off.")
        val l = last
        val cat = l?.cat ?: "chat_short"
        synchronized(lock) {
            val c = cats.getOrPut(cat) { CatStat() }
            when (rating.lowercase()) {
                "positive", "good", "up" -> { c.good++; c.goodLen += l?.len ?: 0 }
                else -> { c.bad++; c.badLen += l?.len ?: 0; if (reason.isNotBlank()) bump("reason:" + words(reason).take(4).joinToString("_"), "The user was unhappy because: ${reason.take(120)}. Avoid that.", "style", 1, "local") }
            }
            signalsSinceReflect++
        }
        scheduleSave(ctx)
        return JSONObject().put("success", true).put("message", "Noted. ARKITAK will learn from this.")
    }

    // ------------------------------------------------------------------ lessons

    private val FORBIDDEN = Regex("""(?i)(permission|security|retention|delete|erase|privacy setting|admin|password|pin\b|disable .*protect|অনুমতি|নিরাপত্তা|মুছে|পাসওয়ার্ড)""")

    private fun bump(key: String, text: String, kind: String, add: Int, source: String) {
        if (FORBIDDEN.containsMatchIn(text)) return
        val now = System.currentTimeMillis()
        val ex = lessons.firstOrNull { it.key == key }
        if (ex != null) {
            ex.evidence += add; ex.updatedAt = now
            if (ex.status == "watching" && ex.evidence >= 3) ex.status = "active"
            return
        }
        lessons.add(Lesson(UUID.randomUUID().toString().take(6), key, text, kind, add, if (add >= 3) "active" else "watching", source, now, now))
        // never more than 8 active lessons: the weakest are put back to "watching"
        val act = lessons.filter { it.status == "active" }.sortedByDescending { it.evidence }
        act.drop(8).forEach { it.status = "watching" }
    }

    /** Turns the numbers into lessons. Cheap and local; runs every upkeep cycle. */
    fun analyze(ctx: Context) {
        ensure(ctx)
        if (!enabled) return
        synchronized(lock) {
            val goodN = cats.values.sumOf { it.good }; val badN = cats.values.sumOf { it.bad }
            val gl = if (goodN > 0) cats.values.sumOf { it.goodLen } / goodN else 0L
            val bl = if (badN > 0) cats.values.sumOf { it.badLen } / badN else 0L
            if (badN >= 4 && goodN >= 2 && bl > gl * 13 / 10 && bl > 220) bump("shorter", "Prefer shorter answers (the replies the user disliked were longer: about $bl characters, the liked ones about $gl).", "style", badN, "local")
            val inter = cats.values.sumOf { it.interrupts }
            if (inter >= 5) bump("interrupt", "The user often talks over long answers. Say the important part first, in a few words.", "style", inter, "local")
            for ((name, c) in cats) {
                val rated = c.good + c.bad
                if (rated >= 6 && c.bad * 100 / rated >= 40) bump("cat:$name", "In '${name.replace('_', ' ')}' answers the user was often unhappy (${c.bad} of $rated). Answer directly, check you understood, and say plainly when you are unsure.", "skill", c.bad, "local")
            }
            for ((name, t) in tools) {
                if (t.calls >= 5 && t.fails * 100 / t.calls >= 40) bump("tool:$name", "The tool '$name' failed ${t.fails} of ${t.calls} times (last problem: ${t.lastError}). Check what it needs first; if it fails, say so honestly and offer another way.", "skill", t.fails, "local")
            }
            if (memCorrections >= 3) bump("memfix", "The user corrected things ARKITAK believed $memCorrections times. Before relying on a remembered fact, check it; if the user corrects it, update the memory.", "memory", memCorrections, "local")
            val now = System.currentTimeMillis()
            if (snapshots.isEmpty() || now - snapshots.last().optLong("t") > 7 * 86_400_000L) {
                val rated = goodN + badN
                if (rated >= 3) snapshots.add(JSONObject().put("t", now).put("sat", goodN * 100 / rated).put("n", rated))
            }
        }
        scheduleSave(ctx)
    }

    /** Once a day, with enough new feedback: ask the model for a few more "how to answer" lessons. Never about permissions/security/retention. */
    suspend fun reflect(ctx: Context) {
        ensure(ctx)
        if (!enabled) return
        val now = System.currentTimeMillis()
        val snap: String = synchronized(lock) {
            if (now - lastReflect < 20 * 3_600_000L || signalsSinceReflect < 15) return
            cats.entries.joinToString("\n") { (k, c) -> "$k: total ${c.total}, liked ${c.good}, disliked ${c.bad}, repeated ${c.repeats}, talked-over ${c.interrupts}" } + "\n" +
                tools.entries.filter { it.value.calls >= 3 }.joinToString("\n") { (k, t) -> "tool $k: ${t.fails}/${t.calls} failed" }
        }
        val key = AppPreferences(ctx).apiKey.trim()
        if (key.isEmpty()) return
        val system = "You help a voice assistant answer better. You get statistics about which of its answer types the user liked or disliked and which tools failed. " +
            "Return ONLY JSON: {\"lessons\":[{\"kind\":\"style|skill\",\"key\":\"short_snake_case\",\"text\":\"one clear instruction on HOW to answer\"}]}. At most 4 lessons, only when the numbers support them. " +
            "Lessons are about tone, length, language, clarity, checking understanding, or care with a failing tool. Never about permissions, security, privacy settings, deleting or storage rules. Return {\"lessons\":[]} if nothing is clear."
        val r = GeminiText.chat(ctx, key, system, listOf("user" to snap))
        val body = r.text ?: return
        try {
            val arr = JSONObject(body.trim().removePrefix("```json").removePrefix("```").removeSuffix("```")).optJSONArray("lessons") ?: JSONArray()
            synchronized(lock) {
                for (i in 0 until minOf(arr.length(), 4)) {
                    val o = arr.optJSONObject(i) ?: continue
                    val text = o.optString("text").trim(); val k = o.optString("key").trim().ifEmpty { "r$i" }
                    if (text.length in 10..220) bump("refl:$k", text, if (o.optString("kind") == "skill") "skill" else "style", 3, "reflection")
                }
                lastReflect = now; signalsSinceReflect = 0
            }
            scheduleSave(ctx)
        } catch (e: Exception) { Log.w(TAG, "reflection answer unreadable: ${e.message}") }
    }

    fun lessonsList(ctx: Context): List<Lesson> { ensure(ctx); return synchronized(lock) { lessons.sortedByDescending { it.evidence } } }

    fun setLesson(ctx: Context, id: String, action: String): Boolean {
        ensure(ctx)
        val ok = synchronized(lock) {
            val l = lessons.firstOrNull { it.id == id } ?: return false
            when (action) {
                "disable" -> l.status = "disabled"
                "enable" -> l.status = "active"
                "delete" -> lessons.remove(l)
                else -> return false
            }
            true
        }
        scheduleSave(ctx)
        return ok
    }

    // ------------------------------------------------------------------ what the model is shown, and the report

    fun promptBlock(ctx: Context): String {
        ensure(ctx)
        if (!enabled) return ""
        val act = lessonsList(ctx).filter { it.status == "active" }.take(8)
        if (act.isEmpty()) return ""
        val sb = StringBuilder("\n[HOW TO ANSWER BETTER — learned from this user's real feedback; follow these]\n")
        act.forEach { sb.append("- ").append(it.text).append('\n') }
        return sb.toString()
    }

    private fun pct(a: Int, b: Int) = if (b <= 0) JSONObject.NULL else (a * 100 / b)

    fun report(ctx: Context): JSONObject {
        ensure(ctx)
        return synchronized(lock) {
            val goodN = cats.values.sumOf { it.good }; val badN = cats.values.sumOf { it.bad }; val rated = goodN + badN
            val per = JSONObject()
            cats.forEach { (k, c) -> per.put(k, JSONObject().put("answers", c.total).put("liked", c.good).put("disliked", c.bad).put("repeated", c.repeats).put("talked_over", c.interrupts).put("satisfaction_percent", pct(c.good, c.good + c.bad))) }
            val ranked = cats.filter { it.value.good + it.value.bad >= 4 }.entries.sortedByDescending { it.value.good * 100 / (it.value.good + it.value.bad) }
            val tl = JSONArray()
            tools.entries.filter { it.value.calls >= 2 }.sortedByDescending { it.value.fails * 100 / it.value.calls }.take(10).forEach { (k, t) ->
                tl.put(JSONObject().put("tool", k).put("calls", t.calls).put("failed", t.fails).put("failure_percent", t.fails * 100 / t.calls).put("last_problem", t.lastError)) }
            val ls = JSONArray()
            lessons.sortedByDescending { it.evidence }.forEach { ls.put(JSONObject().put("id", it.id).put("lesson", it.text).put("status", it.status).put("evidence", it.evidence).put("kind", it.kind)) }
            val sn = JSONArray(); snapshots.takeLast(6).forEach { s -> sn.put(JSONObject().put("week_of", SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(s.optLong("t")))).put("satisfaction_percent", s.optInt("sat")).put("rated", s.optInt("n"))) }
            JSONObject().put("success", true)
                .put("message", if (!enabled) "Self-improvement is switched off." else if (rated < 10) "Not enough feedback yet ($rated rated answers); the numbers below are early." else "Overall the user liked ${goodN * 100 / rated}% of the rated answers.")
                .put("enabled", enabled).put("rated_answers", rated).put("overall_satisfaction_percent", pct(goodN, rated))
                .put("best_answer_types", JSONArray(ranked.take(2).map { it.key })).put("weakest_answer_types", JSONArray(ranked.reversed().take(2).map { it.key }))
                .put("by_answer_type", per).put("tools", tl).put("lessons", ls).put("weekly_trend", sn).put("times_user_corrected_ARKITAK", memCorrections)
        }
    }

    fun summaryText(ctx: Context): String {
        val r = report(ctx)
        val sb = StringBuilder(r.optString("message"))
        val weak = r.optJSONArray("weakest_answer_types"); val best = r.optJSONArray("best_answer_types")
        if (best != null && best.length() > 0) sb.append("\nসবচেয়ে কাজের: ").append((0 until best.length()).joinToString { best.getString(it) })
        if (weak != null && weak.length() > 0) sb.append("\nদুর্বল জায়গা: ").append((0 until weak.length()).joinToString { weak.getString(it) })
        val act = lessonsList(ctx).filter { it.status == "active" }
        if (act.isNotEmpty()) { sb.append("\nশেখা নিয়ম:"); act.take(5).forEach { sb.append("\n• ").append(it.text) } }
        return sb.toString()
    }

    // ------------------------------------------------------------------ tools

    val TOOL_NAMES = setOf("self_review", "feedback_note", "improvement_lessons", "self_improve_settings")

    fun handle(name: String, ctx: Context, args: JSONObject): JSONObject = when (name) {
        "self_review" -> report(ctx)
        "feedback_note" -> feedbackNote(ctx, args.optString("rating"), args.optString("topic"), args.optString("reason"))
        "improvement_lessons" -> {
            val a = args.optString("action", "list").lowercase()
            if (a == "list") report(ctx).let { JSONObject().put("success", true).put("message", "${it.optJSONArray("lessons")?.length() ?: 0} lesson(s).").put("lessons", it.optJSONArray("lessons")) }
            else if (setLesson(ctx, args.optString("id"), a)) JSONObject().put("success", true).put("message", "Done: $a.") else JSONObject().put("success", false).put("message", "Unknown lesson id or action (use list, disable, enable, delete).")
        }
        "self_improve_settings" -> {
            if (args.has("enabled")) setEnabled(ctx, args.optBoolean("enabled", true))
            JSONObject().put("success", true).put("message", "Self-improvement is ${if (isEnabled(ctx)) "ON" else "OFF"}. It only changes how ARKITAK answers; it never changes permissions, security or what is kept.")
        }
        else -> JSONObject().put("success", false).put("message", "Unknown tool $name")
    }

    private fun tool(name: String, desc: String, props: List<Triple<String, String, String>> = emptyList()): JSONObject {
        val p = JSONObject(); props.forEach { (k, ty, d) -> p.put(k, JSONObject().put("type", ty).put("description", d)) }
        return JSONObject().put("name", name).put("description", desc).put("parameters", JSONObject().put("type", "OBJECT").put("properties", p))
    }

    fun declarations(): List<JSONObject> = listOf(
        tool("self_review", "Shows how ARKITAK is doing, from real feedback: overall satisfaction, which answer types the user likes most and least, how reliable each tool has been, what ARKITAK has learned (lessons), the weekly trend. If there is little data it says so. Use for 'tumi kemon korcho', 'how are you improving', 'kon jayga e valo noy'."),
        tool("feedback_note", "Call this when the user clearly says your last answer was good or bad ('darun', 'perfect', 'vul', 'eta noy', 'bujhini'), so ARKITAK can learn from it.", listOf(
            Triple("rating", "STRING", "positive or negative"), Triple("topic", "STRING", "What the answer was about"), Triple("reason", "STRING", "Why, in the user's words, if said"))),
        tool("improvement_lessons", "Lists, switches on/off, or deletes the things ARKITAK learned about how to answer. action=list, disable, enable or delete (with id).", listOf(
            Triple("action", "STRING", "list, disable, enable or delete"), Triple("id", "STRING", "Lesson id from the list"))),
        tool("self_improve_settings", "Turns ARKITAK's learning from feedback on or off, or tells whether it is on.", listOf(Triple("enabled", "BOOLEAN", "true to learn from feedback, false to stop")))
    )
}
