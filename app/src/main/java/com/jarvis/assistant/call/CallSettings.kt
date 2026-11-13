package com.jarvis.assistant.call

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** Settings and the short call history of the call assistant. Plain private preferences (no secrets are stored here). */
object CallSettings {
    private const val FILE = "arkitak_call_assistant"
    private const val K_ENABLED = "enabled"
    private const val K_DELAY = "delay_sec"
    private const val K_BRIEF = "briefing"
    private const val K_OWNER_NUMBERS = "owner_numbers"
    private const val K_CALLBACK = "callback_number"
    private const val K_RECORDS = "records"
    private const val K_MEETING_UNTIL = "meeting_until"

    const val DEFAULT_BRIEFING =
        "The owner cannot take the call right now. Politely ask who is calling and why, and say you will pass the message on."

    private fun p(c: Context) = c.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** ON by default: the owner does not have to switch it on; he can say "call assistant off". */
    fun enabled(c: Context) = p(c).getBoolean(K_ENABLED, true)
    fun setEnabled(c: Context, on: Boolean) = p(c).edit().putBoolean(K_ENABLED, on).apply()

    /** Seconds of ringing before ARKITAK answers: default 20 (about 5 rings); 0 while meeting mode is on (answers at once). */
    fun delaySec(c: Context): Int = if (meetingActive(c)) 0 else p(c).getInt(K_DELAY, 20).coerceIn(0, 60)
    fun setDelaySec(c: Context, s: Int) = p(c).edit().putInt(K_DELAY, s.coerceIn(0, 60)).apply()

    /** Meeting mode: ARKITAK answers the moment a call rings, with a meeting briefing, until the time is over. */
    fun meetingActive(c: Context): Boolean = System.currentTimeMillis() < p(c).getLong(K_MEETING_UNTIL, 0L)
    fun meetingMinutesLeft(c: Context): Int = ((p(c).getLong(K_MEETING_UNTIL, 0L) - System.currentTimeMillis()) / 60_000L).toInt().coerceAtLeast(0)
    fun startMeeting(c: Context, minutes: Int, briefing: String) {
        val e = p(c).edit().putBoolean(K_ENABLED, true).putLong(K_MEETING_UNTIL, System.currentTimeMillis() + minutes.coerceIn(5, 720) * 60_000L)
        if (briefing.isNotBlank()) e.putString(K_BRIEF, briefing.trim().take(800))
        e.apply()
    }
    fun endMeeting(c: Context) = p(c).edit().putLong(K_MEETING_UNTIL, 0L).apply()

    fun briefing(c: Context): String = p(c).getString(K_BRIEF, null)?.takeIf { it.isNotBlank() } ?: DEFAULT_BRIEFING
    fun setBriefing(c: Context, t: String) = p(c).edit().putString(K_BRIEF, t.trim().take(800)).apply()

    /** The owner's OTHER phone numbers. A call from one of them needs one matching voice check instead of two. */
    fun ownerNumbers(c: Context): List<String> = splitNumbers(p(c).getString(K_OWNER_NUMBERS, "").orEmpty())
    fun setOwnerNumbers(c: Context, raw: String) = p(c).edit().putString(K_OWNER_NUMBERS, raw.trim()).apply()

    /** Where ARKITAK calls the owner when a caller wants him. Empty = only a Telegram / phone notification. */
    fun callbackNumber(c: Context): String = p(c).getString(K_CALLBACK, "").orEmpty()
    fun setCallbackNumber(c: Context, n: String) = p(c).edit().putString(K_CALLBACK, n.trim()).apply()

    // ---- pure helpers (unit tested)

    internal fun splitNumbers(raw: String): List<String> =
        raw.split(',', ';', '\n').map { it.trim() }.filter { digits(it).length >= 6 }.distinct()

    internal fun digits(n: String): String = n.filter { it.isDigit() }

    /** Same phone number written differently (+8801712..., 01712...) ? Compares the last 10 digits. */
    internal fun sameNumber(a: String, b: String): Boolean {
        val x = digits(a).takeLast(10)
        val y = digits(b).takeLast(10)
        return x.length >= 6 && x == y
    }

    fun isOwnerNumber(c: Context, number: String): Boolean = ownerNumbers(c).any { sameNumber(it, number) }

    // ---- call history

    data class Record(
        val time: Long, val number: String, val name: String, val source: String, val seconds: Int,
        val mode: String, val summary: String, val wantOwner: Boolean, val micPeak: Int
    )

    fun addRecord(c: Context, r: Record) {
        val arr = try { JSONArray(p(c).getString(K_RECORDS, "[]")) } catch (_: Exception) { JSONArray() }
        val list = ArrayList<JSONObject>()
        for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { list.add(it) }
        list.add(JSONObject().put("t", r.time).put("n", r.number).put("name", r.name).put("src", r.source).put("sec", r.seconds)
            .put("mode", r.mode).put("sum", r.summary).put("want", r.wantOwner).put("mic", r.micPeak))
        val out = JSONArray()
        list.takeLast(30).forEach { out.put(it) }
        p(c).edit().putString(K_RECORDS, out.toString()).apply()
    }

    fun records(c: Context): List<Record> {
        val arr = try { JSONArray(p(c).getString(K_RECORDS, "[]")) } catch (_: Exception) { return emptyList() }
        val out = ArrayList<Record>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(Record(o.optLong("t"), o.optString("n"), o.optString("name"), o.optString("src"), o.optInt("sec"),
                o.optString("mode"), o.optString("sum"), o.optBoolean("want"), o.optInt("mic")))
        }
        return out
    }

    fun describeRecords(c: Context, max: Int = 8): String {
        val list = records(c).takeLast(max).reversed()
        if (list.isEmpty()) return "No calls handled by ARKITAK yet."
        val fmt = java.text.SimpleDateFormat("dd MMM HH:mm", Locale.ROOT)
        return list.joinToString("\n\n") {
            val who = if (it.name.isNotBlank()) "${it.name} (${it.number})" else it.number.ifBlank { "unknown number" }
            "${fmt.format(java.util.Date(it.time))} - $who - ${it.seconds}s - ${it.mode}${if (it.wantOwner) " - WANTS YOU" else ""}\n${it.summary}"
        }
    }
}
