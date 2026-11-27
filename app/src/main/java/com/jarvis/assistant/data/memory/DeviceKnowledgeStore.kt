package com.jarvis.assistant.data.memory

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.SystemClock
import android.util.Log
import com.jarvis.assistant.util.DeviceProfile
import com.jarvis.assistant.util.RootShell
import com.jarvis.assistant.util.Swallow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap

/**
 * Structured, persistent device & application knowledge store.
 *
 * Design:
 * - Performs a deep, scoped-storage-compliant scan ONCE on first install/setup (hardware, OS,
 *   storage layout, capabilities, and installed apps).
 * - Persists structured JSON both internally (`filesDir/device_knowledge.json`) and inside
 *   `ARKITAK-Memory` via [SdCardMemory] so it survives app close, reboot, update, and reinstall.
 * - On subsequent app starts, reboots, updates, or package events, performs ONLY incremental
 *   delta synchronization (added / updated / removed packages and live storage headroom),
 *   never repeating an unnecessary full-device re-scan.
 */
object DeviceKnowledgeStore {

    private const val TAG = "DeviceKnowledgeStore"
    private const val SCHEMA_VERSION = 1
    private const val FILE_NAME = "device_knowledge.json"
    private const val PREV_FILE_NAME = "device_knowledge.prev.json"
    private const val MAX_PROMPT_CHARS = 2_800

    private val lock = Any()
    private val cacheByAppDir = ConcurrentHashMap<String, StoreState>()

    private val NOTABLE_SYSTEM = setOf(
        "com.android.vending", "com.google.android.gms", "com.android.chrome",
        "com.google.android.googlequicksearchbox", "com.android.settings",
        "com.google.android.apps.maps", "com.google.android.youtube", "com.google.android.apps.photos",
        "com.google.android.inputmethod.latin", "com.google.android.dialer", "com.google.android.contacts",
        "com.google.android.apps.messaging", "com.android.camera", "com.google.android.webview"
    )

    data class HardwareInfo(
        val manufacturer: String = Build.MANUFACTURER.orEmpty(),
        val model: String = Build.MODEL.orEmpty(),
        val device: String = Build.DEVICE.orEmpty(),
        val brand: String = Build.BRAND.orEmpty(),
        val hardware: String = Build.HARDWARE.orEmpty(),
        val soc: String = "",
        val abis: List<String> = emptyList(),
        val androidVersion: String = Build.VERSION.RELEASE.orEmpty(),
        val sdkInt: Int = Build.VERSION.SDK_INT,
        val securityPatch: String = "",
        val buildIncremental: String = Build.VERSION.INCREMENTAL.orEmpty(),
        val screenWidthPx: Int = 0,
        val screenHeightPx: Int = 0,
        val densityDpi: Int = 0,
        val refreshRateHz: Int = 60,
        val sensorCount: Int = 0,
        val totalRamBytes: Long = 0L,
        val totalDataStorageBytes: Long = 0L,
        val capabilities: List<String> = emptyList(),
        val isRooted: Boolean = false,
        val localeTag: String = "",
        val timeZoneId: String = "",
        val webViewSummary: String = ""
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("manufacturer", manufacturer)
            put("model", model)
            put("device", device)
            put("brand", brand)
            put("hardware", hardware)
            put("soc", soc)
            put("abis", JSONArray(abis))
            put("androidVersion", androidVersion)
            put("sdkInt", sdkInt)
            put("securityPatch", securityPatch)
            put("buildIncremental", buildIncremental)
            put("screenWidthPx", screenWidthPx)
            put("screenHeightPx", screenHeightPx)
            put("densityDpi", densityDpi)
            put("refreshRateHz", refreshRateHz)
            put("sensorCount", sensorCount)
            put("totalRamBytes", totalRamBytes)
            put("totalDataStorageBytes", totalDataStorageBytes)
            put("capabilities", JSONArray(capabilities))
            put("isRooted", isRooted)
            put("localeTag", localeTag)
            put("timeZoneId", timeZoneId)
            put("webViewSummary", webViewSummary)
        }

        companion object {
            fun fromJson(o: JSONObject?): HardwareInfo {
                if (o == null) return HardwareInfo()
                return HardwareInfo(
                    manufacturer = o.optString("manufacturer", Build.MANUFACTURER.orEmpty()),
                    model = o.optString("model", Build.MODEL.orEmpty()),
                    device = o.optString("device", Build.DEVICE.orEmpty()),
                    brand = o.optString("brand", Build.BRAND.orEmpty()),
                    hardware = o.optString("hardware", Build.HARDWARE.orEmpty()),
                    soc = o.optString("soc"),
                    abis = jsonArrayToStringList(o.optJSONArray("abis")),
                    androidVersion = o.optString("androidVersion", Build.VERSION.RELEASE.orEmpty()),
                    sdkInt = o.optInt("sdkInt", Build.VERSION.SDK_INT),
                    securityPatch = o.optString("securityPatch"),
                    buildIncremental = o.optString("buildIncremental"),
                    screenWidthPx = o.optInt("screenWidthPx"),
                    screenHeightPx = o.optInt("screenHeightPx"),
                    densityDpi = o.optInt("densityDpi"),
                    refreshRateHz = o.optInt("refreshRateHz", 60),
                    sensorCount = o.optInt("sensorCount"),
                    totalRamBytes = o.optLong("totalRamBytes"),
                    totalDataStorageBytes = o.optLong("totalDataStorageBytes"),
                    capabilities = jsonArrayToStringList(o.optJSONArray("capabilities")),
                    isRooted = o.optBoolean("isRooted"),
                    localeTag = o.optString("localeTag"),
                    timeZoneId = o.optString("timeZoneId"),
                    webViewSummary = o.optString("webViewSummary")
                )
            }
        }
    }

    data class StorageSnapshot(
        val availableDataBytes: Long = 0L,
        val totalDataBytes: Long = 0L,
        val externalAvailableBytes: Long = 0L,
        val externalTotalBytes: Long = 0L,
        val updatedAt: Long = 0L
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("availableDataBytes", availableDataBytes)
            put("totalDataBytes", totalDataBytes)
            put("externalAvailableBytes", externalAvailableBytes)
            put("externalTotalBytes", externalTotalBytes)
            put("updatedAt", updatedAt)
        }

        companion object {
            fun fromJson(o: JSONObject?): StorageSnapshot {
                if (o == null) return StorageSnapshot()
                return StorageSnapshot(
                    availableDataBytes = o.optLong("availableDataBytes"),
                    totalDataBytes = o.optLong("totalDataBytes"),
                    externalAvailableBytes = o.optLong("externalAvailableBytes"),
                    externalTotalBytes = o.optLong("externalTotalBytes"),
                    updatedAt = o.optLong("updatedAt")
                )
            }
        }
    }

    data class AppEntry(
        val packageName: String,
        val appName: String,
        val versionName: String,
        val versionCode: Long,
        val firstInstallTime: Long,
        val lastUpdateTime: Long,
        val isSystem: Boolean,
        val isNotableSystem: Boolean,
        val isEnabled: Boolean,
        val category: String,
        val lastVerifiedAt: Long
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("packageName", packageName)
            put("appName", appName)
            put("versionName", versionName)
            put("versionCode", versionCode)
            put("firstInstallTime", firstInstallTime)
            put("lastUpdateTime", lastUpdateTime)
            put("isSystem", isSystem)
            put("isNotableSystem", isNotableSystem)
            put("isEnabled", isEnabled)
            put("category", category)
            put("lastVerifiedAt", lastVerifiedAt)
        }

        companion object {
            fun fromJson(o: JSONObject): AppEntry = AppEntry(
                packageName = o.optString("packageName"),
                appName = o.optString("appName"),
                versionName = o.optString("versionName", "?"),
                versionCode = o.optLong("versionCode"),
                firstInstallTime = o.optLong("firstInstallTime"),
                lastUpdateTime = o.optLong("lastUpdateTime"),
                isSystem = o.optBoolean("isSystem"),
                isNotableSystem = o.optBoolean("isNotableSystem"),
                isEnabled = o.optBoolean("isEnabled", true),
                category = o.optString("category", "other"),
                lastVerifiedAt = o.optLong("lastVerifiedAt")
            )
        }
    }

    data class DeltaResult(
        val added: Int = 0,
        val updated: Int = 0,
        val removed: Int = 0,
        val fullScanRan: Boolean = false
    ) {
        val totalChanged: Int get() = added + updated + removed
    }

    data class StoreState(
        val schemaVersion: Int = SCHEMA_VERSION,
        val scanCompleted: Boolean = false,
        val initialScanAt: Long = 0L,
        val lastDeltaSyncAt: Long = 0L,
        val osFingerprint: String = "",
        val fullScanCount: Int = 0,
        val deltaUpdateCount: Int = 0,
        val hardware: HardwareInfo = HardwareInfo(),
        val liveStorage: StorageSnapshot = StorageSnapshot(),
        val apps: LinkedHashMap<String, AppEntry> = LinkedHashMap()
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("schemaVersion", schemaVersion)
            put("scanCompleted", scanCompleted)
            put("initialScanAt", initialScanAt)
            put("lastDeltaSyncAt", lastDeltaSyncAt)
            put("osFingerprint", osFingerprint)
            put("fullScanCount", fullScanCount)
            put("deltaUpdateCount", deltaUpdateCount)
            put("hardware", hardware.toJson())
            put("liveStorage", liveStorage.toJson())
            val appsArr = JSONArray()
            apps.values.sortedBy { it.appName.lowercase(Locale.ROOT) }.forEach { appsArr.put(it.toJson()) }
            put("apps", appsArr)
        }

        companion object {
            fun fromJson(o: JSONObject): StoreState {
                val map = LinkedHashMap<String, AppEntry>()
                val arr = o.optJSONArray("apps")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        val entry = AppEntry.fromJson(item)
                        if (entry.packageName.isNotBlank()) {
                            map[entry.packageName] = entry
                        }
                    }
                }
                return StoreState(
                    schemaVersion = o.optInt("schemaVersion", SCHEMA_VERSION),
                    scanCompleted = o.optBoolean("scanCompleted", false),
                    initialScanAt = o.optLong("initialScanAt", 0L),
                    lastDeltaSyncAt = o.optLong("lastDeltaSyncAt", 0L),
                    osFingerprint = o.optString("osFingerprint"),
                    fullScanCount = o.optInt("fullScanCount", 0),
                    deltaUpdateCount = o.optInt("deltaUpdateCount", 0),
                    hardware = HardwareInfo.fromJson(o.optJSONObject("hardware")),
                    liveStorage = StorageSnapshot.fromJson(o.optJSONObject("liveStorage")),
                    apps = map
                )
            }
        }
    }

    private fun jsonArrayToStringList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val s = arr.optString(i)
            if (s.isNotBlank()) out.add(s)
        }
        return out
    }

    private fun appKey(ctx: Context): String = ctx.applicationContext.filesDir.absolutePath

    private fun localFile(ctx: Context): File = File(ctx.applicationContext.filesDir, FILE_NAME)

    private fun osBuildSignature(): String = "${Build.VERSION.INCREMENTAL}:${Build.VERSION.SDK_INT}:${Build.FINGERPRINT}"

    fun hasCompletedInitialScan(ctx: Context): Boolean {
        val app = ctx.applicationContext
        cacheByAppDir[appKey(app)]?.let { cached ->
            return cached.scanCompleted && cached.apps.isNotEmpty()
        }
        return synchronized(lock) {
            val state = loadOrRestoreLocked(app)
            state != null && state.scanCompleted && state.apps.isNotEmpty()
        }
    }

    fun getSnapshot(ctx: Context): StoreState? = synchronized(lock) {
        loadOrRestoreLocked(ctx.applicationContext)
    }

    fun installedAppCount(ctx: Context): Int = synchronized(lock) {
        loadOrRestoreLocked(ctx.applicationContext)?.apps?.size ?: 0
    }

    /**
     * Initializes the structured device database cleanly:
     * - Loads saved store (or restores from SD card / `ARKITAK-Memory` after reinstall)
     * - Runs the full deep scan ONCE if no saved store exists
     * - Otherwise performs ONLY lightweight incremental delta sync (new/updated/removed apps + storage stats).
     */
    fun ensureInitialized(ctx: Context): DeltaResult {
        val app = ctx.applicationContext
        synchronized(lock) {
            val existing = loadOrRestoreLocked(app)
            if (existing == null || !existing.scanCompleted || existing.apps.isEmpty()) {
                performFullScanLocked(app, ArrayList())
                return DeltaResult(fullScanRan = true)
            }
            return reconcileDeltasLocked(app, existing)
        }
    }

    /** Restores `device_knowledge.json` from `ARKITAK-Memory` if missing locally. Returns true if restored. */
    fun tryRestoreFromSd(ctx: Context): Boolean {
        val app = ctx.applicationContext
        synchronized(lock) {
            val local = localFile(app)
            if (local.exists() && local.length() > 16) {
                if (!cacheByAppDir.containsKey(appKey(app))) {
                    readJsonFile(local)?.let { cacheByAppDir[appKey(app)] = it }
                }
                return false
            }
            val restored = findNewestSdCopy(app)?.let { readJsonFile(it) } ?: return false
            if (!restored.scanCompleted || restored.apps.isEmpty()) return false
            cacheByAppDir[appKey(app)] = restored
            writeLocalLocked(app, restored)
            Log.i(TAG, "Restored structured device knowledge (${restored.apps.size} apps) from SD card")
            return true
        }
    }

    /** Syncs the structured store to all eligible `ARKITAK-Memory` locations. */
    fun mirrorToSd(ctx: Context): String? {
        val app = ctx.applicationContext
        val state = synchronized(lock) { loadOrRestoreLocked(app) } ?: return "No device scan to copy yet."
        return writeSdLocked(app, state)
    }

    /**
     * Runs a deep first-time scan (or explicit repair rescan) and writes both local & SD-card databases.
     */
    fun performFullScan(ctx: Context, report: MutableList<DeviceProfile.ScanStep> = ArrayList()): StoreState {
        val app = ctx.applicationContext
        synchronized(lock) {
            return performFullScanLocked(app, report)
        }
    }

    /**
     * Handles an Android package broadcast incrementally for a single package.
     * Zero full re-scans of unchanged apps occur.
     */
    fun onPackageChanged(ctx: Context, packageName: String, action: String?): Boolean {
        val pkg = packageName.trim()
        if (pkg.isEmpty()) return false
        val app = ctx.applicationContext
        synchronized(lock) {
            val state = loadOrRestoreLocked(app) ?: run {
                performFullScanLocked(app, ArrayList())
                return true
            }
            if (!state.scanCompleted || state.apps.isEmpty()) {
                performFullScanLocked(app, ArrayList())
                return true
            }

            val updatedApps = LinkedHashMap(state.apps)
            val now = System.currentTimeMillis()
            var changed = false

            if (action == Intent.ACTION_PACKAGE_REMOVED) {
                // On ACTION_PACKAGE_REMOVED, verify PackageManager truly no longer has the package
                // (avoids dropping during an in-place replacement before ACTION_PACKAGE_REPLACED arrives).
                val stillExists = getPackageInfoSafe(app.packageManager, pkg) != null
                if (!stillExists && updatedApps.remove(pkg) != null) {
                    changed = true
                }
            } else {
                val pInfo = getPackageInfoSafe(app.packageManager, pkg)
                if (pInfo != null) {
                    val existing = updatedApps[pkg]
                    val fresh = toAppEntry(app.packageManager, pInfo, now)
                    if (fresh != null && (existing == null || entryChanged(existing, fresh))) {
                        updatedApps[pkg] = fresh
                        changed = true
                    }
                } else if (updatedApps.remove(pkg) != null) {
                    changed = true
                }
            }

            if (!changed) return false

            val next = state.copy(
                lastDeltaSyncAt = now,
                deltaUpdateCount = state.deltaUpdateCount + 1,
                liveStorage = captureStorageSnapshot(app),
                apps = updatedApps
            )
            persistLocked(app, next)
            Log.i(TAG, "Incremental package sync ($action): $pkg (delta #${next.deltaUpdateCount}, total apps=${next.apps.size})")
            return true
        }
    }

    /**
     * Compares installed packages against stored database and updates ONLY added / changed / removed entries.
     */
    fun reconcileDeltas(ctx: Context): DeltaResult {
        val app = ctx.applicationContext
        synchronized(lock) {
            val existing = loadOrRestoreLocked(app)
            if (existing == null || !existing.scanCompleted || existing.apps.isEmpty()) {
                performFullScanLocked(app, ArrayList())
                return DeltaResult(fullScanRan = true)
            }
            return reconcileDeltasLocked(app, existing)
        }
    }

    /** Cheaply refreshes free/total storage counters without iterating over installed apps. */
    fun refreshLiveStorage(ctx: Context): StorageSnapshot {
        val app = ctx.applicationContext
        synchronized(lock) {
            val snap = captureStorageSnapshot(app)
            val existing = loadOrRestoreLocked(app)
            if (existing != null) {
                val next = existing.copy(liveStorage = snap)
                cacheByAppDir[appKey(app)] = next
                writeLocalLocked(app, next)
            }
            return snap
        }
    }

    /** Queries the structured app database locally (with optional system-app inclusion). */
    fun searchApps(ctx: Context, query: String = "", includeSystem: Boolean = false, limit: Int = 40): List<AppEntry> {
        val app = ctx.applicationContext
        ensureInitialized(app)
        val state = synchronized(lock) { cacheByAppDir[appKey(app)] ?: loadOrRestoreLocked(app) } ?: return emptyList()
        val q = query.trim()
        return state.apps.values
            .filter { entry ->
                if (q.isEmpty()) includeSystem || !entry.isSystem
                else entry.appName.contains(q, ignoreCase = true) || entry.packageName.contains(q, ignoreCase = true)
            }
            .sortedBy { it.appName.lowercase(Locale.ROOT) }
            .take(limit)
    }

    fun buildPromptSummary(ctx: Context): String {
        val app = ctx.applicationContext
        val state = synchronized(lock) { loadOrRestoreLocked(app) } ?: return ""
        if (!state.scanCompleted) return ""
        val hw = state.hardware
        val st = if (System.currentTimeMillis() - state.liveStorage.updatedAt > 60_000L) {
            captureStorageSnapshot(app)
        } else {
            state.liveStorage
        }
        val sb = StringBuilder()
        sb.append("Device: ").append(hw.manufacturer).append(' ').append(hw.model)
            .append(" (").append(hw.device).append(")\n")
        sb.append("Android: ").append(hw.androidVersion).append(" (API ").append(hw.sdkInt)
            .append("), security patch ").append(hw.securityPatch).append('\n')
        sb.append("Hardware: ").append(hw.soc.ifBlank { hw.hardware })
            .append(", ABI ").append(hw.abis.joinToString("/"))
            .append(", RAM ").append(gb(hw.totalRamBytes))
            .append(", storage free ").append(gb(st.availableDataBytes)).append(" of ").append(gb(st.totalDataBytes))
            .append(", screen ").append(hw.screenWidthPx).append('x').append(hw.screenHeightPx)
            .append(" @").append(hw.refreshRateHz).append("Hz\n")
        if (hw.capabilities.isNotEmpty()) {
            sb.append("Capabilities: ").append(hw.capabilities.joinToString(", ")).append('\n')
        }
        sb.append("Root: ").append(if (hw.isRooted) "yes (silent control of Wi-Fi/Bluetooth/data/location possible)" else "no").append('\n')

        val notable = state.apps.values.filter { it.isNotableSystem }.sortedBy { it.appName.lowercase(Locale.ROOT) }
        val userApps = state.apps.values.filter { !it.isSystem }.sortedBy { it.appName.lowercase(Locale.ROOT) }
        val otherSystem = (state.apps.size - notable.size - userApps.size).coerceAtLeast(0)
        sb.append("Key system/Google apps: ").append(
            if (notable.isEmpty()) "none found"
            else notable.joinToString("; ") { "${it.appName} [${it.packageName}] v${it.versionName}" }
        ).append('\n')
        val hasTermux = state.apps.containsKey("com.termux")
        sb.append("Terminal: ").append(if (hasTermux) "Termux installed" else "no terminal app detected").append('\n')
        sb.append("Indexed apps (${state.apps.size} total: ${userApps.size} user, ${notable.size} notable, $otherSystem system):\n")
        for (entry in userApps) {
            val line = "- ${entry.appName} v${entry.versionName}"
            if (sb.length + line.length + 3 > MAX_PROMPT_CHARS) {
                sb.append("... (use list_installed_apps to search all ${userApps.size} user apps)\n")
                break
            }
            sb.append(line).append('\n')
        }
        return sb.toString()
    }

    internal fun resetMemoryCacheForTests() {
        synchronized(lock) {
            cacheByAppDir.clear()
        }
    }

    // ------------------------------------------------------------------ internals

    private fun loadOrRestoreLocked(app: Context): StoreState? {
        val key = appKey(app)
        cacheByAppDir[key]?.let { return it }

        val local = localFile(app)
        if (local.exists() && local.length() > 16) {
            readJsonFile(local)?.let { loaded ->
                cacheByAppDir[key] = loaded
                return loaded
            }
        }

        // Fallback to saved SD / external copy if present (survives reinstall).
        val sdCopy = findNewestSdCopy(app)?.let { readJsonFile(it) }
        if (sdCopy != null && sdCopy.scanCompleted && sdCopy.apps.isNotEmpty()) {
            cacheByAppDir[key] = sdCopy
            writeLocalLocked(app, sdCopy)
            return sdCopy
        }
        return null
    }

    private fun performFullScanLocked(app: Context, report: MutableList<DeviceProfile.ScanStep>): StoreState {
        val now = System.currentTimeMillis()
        val pm = app.packageManager
        val existing = loadOrRestoreLocked(app)

        val hw = captureHardwareInfo(app, report)
        val storage = captureStorageSnapshot(app)

        var allPackages: List<PackageInfo> = emptyList()
        runStep(report, "Read installed apps") {
            allPackages = installedPackages(pm)
            if (allPackages.isEmpty()) throw IllegalStateException("no apps visible (package visibility blocked)")
            "${allPackages.size} apps found"
        }

        val appsMap = LinkedHashMap<String, AppEntry>(allPackages.size)
        var userCount = 0
        var notableCount = 0
        var otherSystem = 0
        var failedLabels = 0
        runStep(report, "App names and versions") {
            for (p in allPackages) {
                val ai = p.applicationInfo ?: continue
                val isSystem = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                val label = try {
                    pm.getApplicationLabel(ai).toString()
                } catch (_: Exception) {
                    failedLabels++
                    p.packageName
                }
                val entry = buildAppEntry(p, ai, label, isSystem, now)
                appsMap[entry.packageName] = entry
                when {
                    entry.isNotableSystem -> notableCount++
                    !entry.isSystem -> userCount++
                    else -> otherSystem++
                }
            }
            "$userCount user apps, $notableCount key apps, $otherSystem system apps" +
                if (failedLabels > 0) ", $failedLabels names unreadable" else ""
        }

        val next = StoreState(
            schemaVersion = SCHEMA_VERSION,
            scanCompleted = appsMap.isNotEmpty(),
            initialScanAt = existing?.initialScanAt?.takeIf { it > 0L } ?: now,
            lastDeltaSyncAt = now,
            osFingerprint = osBuildSignature(),
            fullScanCount = (existing?.fullScanCount ?: 0) + 1,
            deltaUpdateCount = existing?.deltaUpdateCount ?: 0,
            hardware = hw,
            liveStorage = storage,
            apps = appsMap
        )

        runStep(report, "Save scan result") {
            persistLocked(app, next)
            val sdMsg = if (SdCardMemory.isEnabled(app) && SdCardMemory.allTargets(app).isNotEmpty()) {
                " & mirrored to ARKITAK-Memory"
            } else ""
            "${next.apps.size} apps structured & saved$sdMsg"
        }
        Log.i(TAG, "Full device scan #${next.fullScanCount} completed (${next.apps.size} apps indexed)")
        return next
    }

    private fun reconcileDeltasLocked(app: Context, existing: StoreState): DeltaResult {
        val pm = app.packageManager
        val now = System.currentTimeMillis()
        val installed = try {
            installedPackages(pm)
        } catch (e: Exception) {
            Log.w(TAG, "reconcileDeltas failed reading packages: ${e.message}")
            return DeltaResult()
        }
        if (installed.isEmpty()) return DeltaResult()

        val currentByPkg = HashMap<String, PackageInfo>(installed.size)
        for (p in installed) {
            if (p.packageName.isNotBlank()) currentByPkg[p.packageName] = p
        }

        val nextApps = LinkedHashMap<String, AppEntry>(currentByPkg.size)
        var added = 0
        var updated = 0
        var removed = 0

        for ((pkg, prevEntry) in existing.apps) {
            val cur = currentByPkg.remove(pkg)
            if (cur == null) {
                removed++
            } else {
                val ai = cur.applicationInfo
                val curVerCode = packageVersionCode(cur)
                val curVerName = cur.versionName ?: "?"
                val curEnabled = ai?.enabled ?: true
                if (prevEntry.lastUpdateTime == cur.lastUpdateTime &&
                    prevEntry.versionCode == curVerCode &&
                    prevEntry.versionName == curVerName &&
                    prevEntry.isEnabled == curEnabled
                ) {
                    // Unchanged app: preserve existing indexed entry completely.
                    nextApps[pkg] = prevEntry
                } else {
                    val fresh = toAppEntry(pm, cur, now)
                    if (fresh != null) {
                        nextApps[pkg] = fresh
                        updated++
                    }
                }
            }
        }

        for ((pkg, newPkg) in currentByPkg) {
            val fresh = toAppEntry(pm, newPkg, now)
            if (fresh != null) {
                nextApps[pkg] = fresh
                added++
            }
        }

        val osChanged = existing.osFingerprint.isNotBlank() && existing.osFingerprint != osBuildSignature()
        val hw = if (osChanged) captureHardwareInfo(app, ArrayList()) else existing.hardware
        val storage = captureStorageSnapshot(app)

        if (added == 0 && updated == 0 && removed == 0 && !osChanged) {
            // Only update live storage & sync timestamp cheaply in memory/local file if needed.
            val touched = existing.copy(lastDeltaSyncAt = now, liveStorage = storage)
            cacheByAppDir[appKey(app)] = touched
            writeLocalLocked(app, touched)
            return DeltaResult()
        }

        val next = existing.copy(
            lastDeltaSyncAt = now,
            osFingerprint = osBuildSignature(),
            deltaUpdateCount = existing.deltaUpdateCount + 1,
            hardware = hw,
            liveStorage = storage,
            apps = nextApps
        )
        persistLocked(app, next)
        Log.i(TAG, "Delta sync #${next.deltaUpdateCount}: +$added ~$updated -$removed (osChanged=$osChanged, total=${next.apps.size})")
        return DeltaResult(added = added, updated = updated, removed = removed, fullScanRan = false)
    }

    private fun entryChanged(old: AppEntry, fresh: AppEntry): Boolean =
        old.lastUpdateTime != fresh.lastUpdateTime ||
            old.versionCode != fresh.versionCode ||
            old.versionName != fresh.versionName ||
            old.isEnabled != fresh.isEnabled ||
            old.appName != fresh.appName

    private fun persistLocked(app: Context, state: StoreState) {
        cacheByAppDir[appKey(app)] = state
        writeLocalLocked(app, state)
        if (SdCardMemory.isEnabled(app)) {
            writeSdLocked(app, state)
        }
    }

    private fun sanitizeStateForStorage(state: StoreState): StoreState {
        val hw = state.hardware
        val cleanHw = hw.copy(
            soc = MemorySecretScanner.redactSecrets(hw.soc),
            securityPatch = MemorySecretScanner.redactSecrets(hw.securityPatch),
            buildIncremental = MemorySecretScanner.redactSecrets(hw.buildIncremental),
            webViewSummary = MemorySecretScanner.redactSecrets(hw.webViewSummary)
        )
        val cleanApps = LinkedHashMap<String, AppEntry>(state.apps.size)
        for ((pkg, entry) in state.apps) {
            cleanApps[pkg] = entry.copy(
                appName = MemorySecretScanner.redactSecrets(entry.appName),
                versionName = MemorySecretScanner.redactSecrets(entry.versionName)
            )
        }
        return state.copy(hardware = cleanHw, apps = cleanApps)
    }

    private fun writeLocalLocked(app: Context, state: StoreState) {
        try {
            val dir = app.filesDir
            val file = File(dir, FILE_NAME)
            val tmp = File(dir, "$FILE_NAME.tmp")
            val payload = sanitizeStateForStorage(state).toJson().toString(1)
            tmp.writeText(payload, Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(payload, Charsets.UTF_8)
                tmp.delete()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed writing local $FILE_NAME: ${e.message}")
        }
    }

    private fun writeSdLocked(app: Context, state: StoreState): String? {
        val all = SdCardMemory.allTargets(app)
        if (all.isEmpty()) return "No SD card or storage access is available."
        val eligible = all.filter { SdCardMemory.restoreDone(app) || !it.survivesUninstall }
        if (eligible.isEmpty()) return null
        val payload = try {
            sanitizeStateForStorage(state).toJson().toString(1)
        } catch (e: Exception) {
            return "Serialize device knowledge failed: ${e.message}"
        }
        var ok = 0
        var lastErr = ""
        for (target in eligible) {
            try {
                val file = File(target.dir, FILE_NAME)
                SdCardMemory.rotate(target.dir, file)
                if (file.exists()) file.copyTo(File(target.dir, PREV_FILE_NAME), overwrite = true)
                SdCardMemory.writeAtomic(target.dir, FILE_NAME, payload)
                ok++
            } catch (e: Exception) {
                lastErr = e.message.orEmpty()
                Log.w(TAG, "SD write to ${target.dir} failed: $lastErr")
            }
        }
        return if (ok > 0) null else "Could not copy device database: $lastErr"
    }

    private fun findNewestSdCopy(ctx: Context): File? = try {
        SdCardMemory.readableDirs(ctx)
            .flatMap { listOf(File(it, FILE_NAME), File(it, PREV_FILE_NAME)) }
            .filter { it.exists() && it.length() > 16 }
            .maxByOrNull { it.lastModified() }
    } catch (_: Exception) {
        null
    }

    private fun readJsonFile(file: File): StoreState? = try {
        val json = JSONObject(file.readText(Charsets.UTF_8))
        StoreState.fromJson(json)
    } catch (e: Exception) {
        Log.w(TAG, "Could not parse ${file.path}: ${e.message}")
        null
    }

    private fun captureHardwareInfo(context: Context, report: MutableList<DeviceProfile.ScanStep>): HardwareInfo {
        val pm = context.packageManager
        var mfg = Build.MANUFACTURER.orEmpty()
        var model = Build.MODEL.orEmpty()
        var device = Build.DEVICE.orEmpty()
        var release = Build.VERSION.RELEASE.orEmpty()
        var sdk = Build.VERSION.SDK_INT
        var patch = Build.VERSION.SECURITY_PATCH.orEmpty()
        var soc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) "${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}".trim() else Build.HARDWARE.orEmpty()
        var totalRam = 0L
        var totalData = 0L
        var widthPx = 0
        var heightPx = 0
        var dpi = 0
        var refreshHz = 60
        var sensorCount = 0
        var caps = emptyList<String>()
        var rooted = false
        var localeTag = Locale.getDefault().toLanguageTag()
        var tzId = TimeZone.getDefault().id
        var webViewSummary = ""

        runStep(report, "Phone model") {
            mfg = Build.MANUFACTURER.orEmpty()
            model = Build.MODEL.orEmpty()
            device = Build.DEVICE.orEmpty()
            "$mfg $model".trim()
        }
        runStep(report, "Android version") {
            release = Build.VERSION.RELEASE.orEmpty()
            sdk = Build.VERSION.SDK_INT
            patch = Build.VERSION.SECURITY_PATCH.orEmpty()
            "Android $release (API $sdk)"
        }
        runStep(report, "Hardware (CPU, RAM, storage, screen)") {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val mem = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(mem)
            totalRam = mem.totalMem
            val dm = context.resources.displayMetrics
            widthPx = dm.widthPixels
            heightPx = dm.heightPixels
            dpi = dm.densityDpi
            val stat = StatFs(Environment.getDataDirectory().path)
            totalData = stat.totalBytes
            soc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                "${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}".trim().ifBlank { Build.HARDWARE.orEmpty() }
            } else Build.HARDWARE.orEmpty()
            "$soc, RAM ${gb(totalRam)}, free storage ${gb(stat.availableBytes)}"
        }
        runStep(report, "Phone capabilities") {
            caps = listOf(
                "android.hardware.camera.flash" to "flashlight",
                "android.hardware.nfc" to "NFC",
                "android.hardware.fingerprint" to "fingerprint",
                "android.hardware.bluetooth" to "Bluetooth",
                "android.hardware.wifi" to "Wi-Fi",
                "android.hardware.location.gps" to "GPS",
                "android.hardware.telephony" to "telephony",
                "android.hardware.camera" to "camera"
            ).filter { pm.hasSystemFeature(it.first) }.map { it.second }
            caps.joinToString(", ")
        }
        runStep(report, "Root check") {
            rooted = RootShell.looksRooted()
            if (rooted) "su found (rooted)" else "not rooted"
        }
        runStep(report, "Battery") {
            val bm = context.getSystemService(Context.BATTERY_SERVICE) as? android.os.BatteryManager
            val level = bm?.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
            val st = context.registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val status = st?.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1) ?: -1
            val charging = status == android.os.BatteryManager.BATTERY_STATUS_CHARGING ||
                status == android.os.BatteryManager.BATTERY_STATUS_FULL
            if (level >= 0) "$level%" + if (charging) " (charging)" else "" else "unavailable"
        }
        runStep(report, "Network") {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
            val netCaps = cm?.getNetworkCapabilities(cm.activeNetwork)
            when {
                netCaps == null -> "offline"
                netCaps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi connected"
                netCaps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile data connected"
                else -> "connected"
            }
        }
        runStep(report, "Sensors") {
            val sm = context.getSystemService(Context.SENSOR_SERVICE) as? android.hardware.SensorManager
            sensorCount = sm?.getSensorList(android.hardware.Sensor.TYPE_ALL)?.size ?: 0
            "$sensorCount sensors"
        }
        runStep(report, "Display") {
            val dMgr = context.getSystemService(Context.DISPLAY_SERVICE) as? android.hardware.display.DisplayManager
            val d = dMgr?.getDisplay(android.view.Display.DEFAULT_DISPLAY)
            refreshHz = d?.refreshRate?.toInt()?.coerceAtLeast(30) ?: 60
            "$refreshHz Hz, $dpi dpi"
        }
        runStep(report, "Language and time zone") {
            localeTag = Locale.getDefault().toLanguageTag()
            tzId = TimeZone.getDefault().id
            "$localeTag, $tzId"
        }
        runStep(report, "Web engine") {
            val wv = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                android.webkit.WebView.getCurrentWebViewPackage()
            } else null
            webViewSummary = if (wv != null) "${wv.packageName} ${wv.versionName}" else "system default"
            webViewSummary
        }

        return HardwareInfo(
            manufacturer = mfg,
            model = model,
            device = device,
            brand = Build.BRAND.orEmpty(),
            hardware = Build.HARDWARE.orEmpty(),
            soc = soc,
            abis = Build.SUPPORTED_ABIS?.toList().orEmpty(),
            androidVersion = release,
            sdkInt = sdk,
            securityPatch = patch,
            buildIncremental = Build.VERSION.INCREMENTAL.orEmpty(),
            screenWidthPx = widthPx,
            screenHeightPx = heightPx,
            densityDpi = dpi,
            refreshRateHz = refreshHz,
            sensorCount = sensorCount,
            totalRamBytes = totalRam,
            totalDataStorageBytes = totalData,
            capabilities = caps,
            isRooted = rooted,
            localeTag = localeTag,
            timeZoneId = tzId,
            webViewSummary = webViewSummary
        )
    }

    private fun captureStorageSnapshot(context: Context): StorageSnapshot {
        var availData = 0L
        var totalData = 0L
        try {
            val stat = StatFs(Environment.getDataDirectory().path)
            availData = stat.availableBytes
            totalData = stat.totalBytes
        } catch (e: Exception) {
            Swallow.log(TAG, e)
        }
        var extAvail = 0L
        var extTotal = 0L
        try {
            val extDir = context.getExternalFilesDir(null)
            if (extDir != null && extDir.exists()) {
                val extStat = StatFs(extDir.path)
                extAvail = extStat.availableBytes
                extTotal = extStat.totalBytes
            }
        } catch (e: Exception) {
            Swallow.log(TAG, e)
        }
        return StorageSnapshot(
            availableDataBytes = availData,
            totalDataBytes = totalData,
            externalAvailableBytes = extAvail,
            externalTotalBytes = extTotal,
            updatedAt = System.currentTimeMillis()
        )
    }

    private fun installedPackages(pm: PackageManager): List<PackageInfo> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.getInstalledPackages(0)
        }
    }

    private fun getPackageInfoSafe(pm: PackageManager, pkg: String): PackageInfo? = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(pkg, 0)
        }
    } catch (_: Exception) {
        null
    }

    private fun toAppEntry(pm: PackageManager, p: PackageInfo, verifiedAt: Long): AppEntry? {
        val ai = p.applicationInfo ?: return null
        val isSystem = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0
        val label = try {
            pm.getApplicationLabel(ai).toString()
        } catch (_: Exception) {
            p.packageName
        }
        return buildAppEntry(p, ai, label, isSystem, verifiedAt)
    }

    private fun buildAppEntry(
        p: PackageInfo,
        ai: ApplicationInfo,
        label: String,
        isSystem: Boolean,
        verifiedAt: Long
    ): AppEntry = AppEntry(
        packageName = p.packageName,
        appName = label,
        versionName = p.versionName ?: "?",
        versionCode = packageVersionCode(p),
        firstInstallTime = p.firstInstallTime,
        lastUpdateTime = p.lastUpdateTime,
        isSystem = isSystem,
        isNotableSystem = p.packageName in NOTABLE_SYSTEM,
        isEnabled = ai.enabled,
        category = appCategoryName(ai),
        lastVerifiedAt = verifiedAt
    )

    @Suppress("DEPRECATION")
    private fun packageVersionCode(p: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) p.longVersionCode else p.versionCode.toLong()

    private fun appCategoryName(ai: ApplicationInfo): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return "other"
        return when (ai.category) {
            ApplicationInfo.CATEGORY_GAME -> "game"
            ApplicationInfo.CATEGORY_AUDIO -> "audio"
            ApplicationInfo.CATEGORY_VIDEO -> "video"
            ApplicationInfo.CATEGORY_IMAGE -> "image"
            ApplicationInfo.CATEGORY_SOCIAL -> "social"
            ApplicationInfo.CATEGORY_NEWS -> "news"
            ApplicationInfo.CATEGORY_MAPS -> "maps"
            ApplicationInfo.CATEGORY_PRODUCTIVITY -> "productivity"
            ApplicationInfo.CATEGORY_ACCESSIBILITY -> "accessibility"
            else -> "other"
        }
    }

    private inline fun runStep(
        report: MutableList<DeviceProfile.ScanStep>,
        name: String,
        block: () -> String
    ) {
        val t0 = SystemClock.elapsedRealtime()
        try {
            val detail = block()
            report.add(DeviceProfile.ScanStep(name, true, detail, SystemClock.elapsedRealtime() - t0))
        } catch (e: Exception) {
            report.add(DeviceProfile.ScanStep(name, false, "${e.javaClass.simpleName}: ${e.message}", SystemClock.elapsedRealtime() - t0))
        }
    }

    private fun gb(bytes: Long): String = String.format(Locale.US, "%.1f GB", bytes / 1_073_741_824.0)
}
