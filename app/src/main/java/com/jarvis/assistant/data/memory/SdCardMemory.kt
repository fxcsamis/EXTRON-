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
    private const val KEY_LAST_MERGED_VERSION = "last_merged_version"
    private const val KEY_SEEN_BACKUPS = "seen_backup_signatures"
    internal const val FOLDER = "ARKITAK-Memory"
    private val LEGACY_FOLDERS = listOf(
        FOLDER,
        "ARKITAK",
        "Jarvis-Memory",
        "JARVIS-Memory",
        "JARVIS_MEMORY",
        "JarvisMemory",
        "jarvis_memory",
        "ARKITAK_MEMORY"
    )
    private const val FILE = "memory.json"
    private const val PREV = "memory.prev.json"

    data class Target(val dir: File, val survivesUninstall: Boolean, val label: String = "")

    @Volatile internal var readableDirsOverrideForTesting: ((Context) -> List<File>)? = null
    @Volatile internal var targetsOverrideForTesting: ((Context) -> List<Target>)? = null

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_ENABLED, true)

    fun setEnabled(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_ENABLED, on).apply()
    }

    internal fun restoreDone(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_RESTORE_DONE, false)
    private fun markRestoreDone(ctx: Context) { prefs(ctx).edit().putBoolean(KEY_RESTORE_DONE, true).apply() }

    private fun currentAppVersionCode(ctx: Context): Long = try {
        val pm = ctx.applicationContext.packageManager
        val pInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(ctx.packageName, android.content.pm.PackageManager.PackageInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(ctx.packageName, 0)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pInfo.longVersionCode
        else @Suppress("DEPRECATION") pInfo.versionCode.toLong()
    } catch (_: Exception) {
        0L
    }

    internal fun allFilesGranted(ctx: Context): Boolean = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Environment.isExternalStorageManager()
        else ctx.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) == android.content.pm.PackageManager.PERMISSION_GRANTED
    } catch (_: Throwable) {
        false
    }

    private fun usable(dir: File): Boolean = try { dir.isDirectory || dir.mkdirs() } catch (_: Exception) { false }

    /** Every place a copy can live, best first: SD card root, phone storage root (both survive uninstall), then app folders. */
    fun allTargets(ctx: Context): List<Target> {
        targetsOverrideForTesting?.let { return it(ctx) }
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

    /** Every folder where an old or current copy might exist (including legacy names), used to find backups to restore/merge. */
    internal fun readableDirs(ctx: Context): List<File> {
        readableDirsOverrideForTesting?.let { return it(ctx) }
        val list = ArrayList<File>()
        val seenPaths = HashSet<String>()
        fun addIfDir(dir: File?) {
            if (dir != null && dir.isDirectory && seenPaths.add(dir.absolutePath)) {
                list.add(dir)
            }
        }
        allTargets(ctx).forEach { addIfDir(it.dir) }
        val granted = allFilesGranted(ctx)
        try {
            val extDirs = ctx.applicationContext.getExternalFilesDirs(null).filterNotNull()
            for (d in extDirs) {
                for (name in LEGACY_FOLDERS) addIfDir(File(d, name))
                if (granted) {
                    val volumeRoot = d.absolutePath.substringBefore("/Android/", "")
                    if (volumeRoot.isNotBlank()) {
                        for (name in LEGACY_FOLDERS) addIfDir(File(volumeRoot, name))
                    }
                }
            }
        } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("SdCardMemory", e) }
        if (granted) {
            val storageRoot = try { Environment.getExternalStorageDirectory() } catch (_: Exception) { null }
            if (storageRoot != null) {
                for (name in LEGACY_FOLDERS) {
                    addIfDir(File(storageRoot, name))
                }
                addIfDir(File(File(storageRoot, Environment.DIRECTORY_DOWNLOADS), FOLDER))
                addIfDir(File(File(storageRoot, Environment.DIRECTORY_DOCUMENTS), FOLDER))
                addIfDir(File(File(storageRoot, Environment.DIRECTORY_DOWNLOADS), "Jarvis-Memory"))
            }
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
        // Until an old copy was restored/merged, never touch the copies that survive uninstall (they hold the old memory).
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

    internal fun collectMemoryBackupFiles(ctx: Context): List<File> {
        val seen = HashSet<String>()
        val files = ArrayList<File>()
        fun addIfValid(f: File) {
            if (f.isFile && f.length() > 2 && seen.add(f.absolutePath)) files.add(f)
        }
        for (dir in readableDirs(ctx)) {
            addIfValid(File(dir, PREV))
            addIfValid(File(dir, FILE))
            addIfValid(File(dir, "memories.json"))
            val histDir = File(dir, "history")
            if (histDir.isDirectory) {
                histDir.listFiles { f -> f.isFile && f.name.startsWith("memory") && f.name.endsWith(".json") }
                    ?.sortedBy { it.lastModified() }
                    ?.forEach { addIfValid(it) }
            }
            val backupDir = File(dir, "backup")
            if (backupDir.isDirectory) {
                backupDir.listFiles { f -> f.isFile && f.name.endsWith(".json") }
                    ?.sortedBy { it.lastModified() }
                    ?.forEach { addIfValid(it) }
            }
            dir.listFiles { f -> f.isFile && f.name.endsWith(".json") && (f.name.contains("memory", true) || f.name.contains("memories", true)) }
                ?.sortedBy { it.lastModified() }
                ?.forEach { addIfValid(it) }
        }
        return files.sortedBy { it.lastModified() }
    }

    private fun normalizeCategory(raw: String?): String {
        val lower = raw.orEmpty().trim().lowercase(Locale.ROOT)
        return when {
            lower == "personal" || lower == "personal_identity" || lower == "personality_profile" || lower == "identity" ->
                MemoryEntity.CATEGORY_PERSONAL
            lower == "preferences" || lower == "preference" || lower == "favorite_things" || lower == "unfavorite_things" || lower == "work_preferences" || lower == "music" ->
                MemoryEntity.CATEGORY_PREFERENCES
            lower == "contacts" || lower == "contact" || lower == "relationship_context" || lower == "people" ->
                MemoryEntity.CATEGORY_CONTACTS
            lower == "routines" || lower == "routine" || lower == "daily_activity" || lower == "schedule" ->
                MemoryEntity.CATEGORY_ROUTINES
            lower == "notes" || lower == "note" || lower.isBlank() ->
                MemoryEntity.CATEGORY_NOTES
            else -> MemoryEntity.ALL_CATEGORIES.firstOrNull { it.equals(raw?.trim(), ignoreCase = true) }
                ?: MemoryEntity.CATEGORY_NOTES
        }
    }

    internal fun parseMemoryEntitiesFromText(rawJson: String): List<MemoryEntity> {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) return emptyList()
        val arr: JSONArray = when {
            trimmed.startsWith("[") -> try { JSONArray(trimmed) } catch (_: Exception) { return emptyList() }
            trimmed.startsWith("{") -> {
                val root = try { JSONObject(trimmed) } catch (_: Exception) { return emptyList() }
                root.optJSONArray("memories")
                    ?: root.optJSONArray("items")
                    ?: root.optJSONArray("data")
                    ?: root.optJSONArray("records")
                    ?: root.optJSONArray("notes")
                    ?: return emptyList()
            }
            else -> return emptyList()
        }
        val out = ArrayList<MemoryEntity>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val rawText = listOf("rawText", "raw_text", "text", "fact", "memory", "content", "description", "value")
                .firstNotNullOfOrNull { k -> o.optString(k).trim().takeIf { it.isNotBlank() } }
                ?: continue
            val value = o.optString("value").trim().ifBlank { rawText }
            val key = listOf("key", "title", "subject")
                .firstNotNullOfOrNull { k -> o.optString(k).trim().takeIf { it.isNotBlank() } }
                ?: rawText.take(40).trim()
            val catRaw = o.optString("category").ifBlank { o.optString("cat") }
            val category = normalizeCategory(catRaw)
            val ts = listOf("timestamp", "updatedAt", "createdAt", "time")
                .firstOrNull { o.has(it) && o.optLong(it, 0L) > 0L }
                ?.let { o.optLong(it) }
                ?: System.currentTimeMillis()
            out.add(
                MemoryEntity(
                    category = category,
                    key = key,
                    value = value,
                    rawText = rawText,
                    timestamp = ts
                )
            )
        }
        return out
    }

    private fun dedupKey(e: MemoryEntity): String {
        val normText = e.rawText.trim().lowercase(Locale.ROOT).replace(Regex("\\s+"), " ")
        return if (e.key.equals("favorite_song", ignoreCase = true) || e.key.equals("user_birthday", ignoreCase = true)) {
            e.category.lowercase(Locale.ROOT) + "|" + e.key.trim().lowercase(Locale.ROOT) + "|" + e.value.trim().lowercase(Locale.ROOT)
        } else {
            e.category.lowercase(Locale.ROOT) + "|" + normText
        }
    }

    /**
     * Brings all saved memories back from ALL readable SD card / shared storage backups (including legacy folders & schemas),
     * MERGING them into Room without duplicating anything. Returns how many memories were added, or -1 if no readable backups exist.
     */
    private suspend fun restoreMemories(ctx: Context, repo: MemoryRepository): Int {
        val files = collectMemoryBackupFiles(ctx)
        if (files.isEmpty()) return -1
        val existing = repo.getAllMemories()
        val haveKeys = existing.mapTo(HashSet()) { it.category + "|" + it.key + "|" + it.value }
        val haveNorm = existing.mapTo(HashSet()) { dedupKey(it) }
        var n = 0
        var parsedAnyFile = false
        for (f in files) {
            val entries = try {
                parseMemoryEntitiesFromText(f.readText(Charsets.UTF_8))
            } catch (_: Exception) {
                emptyList()
            }
            if (entries.isNotEmpty() || try { f.readText(Charsets.UTF_8).contains("memories") } catch (_: Exception) { false }) {
                parsedAnyFile = true
            }
            for (e in entries) {
                if (e.value.contains("Tadipaar", true) || e.rawText.contains("Tadipaar", true)) continue // sample data of the original project
                if (MemorySecretScanner.looksLikeSecret(e.rawText) || MemorySecretScanner.looksLikeSecret(e.value)) continue
                val legacyKey = e.category + "|" + e.key + "|" + e.value
                val nKey = dedupKey(e)
                if (legacyKey in haveKeys || nKey in haveNorm) continue
                haveKeys.add(legacyKey)
                haveNorm.add(nKey)
                if (repo.importMemory(e) >= 0L) n++
            }
        }
        if (!parsedAnyFile) return -1
        Log.i(TAG, "merged $n memories from ${files.size} backup file(s)")
        return n
    }

    private fun backupSignatures(ctx: Context): Set<String> {
        val sigs = HashSet<String>()
        for (dir in readableDirs(ctx)) {
            dir.walkTopDown().maxDepth(3).filter { it.isFile && it.length() > 2 && (it.name.endsWith(".json") || it.name.endsWith(".jsonl") || it.name.endsWith(".gz")) }.forEach { f ->
                sigs.add("${f.absolutePath}|${f.length()}|${f.lastModified()}")
            }
        }
        return sigs
    }

    private fun hasUnmergedChanges(ctx: Context): Boolean {
        val sp = prefs(ctx)
        if (!restoreDone(ctx)) return true
        val ver = currentAppVersionCode(ctx)
        if (ver > 0L && sp.getLong(KEY_LAST_MERGED_VERSION, 0L) != ver) return true
        val seen = sp.getStringSet(KEY_SEEN_BACKUPS, emptySet()).orEmpty()
        val current = backupSignatures(ctx)
        return current.any { it !in seen }
    }

    private fun recordMergedSnapshot(ctx: Context, sigs: Set<String>) {
        val ed = prefs(ctx).edit()
            .putBoolean(KEY_RESTORE_DONE, true)
            .putStringSet(KEY_SEEN_BACKUPS, sigs)
        val ver = currentAppVersionCode(ctx)
        if (ver > 0L) ed.putLong(KEY_LAST_MERGED_VERSION, ver)
        ed.apply()
    }

    /** One restore/merge attempt across all readable SD/storage copies. Re-runs automatically on app update or when new SD backups become readable. */
    suspend fun tryRestore(ctx: Context, repo: MemoryRepository, force: Boolean = false): Int {
        val app = ctx.applicationContext
        if (!force && !hasUnmergedChanges(app)) return 0
        val currentSigs = backupSignatures(app)
        val n = try { restoreMemories(app, repo) } catch (e: Exception) { Log.w(TAG, "restore failed: ${e.message}"); -1 }
        val s = try { StateBackup.restore(app) } catch (e: Exception) { Log.w(TAG, "state restore failed: ${e.message}"); -1 }
        val l = try { com.jarvis.assistant.longmem.LongMemory.restoreFromBackupNow(app) } catch (_: Exception) { 0 }
        val dk = try { if (DeviceKnowledgeStore.tryRestoreFromSd(app)) 1 else 0 } catch (_: Exception) { 0 }
        val foundSomething = n >= 0 || s >= 0 || l > 0 || dk > 0 || currentSigs.isNotEmpty()
        // Mark restore checked when something was merged or All files access lets us inspect everywhere.
        if (foundSomething || allFilesGranted(app)) {
            recordMergedSnapshot(app, currentSigs)
        }
        return maxOf(n, 0) + maxOf(s, 0) + l + dk
    }

    @Volatile
    private var initialRestoreSignal: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    suspend fun awaitInitialRestore(timeoutMs: Long = 1_500L) {
        val signal = initialRestoreSignal ?: return
        kotlinx.coroutines.withTimeoutOrNull(timeoutMs) {
            signal.await()
        }
    }

    /** Called once from the Application: merges old SD/storage copies FIRST, then keeps backups up to date. */
    @OptIn(FlowPreview::class)
    fun attach(ctx: Context, repo: MemoryRepository, scope: CoroutineScope) {
        val app = ctx.applicationContext
        val initialRestoreDone = kotlinx.coroutines.CompletableDeferred<Unit>()
        initialRestoreSignal = initialRestoreDone
        scope.launch(Dispatchers.IO) {
            try {
                if (isEnabled(app)) tryRestore(app, repo)
            } catch (e: Exception) {
                Log.w(TAG, "first restore failed: ${e.message}")
            } finally {
                initialRestoreDone.complete(Unit)
            }
        }
        // Keep watching until restoreDone OR whenever All Files Access is granted later / SD card is inserted.
        scope.launch(Dispatchers.IO) {
            try {
                while (isEnabled(app)) {
                    delay(15_000L)
                    if (hasUnmergedChanges(app)) tryRestore(app, repo)
                }
            } catch (e: Exception) { Log.w(TAG, "restore watcher stopped: ${e.message}") }
        }
        scope.launch(Dispatchers.IO) {
            try {
                initialRestoreDone.await()
                repo.getAllMemoriesFlow().debounce(2_000L).collect { list ->
                    if (isEnabled(app) && restoreDone(app)) write(app, list)
                }
            } catch (e: Exception) { Log.w(TAG, "SD memory sync stopped: ${e.message}") }
        }
        scope.launch(Dispatchers.IO) {
            try {
                initialRestoreDone.await()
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
