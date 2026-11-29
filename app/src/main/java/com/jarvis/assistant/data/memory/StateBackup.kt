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

    private fun allBackupFiles(ctx: Context): List<File> {
        val seen = HashSet<String>()
        val files = ArrayList<File>()
        fun add(f: File) {
            if (f.isFile && f.length() > 2 && seen.add(f.absolutePath)) files.add(f)
        }
        for (dir in SdCardMemory.readableDirs(ctx)) {
            add(File(dir, FILE))
            add(File(dir, PREV))
            val hist = File(dir, "history")
            if (hist.isDirectory) {
                hist.listFiles { f -> f.isFile && f.name.startsWith("state") && f.name.endsWith(".json") }
                    ?.sortedByDescending { it.lastModified() }
                    ?.forEach { add(it) }
            }
        }
        return files.sortedByDescending { it.lastModified() }
    }

    private fun isLocalValueMissingOrBlank(sp: SharedPreferences, key: String): Boolean {
        if (!sp.contains(key)) return true
        val cur = sp.all[key] ?: return true
        return when (cur) {
            is String -> cur.isBlank() || cur.trim() == "{}" || cur.trim() == "[]"
            is Set<*> -> cur.isEmpty()
            else -> false
        }
    }

    private fun mergeSongCounts(sp: SharedPreferences, key: String, backupJson: String): Boolean {
        if (backupJson.isBlank() || backupJson.trim() == "{}") return false
        val backupMap = try { JSONObject(backupJson) } catch (_: Exception) { return false }
        val localRaw = sp.getString(key, null).orEmpty()
        val localMap = try {
            if (localRaw.isBlank()) JSONObject() else JSONObject(localRaw)
        } catch (_: Exception) { JSONObject() }
        var changed = false
        for (songKey in backupMap.keys()) {
            val backupCount = backupMap.optInt(songKey, 0)
            val localCount = localMap.optInt(songKey, 0)
            if (backupCount > localCount) {
                localMap.put(songKey, backupCount)
                changed = true
            }
        }
        if (changed) {
            sp.edit().putString(key, localMap.toString()).commit()
        }
        return changed
    }

    /** Merges all saved state files into this install (newest available first). Returns number of items restored, or -1 if none readable. */
    fun restore(ctx: Context): Int {
        val app = ctx.applicationContext
        val files = allBackupFiles(app)
        if (files.isEmpty()) return -1
        var n = 0
        var parsedAny = false
        for (f in files) {
            val root = try { JSONObject(f.readText(Charsets.UTF_8)) } catch (_: Exception) { continue }
            parsedAny = true
            val prefs = root.optJSONObject("prefs")
            if (prefs != null) {
                for (name in prefs.keys()) {
                    if (name !in PREF_FILES) continue
                    val src = prefs.optJSONObject(name) ?: continue
                    val sp = app.getSharedPreferences(name, Context.MODE_PRIVATE)
                    val ed = sp.edit()
                    var edited = false
                    for (k in src.keys()) {
                        if (risky(k)) continue
                        val a = src.optJSONArray(k) ?: continue
                        val type = a.optString(0)
                        if (type == "s" && (k == "key_song_counts" || k == "song_counts")) {
                            if (mergeSongCounts(sp, k, a.optString(1))) n++
                            continue
                        }
                        if (!isLocalValueMissingOrBlank(sp, k)) continue
                        try {
                            when (type) {
                                "s" -> {
                                    val v = a.optString(1)
                                    if (v.isBlank()) continue
                                    if (k.contains("favorite_song") && v.equals("Tadipaar", true)) continue
                                    ed.putString(k, v)
                                    edited = true
                                }
                                "b" -> { ed.putBoolean(k, a.optBoolean(1)); edited = true }
                                "i" -> { ed.putInt(k, a.optInt(1)); edited = true }
                                "l" -> { ed.putLong(k, a.optLong(1)); edited = true }
                                "f" -> { ed.putFloat(k, a.optDouble(1).toFloat()); edited = true }
                                "set" -> {
                                    val arr = a.optJSONArray(1) ?: continue
                                    if (arr.length() == 0) continue
                                    ed.putStringSet(k, (0 until arr.length()).map { arr.optString(it) }.toSet())
                                    edited = true
                                }
                                else -> continue
                            }
                            n++
                        } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("StateBackup", e) }
                    }
                    if (edited) ed.commit()
                }
            }
            val filesObj = root.optJSONObject("files")
            if (filesObj != null) {
                for (name in filesObj.keys()) {
                    if (name !in DATA_FILES) continue
                    val text = filesObj.optString(name)
                    if (text.isBlank()) continue
                    try {
                        if (name == "arkitak_nicknames.json") {
                            n += com.jarvis.assistant.automation.nickname.NicknameFinder.importMerge(app, text)
                        } else {
                            val local = File(app.filesDir, name)
                            if (!local.exists() || local.length() < 3 || local.readText(Charsets.UTF_8).trim() in setOf("[]", "{}")) {
                                local.writeText(text, Charsets.UTF_8)
                                n++
                            }
                        }
                    } catch (e: Exception) { Log.w(TAG, "file $name not restored: ${e.message}") }
                }
            }
        }
        if (!parsedAny) return -1
        Log.i(TAG, "state restored/merged: $n items from ${files.size} backup file(s)")
        return n
    }
}
