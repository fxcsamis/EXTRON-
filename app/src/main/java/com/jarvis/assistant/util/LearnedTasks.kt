package com.jarvis.assistant.util

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Tasks the user taught by voice ("first open Chrome, then tap search ...").
 * Stored privately on the phone; the saved steps are added to the assistant's instructions so it
 * repeats them exactly when the same task is requested again.
 */
object LearnedTasks {

    private const val FILE = "learned_tasks.json"
    private val lock = Any()

    private fun file(context: Context) = File(context.applicationContext.filesDir, FILE)

    private fun load(context: Context): JSONArray = synchronized(lock) {
        try {
            val f = file(context)
            if (f.exists()) JSONArray(f.readText()) else JSONArray()
        } catch (e: Exception) {
            JSONArray()
        }
    }

    private fun store(context: Context, arr: JSONArray) = synchronized(lock) {
        try {
            file(context).writeText(arr.toString())
        } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("LearnedTasks", e) }
    }

    fun count(context: Context): Int = load(context).length()

    fun save(context: Context, name: String, steps: List<String>): Boolean {
        val clean = name.trim()
        val cleanSteps = steps.map { it.trim() }.filter { it.isNotEmpty() }
        if (clean.isEmpty() || cleanSteps.isEmpty()) return false
        val old = load(context)
        val arr = JSONArray()
        for (i in 0 until old.length()) {
            val o = old.optJSONObject(i) ?: continue
            if (!o.optString("name").equals(clean, ignoreCase = true)) arr.put(o)
        }
        arr.put(JSONObject().apply {
            put("name", clean)
            put("steps", JSONArray(cleanSteps))
            put("savedAt", System.currentTimeMillis())
        })
        store(context, arr)
        return true
    }

    fun delete(context: Context, name: String): Boolean {
        val old = load(context)
        val arr = JSONArray()
        var removed = false
        for (i in 0 until old.length()) {
            val o = old.optJSONObject(i) ?: continue
            if (o.optString("name").equals(name.trim(), ignoreCase = true)) removed = true else arr.put(o)
        }
        if (removed) store(context, arr)
        return removed
    }

    /** Text added to the system prompt. Empty when nothing was taught yet. */
    fun promptSection(context: Context): String {
        val arr = load(context)
        if (arr.length() == 0) return ""
        val sb = StringBuilder("[LEARNED TASKS - taught by the user; when the user asks for one of these, follow its steps EXACTLY in order, no improvising]:\n")
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            sb.append("- \"").append(o.optString("name")).append("\":\n")
            val steps = o.optJSONArray("steps") ?: continue
            for (j in 0 until steps.length()) {
                sb.append("    ").append(j + 1).append(". ").append(steps.optString(j)).append('\n')
            }
        }
        return sb.toString()
    }
}
