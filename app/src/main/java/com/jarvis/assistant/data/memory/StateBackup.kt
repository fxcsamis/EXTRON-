package com.jarvis.assistant.data.memory

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Everything ARKITAK learned besides the memory list, saved next to it (state.json) so a reinstall does not start from zero:
 * settings and preferences, voice-taught tasks, song nicknames, call-assistant setup, chat-proxy rules ...
 *
 * Never saved: API keys, tokens, passwords, the Vault, the owner's voice profile (they live in encrypted files that are
 * not on the list below, and risky key names are filtered out as well).
 * Restoring only fills in what is MISSING in the new install; it never overwrites something the user already set again.
 */
object StateBackup {
    private const val TAG = "StateBackup"
    private const val FILE = "state.json"
    private const val PREV = "state.prev.json"
    private const val MAX_VALUE = 800_000

    /** Plain (unencrypted) preference files that hold learned or chosen settings. */
    private val PREF_FILES = listOf(
        "jarvis_prefs", "arkitak_commander_profile", "arkitak_call_assistant", "arkitak_chat_proxy", "arkitak_app_profiles", "music_prefs",
        "arkitak_power", "arkitak_offline", "arkitak_longmem_state", "arkitak_nickname_prefs", "terminal", "thermal_guard"
    )
    /** Files in the app's private folder that are worth keeping (name -> restore rule). */
    private val DATA_FILES = listOf("learned_tasks.json", "arkitak_nicknames.json", "automation_skills.json")

    private val RISKY = listOf("api", "token", "secret", "password", "passcode", "owner_voice", "voice_profile", "vault", "pin_", "_pin", "credential")

    private fun risky(key: String): Boolean = key.lowercase().let { k -> RISKY.any { k.contains(it) } }

    private fun prefsToJson(sp: SharedPreferences): JSONObject {
        val o = JSONObject()
        for ((k, v) in sp.all) {
            if (risky(k) || v == null) continue
            try {
                when (v) {
                    is String -> if (v.length <= MAX_VALUE) o.put(k, JSONArray().put("s").put(v))
                    is Boolean -> o.put(k, JSONArray().put("b").put(v))
                    is Int -> o.put(k, JSONArray().put("i").put(v))
                    is Long -> o.put(k, JSONArray().put("l").put(v))
                    is Float -> o.put(k, JSONArray().put("f").put(v.toDouble()))
                    is Set<*> -> o.put(k, JSONArray().put("set").put(JSONArray(v.filterIsInstance<String>())))
                }
            } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("StateBackup", e) }
        }
        return o
    }

    private fun build(ctx: Context): JSONObject {
        val app = ctx.applicationContext
        val prefs = JSONObject()
        for (name in PREF_FILES) {
            try {
                val sp = app.getSharedPreferences(name, Context.MODE_PRIVATE)
                if (sp.all.isNotEmpty()) prefs.put(name, prefsToJson(sp))
            } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("StateBackup", e) }
        }
        val files = JSONObject()
        for (name in DATA_FILES) {
            try {
                val f = File(app.filesDir, name)
                if (f.exists() && f.length() in 1..2_000_000) files.put(name, f.readText(Charsets.UTF_8))
            } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("StateBackup", e) }
        }
        return JSONObject().put("app", "ARKITAK").put("version", 2).put("savedAt", System.currentTimeMillis())
            .put("prefs", prefs).put("files", files)
    }

    /** Changes when something worth saving changed (so unchanged state is not rewritten every minute). */
    fun fingerprint(ctx: Context): Int = try {
        val j = build(ctx); j.remove("savedAt"); j.toString().hashCode()
    } catch (_: Exception) { 0 }

    fun write(ctx: Context): String? {
        val app = ctx.applicationContext
        val all = SdCardMemory.allTargets(app)
        val ts = all.filter { SdCardMemory.restoreDone(app) || !it.survivesUninstall }
        if (ts.isEmpty()) return null
        val text = try { build(app).toString(1) } catch (e: Exception) { return "state build failed: ${e.message}" }
        var ok = 0
        for (t in ts) {
            try {
                val file = File(t.dir, FILE)
                SdCardMemory.rotate(t.dir, file)
                if (file.exists()) file.copyTo(File(t.dir, PREV), overwrite = true)
                SdCardMemory.writeAtomic(t.dir, FILE, text)
                ok++
            } catch (e: Exception) { Log.w(TAG, "write to ${t.dir} failed: ${e.message}") }
        }
        return if (ok > 0) null else "could not write state"
    }

    private fun newest(ctx: Context): File? =
        SdCardMemory.readableDirs(ctx).flatMap { listOf(File(it, FILE), File(it, PREV)) }
            .filter { it.exists() && it.length() > 2 }.maxByOrNull { it.lastModified() }

    /** Merges the saved state into this install. Returns the number of items restored, or -1 if no saved copy was readable. */
    fun restore(ctx: Context): Int {
        val app = ctx.applicationContext
        val f = newest(app) ?: return -1
        val root = try { JSONObject(f.readText(Charsets.UTF_8)) } catch (_: Exception) { return -1 }
        var n = 0
        val prefs = root.optJSONObject("prefs")
        if (prefs != null) {
            for (name in prefs.keys()) {
                if (name !in PREF_FILES) continue
                val src = prefs.optJSONObject(name) ?: continue
                val sp = app.getSharedPreferences(name, Context.MODE_PRIVATE)
                val ed = sp.edit()
                for (k in src.keys()) {
                    if (risky(k) || sp.contains(k)) continue
                    val a = src.optJSONArray(k) ?: continue
                    try {
                        when (a.optString(0)) {
                            "s" -> { val v = a.optString(1); if (k.contains("favorite_song") && v.equals("Tadipaar", true)) continue; ed.putString(k, v) }
                            "b" -> ed.putBoolean(k, a.optBoolean(1))
                            "i" -> ed.putInt(k, a.optInt(1))
                            "l" -> ed.putLong(k, a.optLong(1))
                            "f" -> ed.putFloat(k, a.optDouble(1).toFloat())
                            "set" -> { val arr = a.optJSONArray(1) ?: continue; ed.putStringSet(k, (0 until arr.length()).map { arr.optString(it) }.toSet()) }
                            else -> continue
                        }
                        n++
                    } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("StateBackup", e) }
                }
                ed.apply()
            }
        }
        val files = root.optJSONObject("files")
        if (files != null) {
            for (name in files.keys()) {
                if (name !in DATA_FILES) continue
                val text = files.optString(name)
                if (text.isBlank()) continue
                try {
                    if (name == "arkitak_nicknames.json") {
                        n += com.jarvis.assistant.automation.nickname.NicknameFinder.importMerge(app, text)
                    } else {
                        val local = File(app.filesDir, name)
                        if (!local.exists() || local.length() < 3) { local.writeText(text, Charsets.UTF_8); n++ }
                    }
                } catch (e: Exception) { Log.w(TAG, "file $name not restored: ${e.message}") }
            }
        }
        Log.i(TAG, "state restored: $n items from ${f.path}")
        return n
    }
}
