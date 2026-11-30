package com.jarvis.assistant.automation.tools

import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService
import com.jarvis.assistant.automation.accessibility.LockStateTaskPolicy
import com.jarvis.assistant.data.memory.SdCardMemory
import com.jarvis.assistant.shizuku.ShizukuManager
import com.jarvis.assistant.util.Swallow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * Persistent, Differential, Self-Updating Tool Registry backed by both app-private storage
 * (`filesDir/arkitak_tool_registry.json`) and external / SD-card storage (`ARKITAK-Memory/tool_registry.json`).
 *
 * Behavior:
 * 1. Scans declared ARKITAK tools ONCE on initial run and stores full structured metadata
 *    (id, name, category, purpose, capabilities, parameters, permissions, preconditions, version, SHA-256 hash).
 * 2. Reuses unchanged tool entries directly from saved storage on normal launches without re-scanning.
 * 3. Automatically detects app updates or schema changes via appVersionCode + per-tool schemaHash,
 *    incrementally indexing ONLY newly added or modified tools and pruning removed tools.
 * 4. Verifies file integrity via SHA-256; recovers cleanly from `.prev.json`, SD card mirrors, or full rebuild
 *    if files are missing or corrupted.
 */
object PersistentToolRegistry {

    private const val TAG = "PersistentToolRegistry"
    internal const val INTERNAL_FILE = "arkitak_tool_registry.json"
    internal const val INTERNAL_PREV_FILE = "arkitak_tool_registry.prev.json"
    internal const val SD_FILE = "tool_registry.json"
    internal const val SD_PREV_FILE = "tool_registry.prev.json"
    private const val MAX_PROMPT_CHARS = 7_500

    data class LiveEnvSnapshot(
        val isDeviceLocked: Boolean,
        val isScreenInteractive: Boolean,
        val hasSavedVaultPin: Boolean,
        val accessibilityReady: Boolean,
        val shizukuReady: Boolean,
        val networkConnected: Boolean,
        val allFilesGranted: Boolean,
        val notificationListenerGranted: Boolean,
        val overlayGranted: Boolean,
        val foregroundPackage: String,
        val missingRuntimePermissions: Set<String>
    )

    data class SyncReport(
        val delta: RegistryDelta,
        val document: ToolRegistryDocument,
        val env: LiveEnvSnapshot
    )

    private val lock = Any()
    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var cachedDocument: ToolRegistryDocument? = null

    @Volatile
    private var cachedDelta: RegistryDelta? = null

    @Volatile
    private var cachedPromptText: String = ""

    private val _lastDelta = MutableStateFlow<RegistryDelta?>(null)
    val lastDelta: StateFlow<RegistryDelta?> = _lastDelta.asStateFlow()

    @Volatile
    internal var declarationSource: () -> List<JSONObject> = { ArkitakToolCatalog.allDeclarations() }

    @Volatile
    internal var envProbe: (Context) -> LiveEnvSnapshot = { ctx -> probeLiveEnvironment(ctx) }

    @Volatile
    internal var appVersionProvider: (Context) -> Pair<Long, String> = { ctx -> resolveAppVersion(ctx) }

    @Volatile
    internal var sdTargetDirsProvider: (Context) -> List<File> = { ctx ->
        SdCardMemory.allTargets(ctx).map { it.dir }
    }

    @Volatile
    internal var sdReadableDirsProvider: (Context) -> List<File> = { ctx ->
        SdCardMemory.readableDirs(ctx)
    }

    @Volatile
    internal var clockMs: () -> Long = { System.currentTimeMillis() }

    @Volatile
    internal var popupLauncher: (Context, android.content.Intent) -> Boolean = { c, i ->
        com.jarvis.assistant.util.ActivityLauncherHelper.startActivitySafely(c, i)
    }

    internal fun resetForTest() {
        synchronized(lock) {
            cachedDocument = null
            cachedDelta = null
            cachedPromptText = ""
            _lastDelta.value = null
            declarationSource = { ArkitakToolCatalog.allDeclarations() }
            envProbe = { ctx -> probeLiveEnvironment(ctx) }
            appVersionProvider = { ctx -> resolveAppVersion(ctx) }
            sdTargetDirsProvider = { ctx -> SdCardMemory.allTargets(ctx).map { it.dir } }
            sdReadableDirsProvider = { ctx -> SdCardMemory.readableDirs(ctx) }
            clockMs = { System.currentTimeMillis() }
            popupLauncher = { c, i ->
                com.jarvis.assistant.util.ActivityLauncherHelper.startActivitySafely(c, i)
            }
        }
    }

    fun initializeAsync(ctx: Context) {
        val app = ctx.applicationContext
        bgScope.launch {
            try {
                val report = syncIfNeeded(app)
                Log.i(
                    TAG,
                    "Registry ready mode=${report.delta.syncMode} total=${report.document.tools.size} " +
                        "added=${report.delta.addedIds.size} updated=${report.delta.updatedIds.size} " +
                        "removed=${report.delta.removedIds.size} reused=${report.delta.reusedIds.size} " +
                        "storage=${report.delta.storagePathsWritten}"
                )
            } catch (t: Throwable) {
                Swallow.log(TAG, t)
            }
        }
    }

    fun getCachedOrSync(ctx: Context): ToolRegistryDocument {
        cachedDocument?.let { return it }
        return syncIfNeeded(ctx).document
    }

    fun getLastDelta(): RegistryDelta? = cachedDelta

    /**
     * Loads the saved registry (internal -> `.prev.json` -> SD Card mirrors), checks SHA-256 integrity,
     * compares live declarations by `schemaHash`, reuses unchanged entries without rescanning, and updates
     * only added/modified/removed tools.
     */
    fun syncIfNeeded(ctx: Context, forceRescan: Boolean = false): SyncReport = synchronized(lock) {
        val started = clockMs()
        val app = ctx.applicationContext
        val env = envProbe(app)
        val (verCode, verName) = appVersionProvider(app)
        val versionTag = "$verName ($verCode)"

        val loaded = if (forceRescan) {
            LoadResult(null, recoveredFromBackup = false, recoveredFromCorruption = false, restoredFromSd = false)
        } else {
            loadBestSavedDocument(app)
        }

        val liveDeclarations = declarationSource()
        val liveById = LinkedHashMap<String, JSONObject>(liveDeclarations.size)
        for (decl in liveDeclarations) {
            val id = decl.optString("name").trim()
            if (id.isNotEmpty()) liveById[id] = decl
        }

        val existingDoc = loaded.document
        val existingMap = existingDoc?.tools ?: emptyMap()

        val addedIds = mutableListOf<String>()
        val updatedIds = mutableListOf<String>()
        val reusedIds = mutableListOf<String>()
        val removedIds = existingMap.keys.filter { it !in liveById.keys }

        val newMap = LinkedHashMap<String, ToolRegistryEntry>(liveById.size)
        var anyMetadataChange = forceRescan || loaded.recoveredFromCorruption || existingDoc == null || removedIds.isNotEmpty() || existingDoc.appVersionCode != verCode

        for ((id, decl) in liveById) {
            val existing = existingMap[id]
            val liveHash = ArkitakToolCatalog.computeSchemaHash(decl)
            val pre = ArkitakToolCatalog.inferPreconditions(id, decl.optString("description"))
            val perms = existing?.takeIf { it.schemaHash == liveHash }?.permissions
                ?: ArkitakToolCatalog.inferPermissions(id, decl.optString("description"))
            val (availability, availNote) = evaluateAvailability(pre, perms, env)

            if (existing != null && existing.schemaHash == liveHash) {
                reusedIds += id
                // Reuse saved schema/capabilities/parameters completely; refresh version tag/live availability only.
                val updatedAvailability = existing.availabilityStatus != availability || existing.availabilityNote != availNote
                newMap[id] = existing.copy(
                    version = if (existing.version == versionTag) existing.version else versionTag,
                    availabilityStatus = availability,
                    availabilityNote = availNote,
                    lastVerifiedAt = started
                )
                if (updatedAvailability) {
                    // Availability refresh doesn't trigger schema rescan; still persist live status snapshot.
                }
            } else {
                anyMetadataChange = true
                if (existing == null) addedIds += id else updatedIds += id
                newMap[id] = ArkitakToolCatalog.buildEntryFromDeclaration(
                    decl = decl,
                    versionTag = versionTag,
                    existing = existing,
                    availability = availability,
                    availabilityNote = availNote,
                    nowMs = started
                )
            }
        }

        val syncMode = when {
            loaded.recoveredFromCorruption -> SyncMode.RECOVERED_CORRUPTED
            existingDoc == null || forceRescan -> SyncMode.FULL_FIRST_SCAN
            addedIds.isNotEmpty() || updatedIds.isNotEmpty() || removedIds.isNotEmpty() || existingDoc.appVersionCode != verCode ->
                SyncMode.DIFFERENTIAL_UPDATE
            else -> SyncMode.REUSED_CACHE
        }

        val nextDocDraft = ToolRegistryDocument(
            schemaVersion = ToolRegistryDocument.CURRENT_SCHEMA_VERSION,
            appVersionCode = verCode,
            appVersionName = verName,
            createdAt = existingDoc?.createdAt?.takeIf { it > 0L } ?: started,
            lastSyncedAt = started,
            lastSyncMode = syncMode,
            tools = newMap
        )
        val finalDoc = nextDocDraft.copy(integritySha256 = nextDocDraft.computeIntegrityHash())

        val needPersist = anyMetadataChange ||
            loaded.restoredFromSd ||
            loaded.recoveredFromBackup ||
            !File(app.filesDir, INTERNAL_FILE).exists() ||
            hasAvailabilityDrift(existingMap, newMap)

        val writtenPaths = if (needPersist) {
            persistToInternalAndSd(app, finalDoc)
        } else {
            existingStoragePaths(app)
        }

        val elapsed = (clockMs() - started).coerceAtLeast(0L)
        val delta = RegistryDelta(
            syncMode = syncMode,
            addedIds = addedIds,
            updatedIds = updatedIds,
            removedIds = removedIds,
            reusedIds = reusedIds,
            recoveredFromBackup = loaded.recoveredFromBackup,
            recoveredFromCorruption = loaded.recoveredFromCorruption,
            restoredFromSdCard = loaded.restoredFromSd,
            storagePathsWritten = writtenPaths,
            durationMs = elapsed
        )

        cachedDocument = finalDoc
        cachedDelta = delta
        cachedPromptText = formatPromptSummary(finalDoc, delta, env)
        _lastDelta.value = delta
        SyncReport(delta = delta, document = finalDoc, env = env)
    }

    /** Refreshes live tool availability statuses against current permission/Shizuku/lock/network state without re-scanning schemas. */
    fun refreshAvailability(ctx: Context): ToolRegistryDocument = synchronized(lock) {
        val current = getCachedOrSync(ctx)
        val env = envProbe(ctx.applicationContext)
        val now = clockMs()
        val updated = LinkedHashMap<String, ToolRegistryEntry>(current.tools.size)
        var changed = false
        for ((id, entry) in current.tools) {
            val (avail, note) = evaluateAvailability(entry.preconditions, entry.permissions, env)
            if (entry.availabilityStatus != avail || entry.availabilityNote != note) changed = true
            updated[id] = entry.copy(availabilityStatus = avail, availabilityNote = note, lastVerifiedAt = now)
        }
        if (!changed) {
            cachedPromptText = formatPromptSummary(current, cachedDelta, env)
            return current
        }
        val draft = current.copy(lastSyncedAt = now, tools = updated)
        val next = draft.copy(integritySha256 = draft.computeIntegrityHash())
        persistToInternalAndSd(ctx.applicationContext, next)
        cachedDocument = next
        cachedPromptText = formatPromptSummary(next, cachedDelta, env)
        return next
    }

    fun getTool(ctx: Context, toolId: String): ToolRegistryEntry? {
        val doc = getCachedOrSync(ctx)
        return doc.tools[toolId.trim()] ?: doc.tools.values.firstOrNull { it.name.equals(toolId.trim(), ignoreCase = true) }
    }

    fun findToolsMatching(ctx: Context, query: String, limit: Int = 12): List<ToolRegistryEntry> {
        val doc = getCachedOrSync(ctx)
        val tokens = query.lowercase(Locale.ROOT)
            .split(Regex("[^\\p{L}\\p{N}_]+"))
            .filter { it.length >= 2 }
        if (tokens.isEmpty()) return doc.tools.values.take(limit)
        return doc.tools.values
            .map { entry ->
                var score = 0
                val n = entry.name.lowercase(Locale.ROOT)
                val c = entry.category.lowercase(Locale.ROOT)
                val p = entry.purpose.lowercase(Locale.ROOT)
                val caps = entry.capabilities.joinToString(" ").lowercase(Locale.ROOT)
                for (tok in tokens) {
                    if (n == tok) score += 20
                    else if (n.contains(tok)) score += 10
                    if (c.contains(tok)) score += 6
                    if (caps.contains(tok)) score += 5
                    if (p.contains(tok)) score += 2
                }
                entry to score
            }
            .filter { it.second > 0 }
            .sortedByDescending { it.second }
            .take(limit)
            .map { it.first }
    }

    fun promptSection(ctx: Context?): String {
        if (ctx == null) return ""
        return try {
            val cached = cachedPromptText
            if (cached.isNotBlank() && cachedDocument != null) {
                val doc = cachedDocument!!
                val env = envProbe(ctx.applicationContext)
                formatPromptSummary(doc, cachedDelta, env)
            } else {
                val report = syncIfNeeded(ctx.applicationContext)
                formatPromptSummary(report.document, report.delta, report.env)
            }
        } catch (t: Throwable) {
            Swallow.log(TAG, t)
            ""
        }
    }

    /** Handles `tool_registry` tool invocations from Gemini Live / Telegram / UI checks. */
    fun handleToolCommand(ctx: Context, args: JSONObject): JSONObject {
        val action = args.optString("action", "status").trim().lowercase(Locale.ROOT)
        return when (action) {
            "sync_now" -> {
                val report = syncIfNeeded(ctx, forceRescan = false)
                buildStatusJson(report.document, report.delta, report.env, "Registry synced (${report.delta.syncMode}).")
            }
            "force_rescan" -> {
                val report = syncIfNeeded(ctx, forceRescan = true)
                buildStatusJson(report.document, report.delta, report.env, "Full registry rescan completed.")
            }
            "inspect" -> {
                val targetName = args.optString("tool_name", args.optString("query", "")).trim()
                val entry = if (targetName.isNotEmpty()) getTool(ctx, targetName) else null
                if (entry == null) {
                    JSONObject().put("success", false).put("message", "Tool '$targetName' not found in registry.")
                } else {
                    JSONObject().apply {
                        put("success", true)
                        put("tool", entry.toJson())
                        put("message", "${entry.name}: ${entry.availabilityStatus} | ${entry.howToExecute.invocationFormat}")
                    }
                }
            }
            "find_for_goal" -> {
                val query = args.optString("query", "").trim()
                val matches = findToolsMatching(ctx, query, limit = 10)
                JSONObject().apply {
                    put("success", true)
                    put("query", query)
                    put("matchCount", matches.size)
                    put("tools", JSONArray().apply { matches.forEach { put(it.toJson()) } })
                    put("message", if (matches.isEmpty()) "No tools matched '$query'." else "Matched ${matches.size} tools: ${matches.joinToString { it.name }}")
                }
            }
            "show_popup", "open_popup", "popup" -> {
                val doc = refreshAvailability(ctx)
                val cat = args.optString("category", "").trim()
                val q = args.optString("query", "").trim()
                val statusFilter = args.optString("status", "").trim().lowercase(Locale.ROOT)
                val filteredCount = doc.tools.values.count { e ->
                    val statusOk = when (statusFilter) {
                        "ready", "available" -> e.availabilityStatus == ToolAvailability.AVAILABLE
                        "gated", "needs_action", "unavailable" -> e.availabilityStatus != ToolAvailability.AVAILABLE
                        else -> true
                    }
                    val catOk = cat.isEmpty() || e.category.equals(cat, ignoreCase = true)
                    val qOk = q.isEmpty() ||
                        e.name.contains(q, true) ||
                        e.category.contains(q, true) ||
                        e.purpose.contains(q, true)
                    statusOk && catOk && qOk
                }
                val readyCount = doc.tools.values.count { it.availabilityStatus == ToolAvailability.AVAILABLE }
                val launchIntent = com.jarvis.assistant.ui.tools.ToolsRegistryPopupActivity.createIntent(
                    context = ctx,
                    category = cat,
                    query = q,
                    statusFilter = statusFilter
                )
                val launched = try {
                    popupLauncher(ctx, launchIntent)
                } catch (e: Exception) {
                    Log.w(TAG, "show_popup failed: ${e.message}")
                    false
                }
                JSONObject().apply {
                    put("success", launched)
                    put("popupShown", launched)
                    put("totalTools", doc.tools.size)
                    put("availableNowCount", readyCount)
                    put("gatedCount", doc.tools.size - readyCount)
                    put("filteredCount", filteredCount)
                    put(
                        "message",
                        if (launched) {
                            "Opened ARKITAK Tools Registry popup window showing $filteredCount of ${doc.tools.size} indexed tools ($readyCount ready now)."
                        } else {
                            "Could not open the tools popup window on screen. Tell the user honestly that the popup failed to launch."
                        }
                    )
                }
            }
            "list" -> {
                val doc = refreshAvailability(ctx)
                val cat = args.optString("category", "").trim().lowercase(Locale.ROOT)
                val q = args.optString("query", "").trim().lowercase(Locale.ROOT)
                val filtered = doc.tools.values.filter { e ->
                    (cat.isEmpty() || e.category.equals(cat, ignoreCase = true)) &&
                        (q.isEmpty() || e.name.contains(q, true) || e.purpose.contains(q, true))
                }
                JSONObject().apply {
                    put("success", true)
                    put("popupShown", false)
                    put("total", filtered.size)
                    put("categories", JSONArray(doc.tools.values.map { it.category }.distinct().sorted()))
                    put("tools", JSONArray().apply {
                        filtered.forEach { e ->
                            put(JSONObject().apply {
                                put("id", e.id)
                                put("category", e.category)
                                put("availability", e.availabilityStatus.name)
                                put("invocation", e.howToExecute.invocationFormat)
                            })
                        }
                    })
                    put("message", "Listed ${filtered.size} tools in data only (no popup shown — call action='show_popup' if the user wants a visible popup).")
                }
            }
            else -> {
                val report = syncIfNeeded(ctx, forceRescan = false)
                buildStatusJson(report.document, report.delta, report.env, "Persistent tool registry status ready.")
            }
        }
    }

    private fun buildStatusJson(
        doc: ToolRegistryDocument,
        delta: RegistryDelta,
        env: LiveEnvSnapshot,
        message: String
    ): JSONObject {
        val availableCount = doc.tools.values.count { it.availabilityStatus == ToolAvailability.AVAILABLE }
        val byStatus = doc.tools.values.groupingBy { it.availabilityStatus.name }.eachCount()
        val byCategory = doc.tools.values.groupingBy { it.category }.eachCount()
        return JSONObject().apply {
            put("success", true)
            put("message", message)
            put("appVersion", "${doc.appVersionName} (${doc.appVersionCode})")
            put("totalTools", doc.tools.size)
            put("availableNowCount", availableCount)
            put("delta", delta.toJson())
            put("availabilityBreakdown", JSONObject(byStatus))
            put("categoryBreakdown", JSONObject(byCategory))
            put("integritySha256", doc.integritySha256)
            put("liveEnvironment", JSONObject().apply {
                put("locked", env.isDeviceLocked)
                put("accessibilityReady", env.accessibilityReady)
                put("shizukuReady", env.shizukuReady)
                put("networkConnected", env.networkConnected)
                put("hasSavedVaultPin", env.hasSavedVaultPin)
            })
        }
    }

    private data class LoadResult(
        val document: ToolRegistryDocument?,
        val recoveredFromBackup: Boolean,
        val recoveredFromCorruption: Boolean,
        val restoredFromSd: Boolean
    )

    private fun loadBestSavedDocument(ctx: Context): LoadResult {
        val candidates = ArrayList<Triple<File, Boolean, Boolean>>() // file, isBackup, isSd
        candidates += Triple(File(ctx.filesDir, INTERNAL_FILE), false, false)
        candidates += Triple(File(ctx.filesDir, INTERNAL_PREV_FILE), true, false)
        for (dir in sdReadableDirsProvider(ctx)) {
            candidates += Triple(File(dir, SD_FILE), false, true)
            candidates += Triple(File(dir, SD_PREV_FILE), true, true)
        }

        var sawCorruptFile = false
        for ((file, isBackup, isSd) in candidates) {
            if (!file.exists() || file.length() <= 2L) continue
            val text = try { file.readText(Charsets.UTF_8) } catch (_: Exception) { sawCorruptFile = true; continue }
            val parsed = ToolRegistryDocument.fromJsonStrict(text)
            if (parsed != null && parsed.tools.isNotEmpty()) {
                return LoadResult(
                    document = parsed,
                    recoveredFromBackup = isBackup,
                    recoveredFromCorruption = sawCorruptFile,
                    restoredFromSd = isSd
                )
            } else {
                sawCorruptFile = true
            }
        }
        return LoadResult(null, recoveredFromBackup = false, recoveredFromCorruption = sawCorruptFile, restoredFromSd = false)
    }

    private fun persistToInternalAndSd(ctx: Context, doc: ToolRegistryDocument): List<String> {
        val text = doc.toJson().toString(1)
        val written = mutableListOf<String>()
        // 1. Internal storage (atomic + backup rotation)
        try {
            val dir = ctx.filesDir
            val current = File(dir, INTERNAL_FILE)
            if (current.exists() && current.length() > 2L) {
                current.copyTo(File(dir, INTERNAL_PREV_FILE), overwrite = true)
            }
            writeAtomicText(dir, INTERNAL_FILE, text)
            written += current.absolutePath
        } catch (e: Exception) {
            Log.w(TAG, "Internal write failed: ${e.message}")
        }
        // 2. SD card / Shared ARKITAK-Memory mirror
        for (dir in sdTargetDirsProvider(ctx)) {
            try {
                if (!dir.isDirectory && !dir.mkdirs()) continue
                val file = File(dir, SD_FILE)
                SdCardMemory.rotate(dir, file)
                if (file.exists() && file.length() > 2L) {
                    file.copyTo(File(dir, SD_PREV_FILE), overwrite = true)
                }
                SdCardMemory.writeAtomic(dir, SD_FILE, text)
                written += file.absolutePath
            } catch (e: Exception) {
                Log.w(TAG, "SD/External write failed for ${dir.absolutePath}: ${e.message}")
            }
        }
        return written
    }

    private fun existingStoragePaths(ctx: Context): List<String> = buildList {
        val internal = File(ctx.filesDir, INTERNAL_FILE)
        if (internal.exists()) add(internal.absolutePath)
        sdReadableDirsProvider(ctx).forEach { dir ->
            val f = File(dir, SD_FILE)
            if (f.exists()) add(f.absolutePath)
        }
    }

    private fun writeAtomicText(dir: File, name: String, content: String) {
        if (!dir.exists()) dir.mkdirs()
        val dest = File(dir, name)
        val tmp = File(dir, "$name.tmp")
        tmp.writeText(content, Charsets.UTF_8)
        if (!tmp.renameTo(dest)) {
            dest.writeText(content, Charsets.UTF_8)
            tmp.delete()
        }
    }

    private fun hasAvailabilityDrift(
        oldMap: Map<String, ToolRegistryEntry>,
        newMap: Map<String, ToolRegistryEntry>
    ): Boolean {
        if (oldMap.size != newMap.size) return true
        for ((k, v) in newMap) {
            val prev = oldMap[k] ?: return true
            if (prev.availabilityStatus != v.availabilityStatus || prev.version != v.version) return true
        }
        return false
    }

    internal fun evaluateAvailability(
        pre: ToolPreconditions,
        permissions: List<String>,
        env: LiveEnvSnapshot
    ): Pair<ToolAvailability, String> {
        val missingRuntime = permissions.filter { perm ->
            when (perm) {
                "BIND_ACCESSIBILITY_SERVICE" -> !env.accessibilityReady && pre.fallbackToolId == null
                "SHIZUKU_UID_2000" -> !env.shizukuReady
                "MANAGE_EXTERNAL_STORAGE" -> !env.allFilesGranted
                "BIND_NOTIFICATION_LISTENER_SERVICE" -> !env.notificationListenerGranted
                "SYSTEM_ALERT_WINDOW" -> !env.overlayGranted
                else -> perm in env.missingRuntimePermissions
            }
        }
        return when {
            pre.requiresShizuku && !env.shizukuReady ->
                ToolAvailability.NEEDS_SHIZUKU to "Requires Shizuku server connected"
            pre.requiresAccessibility && !env.accessibilityReady && !env.shizukuReady ->
                ToolAvailability.NEEDS_ACCESSIBILITY to "Requires Accessibility Service (or Shizuku fallback)"
            missingRuntime.isNotEmpty() ->
                ToolAvailability.NEEDS_PERMISSION to "Missing permission: ${missingRuntime.joinToString()}"
            pre.requiresUnlockedScreen && env.isDeviceLocked ->
                ToolAvailability.LOCKED_PREREQ to if (env.hasSavedVaultPin) "Phone locked (auto-resolvable via unlock_phone)" else "Phone locked (ask user or open Vault)"
            pre.requiresNetwork && !env.networkConnected ->
                ToolAvailability.NEEDS_NETWORK to "Requires active internet connection"
            else -> ToolAvailability.AVAILABLE to "Ready"
        }
    }

    private fun formatPromptSummary(
        doc: ToolRegistryDocument,
        delta: RegistryDelta?,
        env: LiveEnvSnapshot
    ): String {
        val ready = doc.tools.values.count { it.availabilityStatus == ToolAvailability.AVAILABLE }
        val deltaNote = if (delta != null && (delta.addedIds.isNotEmpty() || delta.updatedIds.isNotEmpty())) {
            " | Updated delta: +${delta.addedIds.size} added (${delta.addedIds.take(4).joinToString()}), ${delta.updatedIds.size} modified, ${delta.reusedIds.size} cached"
        } else ""
        val sb = StringBuilder()
        sb.append("[PERSISTENT TOOL REGISTRY & AUTONOMOUS DECISION CORE]\n")
        sb.append("- Live Device Context: ")
            .append("Screen=").append(if (env.isDeviceLocked) "LOCKED" else "UNLOCKED")
            .append(", VaultPIN=").append(if (env.hasSavedVaultPin) "SAVED" else "NONE")
            .append(", Accessibility=").append(if (env.accessibilityReady) "ON" else "OFF")
            .append(", Shizuku=").append(if (env.shizukuReady) "CONNECTED" else "DISCONNECTED")
            .append(", Network=").append(if (env.networkConnected) "ONLINE" else "OFFLINE")
            .append(", Overlay=").append(if (env.overlayGranted) "ON" else "OFF")
            .append(", Foreground=${env.foregroundPackage.ifBlank { "unknown" }}\n")
        sb.append("- Registry Status: ${doc.tools.size} tools indexed ($ready ready right now, sync=${delta?.syncMode ?: doc.lastSyncMode}$deltaNote).\n")
        sb.append("- AUTONOMOUS PLAN-FIRST MANDATE (FULL TOOL CONTROL ACROSS ALL CHANNELS):\n")
        sb.append("  1. You hold complete autonomous authority over EVERY indexed tool below (in voice, typed chat, app-blocker chat, and text actions). Before acting on ANY non-trivial request, pause briefly to consult the Saved Tool Registry + Live Device Context and form a dependency-ordered execution plan (call `plan_autonomous_task` or `plan_and_execute` / `execute_tool_batch` when helpful).\n")
        sb.append("  2. Chain tools dynamically by preconditions: e.g., if Screen=LOCKED and target needs UI/app (`open_app`, `click_ui_element`, etc.), run `unlock_phone` FIRST; if Accessibility=OFF and Shizuku=CONNECTED, grant silently via `shizuku(grant_all)` or use `shizuku_automation` fallback; if Network=OFF and task needs web, enable Wi-Fi/data first; if memory/settings/files/monitoring are needed, inspect or update them directly yourself.\n")
        sb.append("  3. Execute cleanly in order, inspect real returned JSON (`success`, `verified`, `locked`, `popupShown`, `requires_confirmation`), adapt/replan immediately on failure, and verify the real outcome honestly.\n")
        sb.append("  4. TOOLS POPUP MANDATE: When the user asks to view/see your tools list in a popup or window, ALWAYS call `tool_registry(action=\"show_popup\")` — NEVER call `list`/`status` and pretend a popup is open! Only confirm the popup opened if `" + "\"popupShown\": true" + "` is returned.\n")

        val grouped = doc.tools.values.groupBy { it.category }.toSortedMap()
        sb.append("- Indexed Capabilities by Category:\n")
        for ((cat, entries) in grouped) {
            val line = "- $cat (${entries.size}): " + entries.joinToString(", ") { e ->
                val flag = when (e.availabilityStatus) {
                    ToolAvailability.AVAILABLE -> ""
                    ToolAvailability.LOCKED_PREREQ -> "[unlock]"
                    ToolAvailability.NEEDS_SHIZUKU -> "[shizuku]"
                    ToolAvailability.NEEDS_ACCESSIBILITY -> "[a11y]"
                    ToolAvailability.NEEDS_PERMISSION -> "[perm]"
                    ToolAvailability.NEEDS_NETWORK -> "[net]"
                    else -> "[off]"
                }
                "${e.name}$flag"
            } + "\n"
            if (sb.length + line.length > MAX_PROMPT_CHARS) break
            sb.append(line)
        }
        return sb.toString().trimEnd()
    }

    private fun resolveAppVersion(ctx: Context): Pair<Long, String> = try {
        val pm = ctx.packageManager
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(ctx.packageName, PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(ctx.packageName, 0)
        }
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()
        code to (info.versionName ?: "1.0")
    } catch (_: Exception) {
        1L to "1.0"
    }

    private fun probeLiveEnvironment(ctx: Context): LiveEnvSnapshot {
        val lockSnap = LockStateTaskPolicy.inspect(ctx)
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val interactive = try { pm?.isInteractive ?: true } catch (_: Exception) { true }
        val shizuku = try { ShizukuManager.state(ctx) == ShizukuManager.State.READY } catch (_: Throwable) { false }
        val netOk = try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val net = cm?.activeNetwork
            val caps = if (net != null) cm.getNetworkCapabilities(net) else null
            caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        } catch (_: Exception) { false }
        val allFiles = SdCardMemory.allFilesGranted(ctx)
        val notifOk = try {
            val enabled = Settings.Secure.getString(ctx.contentResolver, "enabled_notification_listeners").orEmpty()
            enabled.contains(ctx.packageName)
        } catch (_: Exception) { false }
        val overlayOk = try { Settings.canDrawOverlays(ctx) } catch (_: Exception) { false }
        val fgPkg = try { JarvisAccessibilityService.instance?.getActiveRootNode()?.packageName?.toString().orEmpty() } catch (_: Exception) { "" }

        val runtimePermsToCheck = listOf(
            "CAMERA" to android.Manifest.permission.CAMERA,
            "RECORD_AUDIO" to android.Manifest.permission.RECORD_AUDIO,
            "ACCESS_FINE_LOCATION" to android.Manifest.permission.ACCESS_FINE_LOCATION,
            "SEND_SMS" to android.Manifest.permission.SEND_SMS,
            "READ_SMS" to android.Manifest.permission.READ_SMS,
            "CALL_PHONE" to android.Manifest.permission.CALL_PHONE,
            "READ_CALL_LOG" to android.Manifest.permission.READ_CALL_LOG,
            "READ_CONTACTS" to android.Manifest.permission.READ_CONTACTS
        )
        val missingRuntime = runtimePermsToCheck.mapNotNull { (shortName, androidPerm) ->
            val granted = try {
                ctx.checkSelfPermission(androidPerm) == PackageManager.PERMISSION_GRANTED
            } catch (_: Exception) { false }
            if (!granted) shortName else null
        }.toSet()

        return LiveEnvSnapshot(
            isDeviceLocked = lockSnap.isLocked,
            isScreenInteractive = interactive,
            hasSavedVaultPin = lockSnap.hasSavedPhonePin,
            accessibilityReady = lockSnap.accessibilityReady,
            shizukuReady = shizuku,
            networkConnected = netOk,
            allFilesGranted = allFiles,
            notificationListenerGranted = notifOk,
            overlayGranted = overlayOk,
            foregroundPackage = fgPkg,
            missingRuntimePermissions = missingRuntime
        )
    }
}
