package com.jarvis.assistant.data.memory

import android.content.Context
import android.os.Build
import android.os.Environment
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * ARKITAK's memory that survives uninstall / reinstall.
 *
 * Copies are written to every place that outlives the app: the root of the SD card and the root of the phone's shared
 * storage (folder ARKITAK-Memory). That needs "All files access" once; without it only the app's own folder is used,
 * which Android deletes together with the app. What is saved: the memory list (memory.json) and the rest of what ARKITAK
 * learned (state.json: settings, taught tasks, song nicknames, call-assistant setup ...; see [StateBackup]).
 * Passwords, API keys, tokens and the voice-lock profile are never copied.
 *
 * After a reinstall ARKITAK restores by itself as soon as the folder can be read (it keeps checking until you grant
 * "All files access"), MERGES the old memory into the new one and carries on learning from there. A saved copy is never
 * overwritten by an empty list, and never before the restore finished.
 */
object SdCardMemory {
    private const val TAG = "SdCardMemory"
    private const val PREFS = "arkitak_sd_memory"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_RESTORE_DONE = "restore_done"
    internal const val FOLDER = "ARKITAK-Memory"
    private const val FILE = "memory.json"
    private const val PREV = "memory.prev.json"

    data class Target(val dir: File, val survivesUninstall: Boolean, val label: String = "")

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_ENABLED, true)

    fun setEnabled(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_ENABLED, on).apply()
    }

    internal fun restoreDone(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_RESTORE_DONE, false)
    private fun markRestoreDone(ctx: Context) { prefs(ctx).edit().putBoolean(KEY_RESTORE_DONE, true).apply() }

    internal fun allFilesGranted(ctx: Context): Boolean = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Environment.isExternalStorageManager()
        else ctx.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) == android.content.pm.PackageManager.PERMISSION_GRANTED
    } catch (_: Throwable) {
        false
    }

    private fun usable(dir: File): Boolean = try { dir.isDirectory || dir.mkdirs() } catch (_: Exception) { false }

    /** Every place a copy can live, best first: SD card root, phone storage root (both survive uninstall), then app folders. */
    fun allTargets(ctx: Context): List<Target> {
        val app = ctx.applicationContext
        val out = ArrayList<Target>()
        val granted = allFilesGranted(app)
        val dirs = try { app.getExternalFilesDirs(null) } catch (_: Exception) { emptyArray<File?>() }
        val ownFolders = ArrayList<Target>()
        for (d in dirs) {
            if (d == null) continue
            val removable = try { Environment.isExternalStorageRemovable(d) } catch (_: Exception) { false }
            val mounted = try { Environment.getExternalStorageState(d) == Environment.MEDIA_MOUNTED } catch (_: Exception) { false }
            if (!mounted) continue
            if (removable && granted) {
                val dir = File(d.absolutePath.substringBefore("/Android/"), FOLDER)
                if (usable(dir)) out.add(Target(dir, true, "SD card"))
            }
            val own = File(d, FOLDER)
            if (usable(own)) ownFolders.add(Target(own, false, if (removable) "SD card (app folder)" else "phone (app folder)"))
        }
        if (granted) {
            val dir = File(Environment.getExternalStorageDirectory(), FOLDER)
            if (usable(dir)) out.add(Target(dir, true, "Phone storage"))
        }
        if (out.isEmpty()) out.addAll(ownFolders.take(1))
        return out
    }

    /** The best single place (used by the long-term memory too). */
    fun target(ctx: Context): Target? = allTargets(ctx).firstOrNull()

    /** Every folder where an old copy might exist, including app folders; used to find something to restore. */
    internal fun readableDirs(ctx: Context): List<File> {
        val list = ArrayList<File>()
        allTargets(ctx).forEach { list.add(it.dir) }
        try {
            ctx.applicationContext.getExternalFilesDirs(null).filterNotNull().forEach { d ->
                val f = File(d, FOLDER); if (f.isDirectory && f !in list) list.add(f)
            }
        } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("SdCardMemory", e) }
        if (allFilesGranted(ctx)) {
            val root = File(Environment.getExternalStorageDirectory(), FOLDER)
            if (root.isDirectory && root !in list) list.add(root)
        }
        return list
    }

    fun describe(ctx: Context): String {
        val ts = allTargets(ctx)
        if (ts.isEmpty()) return "No place to keep a memory copy is available (no SD card and no storage access)."
        val state = if (isEnabled(ctx)) "ON" else "OFF"
        val parts = ts.map { t ->
            val f = File(t.dir, FILE)
            val last = if (f.exists()) "copy ${SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(f.lastModified()))}" else "no copy yet"
            "${t.label.ifBlank { "folder" }}: ${t.dir.path} (${if (t.survivesUninstall) "survives uninstall" else "deleted with the app - grant All files access"}; $last)"
        }
        return "Memory backup is $state. " + parts.joinToString(" | ")
    }

    private fun toJson(list: List<MemoryEntity>): String {
        val arr = JSONArray()
        for (m in list) {
            arr.put(
                JSONObject().put("category", m.category).put("key", m.key).put("value", m.value)
                    .put("rawText", m.rawText).put("timestamp", m.timestamp)
            )
        }
        return JSONObject().put("app", "ARKITAK").put("version", 1).put("count", list.size).put("memories", arr).toString(1)
    }

    private fun savedCount(f: File): Int = try {
        if (!f.exists()) 0 else Regex("\"count\"\\s*:\\s*(\\d+)").find(f.readText(Charsets.UTF_8).take(400))?.groupValues?.get(1)?.toInt() ?: 0
    } catch (_: Exception) { 0 }

    /** Keeps one copy per day for a week, so a bad write can never destroy the only good copy. */
    internal fun rotate(dir: File, file: File) {
        try {
            if (!file.exists() || file.length() == 0L) return
            val hist = File(dir, "history").also { it.mkdirs() }
            val stamp = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
            val day = File(hist, file.nameWithoutExtension + "-" + stamp + ".json")
            if (!day.exists()) file.copyTo(day, overwrite = false)
            hist.listFiles()?.filter { it.name.startsWith(file.nameWithoutExtension + "-") }?.sortedByDescending { it.name }?.drop(7)?.forEach { it.delete() }
        } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("SdCardMemory", e) }
    }

    internal fun writeAtomic(dir: File, name: String, text: String) {
        val file = File(dir, name)
        val tmp = File(dir, "$name.tmp")
        tmp.writeText(text, Charsets.UTF_8)
        if (!tmp.renameTo(file)) { file.writeText(text, Charsets.UTF_8); tmp.delete() }
    }

    /** Writes the memory list now, to every target. Returns an error text, or null if at least one copy was written. */
    fun write(ctx: Context, list: List<MemoryEntity>): String? {
        val all = allTargets(ctx)
        if (all.isEmpty()) return "No SD card or storage access is available."
        // Until an old copy was restored, never touch the copies that survive uninstall (they hold the old memory).
        val ts = all.filter { restoreDone(ctx) || !it.survivesUninstall }
        if (ts.isEmpty()) return null
        val safeList = list.filterNot {
            MemorySecretScanner.looksLikeSecret(it.rawText) ||
                MemorySecretScanner.looksLikeSecret(it.key) ||
                MemorySecretScanner.looksLikeSecret(it.value)
        }
        val text = toJson(safeList)
        var ok = 0
        var last = ""
        for (t in ts) {
            try {
                val file = File(t.dir, FILE)
                if (list.isEmpty() && savedCount(file) > 0) continue // never replace a real copy with an empty one
                rotate(t.dir, file)
                if (file.exists()) file.copyTo(File(t.dir, PREV), overwrite = true)
                writeAtomic(t.dir, FILE, text)
                ok++
            } catch (e: Exception) {
                last = e.message.orEmpty()
                Log.w(TAG, "write to ${t.dir} failed: $last")
            }
        }
        return if (ok > 0 || list.isEmpty()) null else "Could not write the copy: $last"
    }

    private fun newestMemoryFile(ctx: Context): File? =
        readableDirs(ctx).flatMap { listOf(File(it, FILE), File(it, PREV)) }.filter { it.exists() && it.length() > 2 }.maxByOrNull { it.lastModified() }

    /**
     * Brings the saved memory back, MERGING it with whatever the new install already has (nothing is duplicated).
     * Returns how many memories were added, or -1 when no saved copy could be read yet (e.g. permission still missing).
     */
    private suspend fun restoreMemories(ctx: Context, repo: MemoryRepository): Int {
        val f = newestMemoryFile(ctx) ?: return -1
        val arr = try { JSONObject(f.readText(Charsets.UTF_8)).optJSONArray("memories") } catch (_: Exception) { null } ?: return -1
        val have = repo.getAllMemories().map { it.category + "|" + it.key + "|" + it.value }.toHashSet()
        var n = 0
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val e = MemoryEntity(
                category = o.optString("category", MemoryEntity.CATEGORY_NOTES), key = o.optString("key"),
                value = o.optString("value"), rawText = o.optString("rawText"),
                timestamp = o.optLong("timestamp", System.currentTimeMillis())
            )
            if (e.value.contains("Tadipaar", true) || e.rawText.contains("Tadipaar", true)) continue // sample data of the original project
            if (MemorySecretScanner.looksLikeSecret(e.rawText) || MemorySecretScanner.looksLikeSecret(e.value)) continue
            if (!have.add(e.category + "|" + e.key + "|" + e.value)) continue
            if (repo.importMemory(e) >= 0L) n++
        }
        Log.i(TAG, "restored $n memories from ${f.path}")
        return n
    }

    /** One restore attempt of everything. Marks the restore as done when a copy was read, or when there is clearly none. */
    suspend fun tryRestore(ctx: Context, repo: MemoryRepository): Int {
        val app = ctx.applicationContext
        if (restoreDone(app)) return 0
        val n = try { restoreMemories(app, repo) } catch (e: Exception) { Log.w(TAG, "restore failed: ${e.message}"); -1 }
        val s = try { StateBackup.restore(app) } catch (e: Exception) { Log.w(TAG, "state restore failed: ${e.message}"); -1 }
        val l = try { com.jarvis.assistant.longmem.LongMemory.restoreFromBackupNow(app) } catch (_: Exception) { 0 }
        val dk = try { if (DeviceKnowledgeStore.tryRestoreFromSd(app)) 1 else 0 } catch (_: Exception) { 0 }
        val foundSomething = n >= 0 || s >= 0 || l > 0 || dk > 0
        // No copy anywhere and we are allowed to look everywhere: this is a fresh start, nothing to wait for.
        if (foundSomething || allFilesGranted(app)) markRestoreDone(app)
        return maxOf(n, 0) + maxOf(s, 0) + l + dk
    }

    /** Called once from the Application: restores after a reinstall, then mirrors every change. */
    @OptIn(FlowPreview::class)
    fun attach(ctx: Context, repo: MemoryRepository, scope: CoroutineScope) {
        val app = ctx.applicationContext
        scope.launch(Dispatchers.IO) {
            try {
                if (isEnabled(app)) tryRestore(app, repo)
            } catch (e: Exception) { Log.w(TAG, "first restore failed: ${e.message}") }
        }
        // After a reinstall the "All files access" permission is gone: keep looking until it is granted.
        scope.launch(Dispatchers.IO) {
            try {
                while (isEnabled(app) && !restoreDone(app)) {
                    delay(15_000L)
                    tryRestore(app, repo)
                }
            } catch (e: Exception) { Log.w(TAG, "restore watcher stopped: ${e.message}") }
        }
        scope.launch(Dispatchers.IO) {
            try {
                repo.getAllMemoriesFlow().debounce(2_000L).collect { list ->
                    if (isEnabled(app) && restoreDone(app)) write(app, list)
                }
            } catch (e: Exception) { Log.w(TAG, "SD memory sync stopped: ${e.message}") }
        }
        scope.launch(Dispatchers.IO) {
            try {
                var lastHash = 0
                while (true) {
                    delay(60_000L)
                    if (!isEnabled(app) || !restoreDone(app)) continue
                    val h = StateBackup.fingerprint(app)
                    if (h != lastHash) { StateBackup.write(app); lastHash = h }
                }
            } catch (e: Exception) { Log.w(TAG, "state sync stopped: ${e.message}") }
        }
    }

    suspend fun handle(ctx: Context, args: JSONObject, repo: MemoryRepository): JSONObject {
        val app = ctx.applicationContext
        val ok = { m: String -> JSONObject().put("success", true).put("message", m) }
        val fail = { m: String -> JSONObject().put("success", false).put("message", m) }
        return when (args.optString("action", "status").lowercase()) {
            "use_sd" -> {
                if (allTargets(app).isEmpty()) return fail("No SD card or storage access is available, so I cannot keep a copy.")
                setEnabled(app, true)
                val err = write(app, repo.getAllMemories())
                StateBackup.write(app)
                DeviceKnowledgeStore.mirrorToSd(app)
                if (err != null) fail(err) else ok("Memory is now copied to the SD card / phone storage. " + describe(app))
            }
            "use_phone" -> { setEnabled(app, false); ok("The outside copy is off. Memory stays inside the app only (it is lost on uninstall).") }
            "sync_now" -> {
                if (allTargets(app).isEmpty()) return fail("No SD card or storage access is available.")
                val err = write(app, repo.getAllMemories())
                StateBackup.write(app)
                DeviceKnowledgeStore.mirrorToSd(app)
                if (err != null) fail(err) else ok("Memory copied. " + describe(app))
            }
            "restore_now" -> {
                prefs(app).edit().putBoolean(KEY_RESTORE_DONE, false).apply()
                val n = tryRestore(app, repo)
                if (restoreDone(app)) ok("Restore finished: $n items brought back from the saved copy.")
                else fail("No saved copy could be read yet. Grant 'All files access' (permission_center), then try again.")
            }
            else -> ok(describe(app))
        }
    }

    fun declaration(): JSONObject = JSONObject().put("name", "memory_storage").put(
        "description",
        "Controls where ARKITAK's memory is kept. The memory copy is kept on the SD card / phone storage so it survives uninstall and reinstall (needs All files access) and is restored automatically. action=status tells where; use_sd turns the live copy on; use_phone turns it off; sync_now copies right now; restore_now brings the saved copy back into this install."
    ).put(
        "parameters",
        JSONObject().put("type", "OBJECT").put(
            "properties",
            JSONObject().put("action", JSONObject().put("type", "STRING").put("description", "status, use_sd, use_phone, sync_now or restore_now"))
        )
    )
}
