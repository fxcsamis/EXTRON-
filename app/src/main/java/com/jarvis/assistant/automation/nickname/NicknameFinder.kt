package com.jarvis.assistant.automation.nickname

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.database.ContentObserver
import android.media.MediaScannerConnection
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import com.jarvis.assistant.data.memory.SdCardMemory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Smart nickname finder for music and other files.
 *
 * The user names a file by a short nickname ("Barsat") once; ARKITAK remembers the link to the real file (name, place,
 * a fingerprint of the content), finds it again even if it was moved or renamed, and plays/opens it whenever the nickname
 * is spoken in Bangla, Banglish or English. The whole phone (internal storage + SD card) is searched through a
 * background index. Nothing is modified, renamed or deleted without the user's clear yes.
 */
object NicknameFinder {
    private const val TAG = "NicknameFinder"
    private const val NICK_FILE = "arkitak_nicknames.json"
    private const val INDEX_FILE = "arkitak_file_index.json"
    private const val STALE_MS = 12L * 3_600_000L
    private const val MAX_ENTRIES = 60_000

    private val AUDIO = setOf("mp3", "m4a", "aac", "wav", "ogg", "opus", "flac", "amr", "wma", "mka", "mid", "midi", "m4b")
    private val VIDEO = setOf("mp4", "mkv", "webm", "avi", "mov", "3gp", "flv")
    private val DOCS = setOf("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "epub", "csv", "odt")
    private val IMAGES = setOf("jpg", "jpeg", "png", "webp", "gif")

    class Entry(val path: String, val name: String, val size: Long, val modified: Long, val type: String, val mediaId: Long)

    class Nick(
        var nick: String, var originalName: String, var path: String, var type: String, var storage: String, var fp: String,
        var size: Long, var mediaId: Long, val createdAt: Long, var lastUsed: Long, var plays: Int, val renamedFrom: MutableList<String>
    ) {
        val norm: String get() = NicknameText.tokens(nick).joinToString(" ").ifBlank { NicknameText.latin(nick).trim() }
        fun toJson(): JSONObject = JSONObject().put("nick", nick).put("originalName", originalName).put("path", path).put("type", type)
            .put("storage", storage).put("fp", fp).put("size", size).put("mediaId", mediaId).put("createdAt", createdAt)
            .put("lastUsed", lastUsed).put("plays", plays).put("renamedFrom", JSONArray(renamedFrom))
    }

    class Candidate(val path: String, val name: String, val score: Double, val via: String, val nick: String?, val type: String, val size: Long, val mediaId: Long)
    class Resolution(val candidates: List<Candidate>, val confident: Boolean)

    private val lock = Any()
    private var nicks: MutableList<Nick>? = null
    private var index: List<Entry>? = null
    private var indexTime = 0L
    private val refreshing = AtomicBoolean(false)
    @Volatile private var dirty = false
    @Volatile private var lastCandidates: List<Candidate> = emptyList()
    @Volatile private var lastPlayed: Candidate? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var backupJob: Job? = null
    private var watching = false

    // ------------------------------------------------------------------ persistence

    private fun nickFile(ctx: Context) = File(ctx.applicationContext.filesDir, NICK_FILE)

    private fun nickFromJson(o: JSONObject): Nick? {
        val n = o.optString("nick").trim()
        val p = o.optString("path")
        if (n.isEmpty()) return null
        val rf = mutableListOf<String>()
        o.optJSONArray("renamedFrom")?.let { a -> for (i in 0 until a.length()) rf.add(a.optString(i)) }
        return Nick(n, o.optString("originalName"), p, o.optString("type", "audio"), o.optString("storage"), o.optString("fp"),
            o.optLong("size"), o.optLong("mediaId"), o.optLong("createdAt", System.currentTimeMillis()), o.optLong("lastUsed"), o.optInt("plays"), rf)
    }

    private fun loadNicks(ctx: Context): MutableList<Nick> = synchronized(lock) {
        nicks?.let { return it }
        val list = mutableListOf<Nick>()
        try {
            val f = nickFile(ctx)
            if (f.exists()) {
                val arr = JSONObject(f.readText(Charsets.UTF_8)).optJSONArray("nicknames") ?: JSONArray()
                for (i in 0 until arr.length()) nickFromJson(arr.getJSONObject(i))?.let { list.add(it) }
            }
        } catch (e: Exception) { Log.w(TAG, "nickname file unreadable: ${e.message}") }
        nicks = list
        list
    }

    private fun saveNicks(ctx: Context) {
        val app = ctx.applicationContext
        synchronized(lock) {
            try {
                val arr = JSONArray(); (nicks ?: mutableListOf()).forEach { arr.put(it.toJson()) }
                val f = nickFile(app); val tmp = File(f.path + ".tmp")
                tmp.writeText(JSONObject().put("version", 1).put("nicknames", arr).toString(), Charsets.UTF_8)
                if (!tmp.renameTo(f)) { f.writeText(tmp.readText(Charsets.UTF_8), Charsets.UTF_8); tmp.delete() }
            } catch (e: Exception) { Log.w(TAG, "nickname save failed: ${e.message}") }
        }
        // copy to the SD card / phone storage a few seconds later so a reinstall keeps the nicknames
        backupJob?.cancel()
        backupJob = scope.launch {
            delay(4_000L)
            try { if (SdCardMemory.isEnabled(app)) com.jarvis.assistant.data.memory.StateBackup.write(app) } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("NicknameFinder", e) }
        }
    }

    /** Called when a saved state is restored after a reinstall: adds nicknames that are not here yet. */
    fun importMerge(ctx: Context, text: String): Int {
        val list = loadNicks(ctx)
        var added = 0
        val arr = JSONObject(text).optJSONArray("nicknames") ?: return 0
        synchronized(lock) {
            for (i in 0 until arr.length()) {
                val n = nickFromJson(arr.getJSONObject(i)) ?: continue
                if (list.none { it.norm == n.norm }) { list.add(n); added++ }
            }
        }
        if (added > 0) saveNicks(ctx)
        return added
    }

    // ------------------------------------------------------------------ permissions + index

    fun hasAccess(ctx: Context): Boolean {
        if (SdCardMemory.allFilesGranted(ctx)) return true
        val perm = if (android.os.Build.VERSION.SDK_INT >= 33) android.Manifest.permission.READ_MEDIA_AUDIO else android.Manifest.permission.READ_EXTERNAL_STORAGE
        return ctx.checkSelfPermission(perm) == android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    private fun typeOf(ext: String): String? = when {
        ext in AUDIO -> "audio"; ext in VIDEO -> "video"; ext in DOCS -> "document"; ext in IMAGES -> "image"; else -> null
    }

    private fun roots(ctx: Context): List<File> {
        val out = LinkedHashSet<File>()
        out.add(Environment.getExternalStorageDirectory())
        try { ctx.getExternalFilesDirs(null).filterNotNull().forEach { out.add(File(it.absolutePath.substringBefore("/Android/"))) } } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("NicknameFinder", e) }
        return out.filter { it.isDirectory }
    }

    private fun storageOf(path: String): String =
        if (path.startsWith(Environment.getExternalStorageDirectory().path)) "Internal storage" else "SD card"

    private fun loadIndex(ctx: Context): List<Entry> = synchronized(lock) {
        index?.let { return it }
        val list = ArrayList<Entry>()
        try {
            val f = File(ctx.applicationContext.filesDir, INDEX_FILE)
            if (f.exists()) {
                val root = JSONObject(f.readText(Charsets.UTF_8))
                indexTime = root.optLong("time")
                val arr = root.optJSONArray("e") ?: JSONArray()
                for (i in 0 until arr.length()) {
                    val a = arr.getJSONArray(i)
                    list.add(Entry(a.getString(0), a.getString(1), a.optLong(2), a.optLong(3), a.optString(4, "audio"), a.optLong(5)))
                }
            }
        } catch (e: Exception) { Log.w(TAG, "index unreadable: ${e.message}") }
        index = list
        list
    }

    /** Scans MediaStore and (with All files access) the folders themselves. Returns the number of files found. */
    fun rebuildIndex(ctx: Context, maxMs: Long = 90_000L): Int {
        val app = ctx.applicationContext
        val deadline = System.currentTimeMillis() + maxMs
        val map = LinkedHashMap<String, Entry>()
        try {
            val proj = arrayOf(MediaStore.Audio.Media._ID, MediaStore.Audio.Media.DISPLAY_NAME, MediaStore.Audio.Media.DATA, MediaStore.Audio.Media.SIZE, MediaStore.Audio.Media.DATE_MODIFIED)
            app.contentResolver.query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, proj, null, null, null)?.use { c ->
                while (c.moveToNext() && map.size < MAX_ENTRIES) {
                    val path = c.getString(2) ?: continue
                    if (path.contains("/Ringtones/") || path.contains("/Notifications/") || path.contains("/Alarms/")) continue
                    map[path] = Entry(path, c.getString(1) ?: File(path).name, c.getLong(3), c.getLong(4) * 1000L, "audio", c.getLong(0))
                }
            }
        } catch (e: Exception) { Log.w(TAG, "MediaStore scan failed: ${e.message}") }
        if (SdCardMemory.allFilesGranted(app)) {
            val stack = ArrayDeque<Pair<File, Int>>()
            roots(app).forEach { stack.addLast(it to 0) }
            while (stack.isNotEmpty() && System.currentTimeMillis() < deadline && map.size < MAX_ENTRIES) {
                val (dir, depth) = stack.removeLast()
                val kids = try { dir.listFiles() } catch (_: Exception) { null } ?: continue
                for (f in kids) {
                    val name = f.name
                    if (f.isDirectory) {
                        if (depth >= 12 || name == SdCardMemory.FOLDER || name == ".thumbnails" || name == ".cache" || name == ".trash") continue
                        val p = f.path
                        if (p.endsWith("/Android/data") || p.endsWith("/Android/obb")) continue
                        stack.addLast(f to depth + 1)
                    } else {
                        val type = typeOf(name.substringAfterLast('.', "").lowercase(Locale.ROOT)) ?: continue
                        if (type == "audio" && (f.path.contains("/Ringtones/") || f.path.contains("/Notifications/") || f.path.contains("/Alarms/"))) continue
                        if (!map.containsKey(f.path)) map[f.path] = Entry(f.path, name, f.length(), f.lastModified(), type, 0L)
                    }
                }
            }
        }
        val list = map.values.toList()
        synchronized(lock) {
            index = list; indexTime = System.currentTimeMillis()
            try {
                val arr = JSONArray()
                list.forEach { arr.put(JSONArray().put(it.path).put(it.name).put(it.size).put(it.modified).put(it.type).put(it.mediaId)) }
                File(app.filesDir, INDEX_FILE).writeText(JSONObject().put("time", indexTime).put("e", arr).toString(), Charsets.UTF_8)
            } catch (e: Exception) { Log.w(TAG, "index save failed: ${e.message}") }
        }
        dirty = false
        Log.i(TAG, "index: ${list.size} files")
        return list.size
    }

    /** Background refresh when the index is old or the media library changed. Never blocks. */
    fun refreshInBackground(ctx: Context, force: Boolean = false) {
        val app = ctx.applicationContext
        if (!hasAccess(app)) return
        loadIndex(app)
        if (!force && !dirty && System.currentTimeMillis() - indexTime < STALE_MS && indexTime > 0) return
        if (!refreshing.compareAndSet(false, true)) return
        scope.launch {
            try { rebuildIndex(app) } catch (e: Exception) { Log.w(TAG, "refresh failed: ${e.message}") } finally { refreshing.set(false) }
        }
    }

    /** Starts the quiet background upkeep: a first/stale scan and a watcher for new or removed songs. */
    fun start(ctx: Context) {
        val app = ctx.applicationContext
        scope.launch { delay(25_000L); refreshInBackground(app) }
        if (watching) return
        watching = true
        try {
            app.contentResolver.registerContentObserver(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, true, object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) {
                    dirty = true
                    scope.launch { delay(30_000L); refreshInBackground(app) }
                }
            })
        } catch (e: Exception) { Log.w(TAG, "watcher not started: ${e.message}") }
    }

    private fun currentIndex(ctx: Context): List<Entry> {
        val l = loadIndex(ctx)
        if (l.isEmpty() && hasAccess(ctx)) { rebuildIndex(ctx, 20_000L); return loadIndex(ctx) }
        refreshInBackground(ctx)
        return l
    }

    // ------------------------------------------------------------------ fingerprints + locating

    private fun fingerprint(f: File): String = try {
        val md = MessageDigest.getInstance("MD5")
        f.inputStream().use { s -> val b = ByteArray(65_536); val n = s.read(b); if (n > 0) md.update(b, 0, n) }
        f.length().toString() + ":" + md.digest().joinToString("") { "%02x".format(it) }
    } catch (_: Exception) { "" }

    /** The nickname's file where it is now: same place, or moved/renamed (found by size, name and content fingerprint). */
    private fun locate(ctx: Context, n: Nick): File? {
        val here = File(n.path)
        if (n.path.isNotBlank() && here.exists()) return here
        val idx = currentIndex(ctx)
        fun adopt(f: File): File {
            n.path = f.path; n.storage = storageOf(f.path)
            idx.firstOrNull { it.path == f.path }?.let { n.mediaId = it.mediaId }
            saveNicks(ctx)
            return f
        }
        // 1. same size, then check the content fingerprint
        if (n.size > 0 && n.fp.isNotBlank()) {
            for (e in idx.filter { it.size == n.size && it.type == n.type }) {
                val f = File(e.path)
                if (f.exists() && fingerprint(f) == n.fp) return adopt(f)
            }
        }
        // 2. same original / known earlier names
        val names = (listOf(n.originalName) + n.renamedFrom + listOf(File(n.path).name)).filter { it.isNotBlank() }.toSet()
        idx.firstOrNull { it.name in names && File(it.path).exists() }?.let { return adopt(File(it.path)) }
        // 3. the index may be old: rescan once, then try again
        if (System.currentTimeMillis() - indexTime > 120_000L && hasAccess(ctx)) {
            rebuildIndex(ctx, 30_000L)
            val again = loadIndex(ctx)
            for (e in again) {
                if (e.name in names && File(e.path).exists()) return adopt(File(e.path))
                if (n.size > 0 && e.size == n.size && n.fp.isNotBlank() && File(e.path).exists() && fingerprint(File(e.path)) == n.fp) return adopt(File(e.path))
            }
        }
        return null
    }

    // ------------------------------------------------------------------ search

    private fun candidateOf(n: Nick, f: File, score: Double, via: String) =
        Candidate(f.path, f.name, score, via, n.nick, n.type, f.length(), n.mediaId)

    /**
     * Finds files for a spoken request. Order: saved nicknames (exact, then spelling variants), then file names in the index.
     * [nicknamesOnly] limits it to saved nicknames (used by the automatic "play" hook).
     */
    fun resolve(ctx: Context, raw: String, limit: Int = 5, nicknamesOnly: Boolean = false, skipNicknames: Boolean = false): Resolution {
        val app = ctx.applicationContext
        val qt = NicknameText.tokens(raw)
        if (qt.isEmpty()) return Resolution(emptyList(), false)
        val q = qt.joinToString(" ")
        val out = ArrayList<Candidate>()
        if (!skipNicknames) {
            val scored = loadNicks(app).map { it to NicknameText.nickScore(q, it.norm) }.filter { it.second >= 0.85 }.sortedByDescending { it.second }
            for ((n, s) in scored) {
                val f = locate(app, n) ?: continue
                out.add(candidateOf(n, f, s, if (s >= 0.999) "nickname" else "nickname-similar"))
                if (out.size >= limit) break
            }
            if (out.isNotEmpty()) {
                val best = out[0]
                val clash = out.size > 1 && out[1].score >= best.score - 0.04 && out[1].path != best.path
                return Resolution(out, !clash)
            }
            if (nicknamesOnly) return Resolution(emptyList(), false)
        }
        // index search
        val scoredFiles = ArrayList<Pair<Entry, Double>>()
        val strong = ArrayList<Pair<Entry, Double>>()
        for (e in currentIndex(app)) {
            val ft = NicknameText.fileTokens(e.name)
            if (ft.isEmpty()) continue
            val matched = qt.count { t -> ft.any { NicknameText.sameWord(t, it) } }
            val coverage = matched.toDouble() / qt.size
            if (coverage < 0.6) continue
            val joined = NicknameText.skeleton(ft.joinToString(""))
            val whole = joined.length >= 3 && joined == NicknameText.skeleton(qt.joinToString(""))
            val score = if (whole) 0.97 else coverage * 0.85 + 0.15 * (matched.toDouble() / ft.size.coerceAtLeast(1))
            scoredFiles.add(e to score)
            if (coverage >= 0.999) strong.add(e to score)
        }
        // one entry per real file: copies with the same size and name collapse
        val seen = HashSet<String>()
        val ranked = scoredFiles.sortedWith(compareByDescending<Pair<Entry, Double>> { it.second }.thenBy { it.first.name.length })
            .filter { seen.add(it.first.size.toString() + "|" + NicknameText.fileTokens(it.first.name).joinToString("")) }
            .take(limit)
        for ((e, s) in ranked) out.add(Candidate(e.path, e.name, s, "filename", null, e.type, e.size, e.mediaId))
        val strongKeys = strong.map { it.first.path }.toSet()
        val strongRanked = out.filter { it.path in strongKeys }
        val confident = strongRanked.isNotEmpty() && out.isNotEmpty() && strongRanked[0] === out[0] &&
            (out.size == 1 || out[1].score <= out[0].score - 0.12)
        return Resolution(out, confident)
    }

    // ------------------------------------------------------------------ learning

    private fun displayNick(raw: String): String {
        val w = NicknameText.words(raw).joinToString(" ").trim()
        return if (w.isEmpty()) raw.trim() else w.replaceFirstChar { it.titlecase(Locale.getDefault()) }
    }

    /** Links [nickname] to the file for good (or replaces an older link of the same nickname). */
    fun learn(ctx: Context, nickname: String, c: Candidate): Nick {
        val app = ctx.applicationContext
        val list = loadNicks(app)
        val f = File(c.path)
        val n = Nick(displayNick(nickname), c.name, c.path, c.type, storageOf(c.path), if (f.exists()) fingerprint(f) else "",
            c.size, c.mediaId, System.currentTimeMillis(), 0L, 0, mutableListOf())
        synchronized(lock) {
            val old = list.firstOrNull { it.norm == n.norm }
            if (old != null) list.remove(old)
            list.add(n)
        }
        saveNicks(app)
        return n
    }

    private fun touch(ctx: Context, c: Candidate) {
        val list = loadNicks(ctx)
        val n = synchronized(lock) { list.firstOrNull { it.path == c.path } } ?: return
        n.lastUsed = System.currentTimeMillis(); n.plays++
        saveNicks(ctx)
    }

    // ------------------------------------------------------------------ play / open

    fun playCandidate(ctx: Context, c: Candidate): Boolean {
        val app = ctx.applicationContext
        val title = File(c.path).nameWithoutExtension
        val ok = if (c.type == "audio") NicknamePlayer.play(app, c.path, title, c.mediaId) || NicknamePlayer.openExternally(app, c.path)
        else NicknamePlayer.openExternally(app, c.path)
        if (ok) { lastPlayed = c; touch(app, c) }
        return ok
    }

    /** Hook for the normal "play ..." commands: plays only when the words match a SAVED NICKNAME with confidence. Returns the title or null. */
    fun tryPlayLocal(ctx: Context, query: String): String? {
        val q = query.trim()
        if (q.isEmpty() || q.contains("youtube", true) || q.equals("my favorite song", true)) return null
        if (loadNicks(ctx).isEmpty()) return null
        val r = resolve(ctx, q, 3, nicknamesOnly = true)
        val c = r.candidates.firstOrNull() ?: return null
        if (!r.confident) return null
        return if (playCandidate(ctx, c)) (c.nick ?: c.name) else null
    }

    fun stopPlayback(ctx: Context): Boolean = NicknamePlayer.stop(ctx)

    /** Names the assistant already knows, added to its instructions so it recognises them when spoken. */
    fun promptSection(ctx: Context): String {
        val l = loadNicks(ctx)
        if (l.isEmpty()) return ""
        return "SAVED SONG/FILE NICKNAMES (the user's own words for files on the phone; play/open them with nickname_finder): " +
            l.sortedByDescending { it.lastUsed }.take(40).joinToString(", ") { it.nick }
    }

    // ------------------------------------------------------------------ rename (only with the user's yes)

    private fun safeName(raw: String, ext: String): String {
        var n = raw.trim().replace(Regex("[\\\\/:*?\"<>|]"), "_").replace(Regex("\\s+"), " ")
        if (n.isEmpty()) n = "file"
        if (!n.contains('.') || n.substringAfterLast('.').length > 5) n += if (ext.isNotEmpty()) ".$ext" else ""
        return n
    }

    private fun renameFile(ctx: Context, n: Nick, f: File, newName: String): String? {
        val app = ctx.applicationContext
        val target = File(f.parentFile, safeName(newName, f.extension))
        if (target.path == f.path) return "The file already has that name."
        if (target.exists()) return "A file named ${target.name} already exists in that folder, so I did not rename anything."
        val oldPath = f.path; val oldName = f.name
        var done = try { f.renameTo(target) } catch (_: Exception) { false }
        if (!done && n.mediaId > 0) {
            done = try {
                val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, n.mediaId)
                app.contentResolver.update(uri, ContentValues().apply { put(MediaStore.Audio.Media.DISPLAY_NAME, target.name) }, null, null) > 0
            } catch (_: Exception) { false }
        }
        if (!done) return "Android did not allow renaming this file (it needs 'All files access' or the file belongs to another app). The nickname still works with the old name."
        if (oldName !in n.renamedFrom && oldName != n.originalName) n.renamedFrom.add(oldName)
        n.path = target.path
        synchronized(lock) {
            index = loadIndex(app).map { if (it.path == oldPath) Entry(target.path, target.name, it.size, it.modified, it.type, it.mediaId) else it }
        }
        saveNicks(app)
        try { MediaScannerConnection.scanFile(app, arrayOf(oldPath, target.path), null, null) } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("NicknameFinder", e) }
        dirty = true
        return null
    }

    // ------------------------------------------------------------------ the tool

    private fun candJson(i: Int, c: Candidate): JSONObject {
        val folder = File(c.path).parent?.substringAfterLast('/') ?: ""
        return JSONObject().put("choice", i + 1).put("name", c.name).put("folder", folder).put("storage", storageOf(c.path))
            .put("match", c.via).put("path", c.path)
    }

    suspend fun handle(ctx: Context, args: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        val app = ctx.applicationContext
        val ok = { m: String -> JSONObject().put("success", true).put("message", m) }
        val fail = { m: String -> JSONObject().put("success", false).put("message", m) }
        val needAccess = "I cannot read the phone's files yet. Ask the user to allow it (permission_center for all_files or storage), then try again."
        val action = args.optString("action", "play").lowercase(Locale.ROOT).trim()
        val query = args.optString("query", "").trim()
        val nickname = args.optString("nickname", "").trim()
        val path = args.optString("path", "").trim()
        val choice = args.optInt("choice", 0)

        fun pick(): Candidate? {
            if (choice in 1..lastCandidates.size) return lastCandidates[choice - 1]
            if (path.isNotEmpty()) {
                val f = File(path)
                if (f.exists()) return Candidate(f.path, f.name, 1.0, "path", null, typeOf(f.extension.lowercase(Locale.ROOT)) ?: "audio", f.length(), 0L)
            }
            return null
        }
        fun needsChoice(r: Resolution): JSONObject {
            lastCandidates = r.candidates
            val arr = JSONArray(); r.candidates.forEachIndexed { i, c -> arr.put(candJson(i, c)) }
            return JSONObject().put("success", false).put("needs_choice", true).put("candidates", arr)
                .put("message", "More than one file could be meant. Read the names to the user (short: file name and folder), ask which one, then call again with choice=<number>.")
        }

        try {
            when (action) {
                "stop" -> if (NicknamePlayer.stop(app)) ok("Stopped the music.") else ok("Nothing from the phone's files was playing.")
                "pause" -> if (NicknamePlayer.pause()) ok("Paused.") else fail("Nothing is playing.")
                "resume" -> if (NicknamePlayer.resume()) ok("Playing again.") else fail("Nothing to resume.")
                "status" -> {
                    val n = loadNicks(app).size
                    ok("Nicknames saved: $n. Indexed files: ${loadIndex(app).size}. Now playing: ${NicknamePlayer.currentTitle ?: "nothing"}. Access to files: ${hasAccess(app)}.")
                }
                "index", "rescan" -> {
                    if (!hasAccess(app)) return@withContext fail(needAccess)
                    val c = rebuildIndex(app, 60_000L)
                    val audio = loadIndex(app).count { it.type == "audio" }
                    ok("Scanned the phone: $c files found, $audio of them audio.")
                }
                "list" -> {
                    val l = loadNicks(app)
                    if (l.isEmpty()) ok("No nicknames saved yet.")
                    else ok("Saved nicknames: " + l.take(40).joinToString("; ") { "${it.nick} -> ${File(it.path).name}" })
                }
                "forget", "delete_nickname" -> {
                    val key = NicknameText.tokens(nickname.ifBlank { query }).joinToString(" ")
                    val l = loadNicks(app)
                    val removed = synchronized(lock) { l.firstOrNull { it.norm == key }?.also { l.remove(it) } }
                    if (removed == null) fail("No saved nickname like that.") else { saveNicks(app); ok("Forgot the nickname ${removed.nick}. The file itself was not touched.") }
                }
                "find", "search" -> {
                    if (!hasAccess(app)) return@withContext fail(needAccess)
                    val r = resolve(app, query.ifBlank { nickname }, 6)
                    if (r.candidates.isEmpty()) JSONObject().put("success", false).put("found", false).put("message", "No file on this phone matches that name.")
                    else { lastCandidates = r.candidates; val arr = JSONArray(); r.candidates.forEachIndexed { i, c -> arr.put(candJson(i, c)) }
                        JSONObject().put("success", true).put("found", true).put("candidates", arr).put("message", "Found ${r.candidates.size} possible file(s).") }
                }
                "set_nickname", "save_nickname", "learn", "name" -> {
                    if (nickname.isBlank()) return@withContext fail("Tell me the nickname to save.")
                    val target: Candidate = pick() ?: run {
                        if (query.isBlank() && path.isBlank()) lastPlayed else null
                    } ?: run {
                        if (!hasAccess(app)) return@withContext fail(needAccess)
                        if (query.isBlank()) return@withContext fail("Which file should '$nickname' mean? Tell me part of its name, or play it first and then name it.")
                        val r = resolve(app, query, 5, skipNicknames = true)
                        if (r.candidates.isEmpty()) return@withContext JSONObject().put("success", false).put("found", false).put("message", "No file on this phone matches '$query'.")
                        if (!r.confident) return@withContext needsChoice(r)
                        r.candidates[0]
                    }
                    val n = learn(app, nickname, target)
                    val ext = File(target.path).extension
                    JSONObject().put("success", true).put("nickname", n.nick).put("file", target.name).put("storage", n.storage)
                        .put("rename_offer", n.nick + if (ext.isNotEmpty()) ".$ext" else "")
                        .put("message", "Saved: '${n.nick}' now means ${target.name}. I remember it for good. Optional: ask the user if they also want the file renamed to ${n.nick}.${ext} (never rename without a clear yes; then call action=rename with confirm=true).")
                }
                "rename" -> {
                    val key = NicknameText.tokens(nickname.ifBlank { query }).joinToString(" ")
                    val l = loadNicks(app)
                    val n = synchronized(lock) { l.firstOrNull { it.norm == key } } ?: return@withContext fail("That nickname is not saved yet. Save it first.")
                    val f = locate(app, n) ?: return@withContext fail("I cannot find that file any more. It may have been deleted.")
                    val newName = args.optString("new_name", "").ifBlank { n.nick }
                    val proposed = safeName(newName, f.extension)
                    if (!args.optBoolean("confirm", false))
                        return@withContext JSONObject().put("success", false).put("needs_confirmation", true).put("current_name", f.name).put("proposed_name", proposed)
                            .put("message", "Nothing was renamed. Ask the user clearly: rename ${f.name} to $proposed? Only if they say yes, call again with confirm=true. The old name is remembered, so the nickname keeps working.")
                    val err = renameFile(app, n, f, newName)
                    if (err != null) fail(err) else ok("Renamed to $proposed. The old name (${f.name}) is remembered.")
                }
                else -> { // play / open
                    if (!hasAccess(app)) return@withContext fail(needAccess)
                    val q = query.ifBlank { nickname }
                    val picked = pick()
                    var viaNickname = false
                    val target: Candidate = picked ?: run {
                        if (q.isBlank()) return@withContext fail("Which song or file should I play?")
                        val r = resolve(app, q, 5)
                        if (r.candidates.isEmpty()) return@withContext JSONObject().put("success", false).put("found", false)
                            .put("message", "No file on this phone matches '$q'. You may offer to play it from YouTube instead.")
                        if (!r.confident) return@withContext needsChoice(r)
                        viaNickname = r.candidates[0].via.startsWith("nickname")
                        r.candidates[0]
                    }
                    if (!File(target.path).exists()) return@withContext fail("That file no longer exists at ${target.path}.")
                    if (!playCandidate(app, target)) return@withContext fail("I found ${target.name} but could not play it.")
                    // learn: a file chosen by the user, or a clear single match, is remembered under the words they used
                    if (!viaNickname && q.isNotBlank() && NicknameText.tokens(q).any { it.length >= 3 }) learn(app, q, target)
                    val what = if (target.type == "audio") "Playing" else "Opening"
                    ok("$what ${target.name}" + (target.nick?.let { " (your nickname: $it)" } ?: "") + ".")
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "tool failed: ${e.message}")
            fail("The nickname finder hit a problem: ${e.message?.take(100)}")
        }
    }

    fun declaration(): JSONObject = JSONObject().put("name", "nickname_finder").put(
        "description",
        "Finds and plays/opens the user's OWN files (songs, audio, videos, documents) anywhere on the phone's internal storage and SD card by a short NICKNAME, and remembers nicknames for good (they survive reinstall). " +
            "Use it when the user says 'play <name>' about a song that is on the phone, names a file ('call this song Barsat'), or asks for a saved nickname. " +
            "action: play (default; query = the nickname or part of the file name), find, set_nickname (nickname + query/path/choice; with no query it names the song that played last), list, forget, rename (ONLY after the user clearly says yes: first call without confirm to get the proposal, ask the user, then call with confirm=true), index (rescan the phone), stop, pause, resume, status. " +
            "If the result has needs_choice, read the short names to the user, ask which one, and call again with choice=<number>. If found=false, say it is not on the phone and offer YouTube. Never mention paths or technical details; report only what the tool returned."
    ).put(
        "parameters",
        JSONObject().put("type", "OBJECT").put(
            "properties",
            JSONObject()
                .put("action", JSONObject().put("type", "STRING").put("description", "play, find, set_nickname, list, forget, rename, index, stop, pause, resume or status"))
                .put("query", JSONObject().put("type", "STRING").put("description", "The nickname or words of the file name the user said, e.g. Barsat"))
                .put("nickname", JSONObject().put("type", "STRING").put("description", "The nickname to save or forget"))
                .put("choice", JSONObject().put("type", "INTEGER").put("description", "Number from a previous needs_choice list"))
                .put("path", JSONObject().put("type", "STRING").put("description", "Exact path returned by an earlier call (rarely needed)"))
                .put("new_name", JSONObject().put("type", "STRING").put("description", "New file name for rename (default: the nickname)"))
                .put("confirm", JSONObject().put("type", "BOOLEAN").put("description", "true only after the user clearly agreed to the rename"))
        )
    )
}
