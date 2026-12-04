package com.jarvis.assistant.shizuku

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Bundle
import android.util.Log
import com.jarvis.assistant.shizuku.server.ServerConstants
import com.jarvis.assistant.util.AppNameMatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuApiConstants

enum class ShizukuAccessStatus(val label: String) {
    PENDING("Pending"),
    GRANTED("Granted"),
    DENIED("Denied"),
    NOT_REQUESTED("Not Requested")
}

data class ShizukuAppRequest(
    val uid: Int,
    val pid: Int,
    val requestCode: Int,
    val packageName: String,
    val appLabel: String,
    val status: ShizukuAccessStatus,
    val requestedAtMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = System.currentTimeMillis(),
    val source: String = "ipc"
) {
    fun loadIcon(context: Context): Drawable? = try {
        context.packageManager.getApplicationIcon(packageName)
    } catch (_: Throwable) {
        null
    }
}

sealed class VoicePermissionMatchResult {
    data class Matched(val request: ShizukuAppRequest) : VoicePermissionMatchResult()
    data class Ambiguous(val query: String, val candidates: List<ShizukuAppRequest>) : VoicePermissionMatchResult()
    data class NotPending(val query: String, val exactMessage: String) : VoicePermissionMatchResult()
}

@SuppressLint("RestrictedApi")
data class BinderBridge(
    val isAlive: () -> Boolean = { runCatching { Shizuku.pingBinder() }.getOrDefault(false) },
    val updateFlagsForUid: (Int, Int, Int) -> Unit = { uid, mask, value ->
        Shizuku.updateFlagsForUid(uid, mask, value)
    },
    val getFlagsForUid: (Int, Int) -> Int = { uid, mask ->
        Shizuku.getFlagsForUid(uid, mask)
    },
    val dispatchConfirmationResult: (Int, Int, Int, Bundle) -> Unit = { uid, pid, reqCode, data ->
        Shizuku.dispatchPermissionConfirmationResult(uid, pid, reqCode, data)
    }
)

/**
 * Manages Shizuku per-app authorization requests, real IPC request queue, live Binder flag
 * synchronization, and voice-driven pending-request resolution via [AppNameMatcher].
 *
 * CRITICAL INVARIANT:
 * Installed apps that have NEVER requested Shizuku permission remain `NOT_REQUESTED` and are
 * NEVER shown in `getPendingRequests()`.
 */
class ShizukuPermissionStore(
    private val context: Context?,
    private val binderBridge: BinderBridge = BinderBridge()
) {
    private val prefs by lazy {
        context?.applicationContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    private val lock = Any()
    private val entriesByKey = LinkedHashMap<String, ShizukuAppRequest>()

    private val _requestsFlow = MutableStateFlow<List<ShizukuAppRequest>>(emptyList())
    val requestsFlow: StateFlow<List<ShizukuAppRequest>> = _requestsFlow.asStateFlow()

    init {
        loadPersisted()
    }

    private fun keyFor(uid: Int, packageName: String): String =
        if (packageName.isNotBlank()) packageName else "uid:$uid"

    fun resolveAppLabel(packageName: String, fallback: String? = null): String {
        val ctx = context ?: return fallback?.ifBlank { packageName } ?: packageName
        return try {
            val pm = ctx.packageManager
            val ai = if (Build.VERSION.SDK_INT >= 33) {
                pm.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getApplicationInfo(packageName, 0)
            }
            pm.getApplicationLabel(ai).toString().ifBlank { packageName }
        } catch (_: Throwable) {
            fallback?.ifBlank { packageName } ?: packageName
        }
    }

    fun resolveUid(packageName: String): Int {
        val ctx = context ?: return -1
        return try {
            val pm = ctx.packageManager
            val ai = if (Build.VERSION.SDK_INT >= 33) {
                pm.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getApplicationInfo(packageName, 0)
            }
            ai.uid
        } catch (_: Throwable) {
            -1
        }
    }

    /**
     * Records an incoming genuine Shizuku permission request (from IPC `requestPermission` /
     * `ShizukuRequestPermissionActivity` / client app calling Shizuku API).
     */
    fun onIncomingPermissionRequest(
        uid: Int,
        pid: Int,
        requestCode: Int,
        packageName: String,
        appLabel: String? = null,
        source: String = "shizuku_ipc"
    ): ShizukuAppRequest {
        val cleanPkg = packageName.trim().ifEmpty { "uid:$uid" }
        val resolvedLabel = appLabel?.trim()?.ifEmpty { null } ?: resolveAppLabel(cleanPkg)
        val now = System.currentTimeMillis()
        synchronized(lock) {
            val existing = entriesByKey[keyFor(uid, cleanPkg)]
            val entry = ShizukuAppRequest(
                uid = uid,
                pid = pid,
                requestCode = requestCode,
                packageName = cleanPkg,
                appLabel = resolvedLabel,
                status = if (existing?.status == ShizukuAccessStatus.GRANTED) {
                    ShizukuAccessStatus.GRANTED
                } else {
                    ShizukuAccessStatus.PENDING
                },
                requestedAtMs = existing?.requestedAtMs ?: now,
                updatedAtMs = now,
                source = source
            )
            entriesByKey[keyFor(uid, cleanPkg)] = entry
            persistLocked()
            emitLocked()
            return entry
        }
    }

    /**
     * Grants Shizuku access for [packageNameOrKey] via real Shizuku Binder IPC when live,
     * removes it from `PENDING` state, and updates status to `GRANTED`.
     */
    fun grantAccess(packageNameOrKey: String): Pair<Boolean, String> {
        val entry = synchronized(lock) { entriesByKey[packageNameOrKey] }
            ?: synchronized(lock) { entriesByKey.values.firstOrNull { it.packageName == packageNameOrKey } }
            ?: return false to "No Shizuku permission record found for $packageNameOrKey."

        val binderErr = pushDecisionToBinder(entry, allowed = true)
        synchronized(lock) {
            entriesByKey[keyFor(entry.uid, entry.packageName)] = entry.copy(
                status = ShizukuAccessStatus.GRANTED,
                updatedAtMs = System.currentTimeMillis()
            )
            persistLocked()
            emitLocked()
        }
        return if (binderErr == null) {
            true to "Granted Shizuku access to ${entry.appLabel}."
        } else {
            true to "Marked ${entry.appLabel} as granted ($binderErr; will enforce on server reconnect)."
        }
    }

    /**
     * Denies Shizuku access for [packageNameOrKey] via real Shizuku Binder IPC when live,
     * removes it from `PENDING` state, and updates status to `DENIED`.
     */
    fun denyAccess(packageNameOrKey: String): Pair<Boolean, String> {
        val entry = synchronized(lock) { entriesByKey[packageNameOrKey] }
            ?: synchronized(lock) { entriesByKey.values.firstOrNull { it.packageName == packageNameOrKey } }
            ?: return false to "No Shizuku permission record found for $packageNameOrKey."

        val binderErr = pushDecisionToBinder(entry, allowed = false)
        synchronized(lock) {
            entriesByKey[keyFor(entry.uid, entry.packageName)] = entry.copy(
                status = ShizukuAccessStatus.DENIED,
                updatedAtMs = System.currentTimeMillis()
            )
            persistLocked()
            emitLocked()
        }
        return if (binderErr == null) {
            true to "Denied Shizuku access for ${entry.appLabel}."
        } else {
            true to "Denied Shizuku access for ${entry.appLabel} ($binderErr)."
        }
    }

    private fun pushDecisionToBinder(entry: ShizukuAppRequest, allowed: Boolean): String? {
        if (!binderBridge.isAlive()) return "Shizuku server binder is not currently live"
        return try {
            val uid = if (entry.uid > 0) entry.uid else resolveUid(entry.packageName)
            if (uid > 0) {
                binderBridge.updateFlagsForUid(
                    uid,
                    ServerConstants.MASK_PERMISSION,
                    if (allowed) ServerConstants.FLAG_ALLOWED else ServerConstants.FLAG_DENIED
                )
                if (entry.pid > 0 || entry.requestCode != 0) {
                    val data = Bundle().apply {
                        putBoolean(ShizukuApiConstants.REQUEST_PERMISSION_REPLY_ALLOWED, allowed)
                        putBoolean(ShizukuApiConstants.REQUEST_PERMISSION_REPLY_IS_ONETIME, false)
                    }
                    binderBridge.dispatchConfirmationResult(uid, entry.pid, entry.requestCode, data)
                }
            }
            null
        } catch (t: Throwable) {
            Log.w(TAG, "Binder permission sync warning for ${entry.packageName}: ${t.message}")
            t.message ?: t.javaClass.simpleName
        }
    }

    /**
     * Syncs live state for known Shizuku API_V23 client apps against the live Shizuku Binder
     * WITHOUT ever classifying unrequested apps as `PENDING`.
     */
    fun syncFromLiveBinder() {
        val ctx = context ?: return
        if (!binderBridge.isAlive()) return
        try {
            val pm = ctx.packageManager
            val packages = if (Build.VERSION.SDK_INT >= 33) {
                pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong()))
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledPackages(PackageManager.GET_PERMISSIONS)
            }
            val now = System.currentTimeMillis()
            synchronized(lock) {
                for (pi in packages) {
                    if (pi.packageName == ctx.packageName || pi.packageName == ServerConstants.MANAGER_APPLICATION_ID) {
                        continue
                    }
                    val reqs = pi.requestedPermissions ?: continue
                    if (ServerConstants.PERMISSION !in reqs) continue
                    val uid = pi.applicationInfo?.uid ?: continue
                    val flags = runCatching {
                        binderBridge.getFlagsForUid(uid, ServerConstants.MASK_PERMISSION)
                    }.getOrDefault(0)

                    val liveStatus = when {
                        (flags and ServerConstants.FLAG_ALLOWED) != 0 -> ShizukuAccessStatus.GRANTED
                        (flags and ServerConstants.FLAG_DENIED) != 0 -> ShizukuAccessStatus.DENIED
                        else -> null
                    } ?: continue // Never invent PENDING status for apps that never requested permission!

                    val label = runCatching {
                        pi.applicationInfo?.let { pm.getApplicationLabel(it).toString() }
                    }.getOrNull().orEmpty().ifBlank { pi.packageName }

                    val k = keyFor(uid, pi.packageName)
                    val prev = entriesByKey[k]
                    if (prev == null || prev.status != liveStatus) {
                        entriesByKey[k] = ShizukuAppRequest(
                            uid = uid,
                            pid = prev?.pid ?: 0,
                            requestCode = prev?.requestCode ?: 0,
                            packageName = pi.packageName,
                            appLabel = label,
                            status = liveStatus,
                            requestedAtMs = prev?.requestedAtMs ?: now,
                            updatedAtMs = now,
                            source = "binder_sync"
                        )
                    }
                }
                persistLocked()
                emitLocked()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "syncFromLiveBinder failed: ${t.message}")
        }
    }

    fun getPendingRequests(): List<ShizukuAppRequest> = synchronized(lock) {
        entriesByKey.values.filter { it.status == ShizukuAccessStatus.PENDING }
    }

    fun getGrantedApps(): List<ShizukuAppRequest> = synchronized(lock) {
        entriesByKey.values.filter { it.status == ShizukuAccessStatus.GRANTED }
    }

    fun getDeniedApps(): List<ShizukuAppRequest> = synchronized(lock) {
        entriesByKey.values.filter { it.status == ShizukuAccessStatus.DENIED }
    }

    fun getAllRequests(): List<ShizukuAppRequest> = synchronized(lock) {
        entriesByKey.values.toList().sortedByDescending { it.updatedAtMs }
    }

    fun getStatusForPackage(packageName: String): ShizukuAccessStatus = synchronized(lock) {
        entriesByKey.values.firstOrNull { it.packageName == packageName }?.status ?: ShizukuAccessStatus.NOT_REQUESTED
    }

    /**
     * Resolves [appName] ONLY against active `PENDING` Shizuku requests using ARKITAK's fuzzy matcher.
     */
    fun matchPendingByAppName(appName: String): VoicePermissionMatchResult {
        val cleanInput = appName.trim()
        val pending = getPendingRequests()
        val matches = AppNameMatcher.match(
            spokenName = cleanInput,
            items = pending,
            labelOf = { it.appLabel },
            packageOf = { it.packageName }
        )
        return when {
            matches.isEmpty() -> VoicePermissionMatchResult.NotPending(
                query = cleanInput,
                exactMessage = "No pending Shizuku request from ${cleanInput.ifEmpty { "that app" }}, My King."
            )
            matches.size == 1 -> VoicePermissionMatchResult.Matched(matches.first())
            else -> VoicePermissionMatchResult.Ambiguous(cleanInput, matches)
        }
    }

    fun grantPendingByVoice(appName: String): JSONObject {
        return when (val match = matchPendingByAppName(appName)) {
            is VoicePermissionMatchResult.NotPending -> JSONObject()
                .put("success", false)
                .put("message", match.exactMessage)
            is VoicePermissionMatchResult.Ambiguous -> JSONObject()
                .put("success", false)
                .put("ambiguous", true)
                .put("matched_apps", JSONArray(match.candidates.map { it.appLabel }))
                .put(
                    "message",
                    "Multiple pending Shizuku requests match '${match.query}': ${match.candidates.joinToString { it.appLabel }}. Which one should I grant, My King?"
                )
            is VoicePermissionMatchResult.Matched -> {
                val (ok, msg) = grantAccess(match.request.packageName)
                JSONObject()
                    .put("success", ok)
                    .put("granted", ok)
                    .put("package_name", match.request.packageName)
                    .put("app_name", match.request.appLabel)
                    .put("message", msg)
            }
        }
    }

    fun denyPendingByVoice(appName: String): JSONObject {
        return when (val match = matchPendingByAppName(appName)) {
            is VoicePermissionMatchResult.NotPending -> JSONObject()
                .put("success", false)
                .put("message", match.exactMessage)
            is VoicePermissionMatchResult.Ambiguous -> JSONObject()
                .put("success", false)
                .put("ambiguous", true)
                .put("matched_apps", JSONArray(match.candidates.map { it.appLabel }))
                .put(
                    "message",
                    "Multiple pending Shizuku requests match '${match.query}': ${match.candidates.joinToString { it.appLabel }}. Which one should I deny, My King?"
                )
            is VoicePermissionMatchResult.Matched -> {
                val (ok, msg) = denyAccess(match.request.packageName)
                JSONObject()
                    .put("success", ok)
                    .put("denied", ok)
                    .put("package_name", match.request.packageName)
                    .put("app_name", match.request.appLabel)
                    .put("message", msg)
            }
        }
    }

    fun clearAllForTest() {
        synchronized(lock) {
            entriesByKey.clear()
            prefs?.edit()?.remove(KEY_ENTRIES)?.apply()
            emitLocked()
        }
    }

    private fun emitLocked() {
        _requestsFlow.value = entriesByKey.values.toList().sortedByDescending { it.updatedAtMs }
    }

    private fun loadPersisted() {
        val raw = prefs?.getString(KEY_ENTRIES, null) ?: return
        try {
            val arr = JSONArray(raw)
            synchronized(lock) {
                entriesByKey.clear()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val pkg = o.optString("packageName", "").trim()
                    if (pkg.isEmpty()) continue
                    val uid = o.optInt("uid", -1)
                    val status = runCatching {
                        ShizukuAccessStatus.valueOf(o.optString("status", ShizukuAccessStatus.NOT_REQUESTED.name))
                    }.getOrDefault(ShizukuAccessStatus.NOT_REQUESTED)
                    val entry = ShizukuAppRequest(
                        uid = uid,
                        pid = o.optInt("pid", 0),
                        requestCode = o.optInt("requestCode", 0),
                        packageName = pkg,
                        appLabel = o.optString("appLabel", pkg),
                        status = status,
                        requestedAtMs = o.optLong("requestedAtMs", 0L),
                        updatedAtMs = o.optLong("updatedAtMs", 0L),
                        source = o.optString("source", "persisted")
                    )
                    entriesByKey[keyFor(uid, pkg)] = entry
                }
                emitLocked()
            }
        } catch (_: Throwable) {
        }
    }

    private fun persistLocked() {
        val arr = JSONArray()
        for (e in entriesByKey.values) {
            arr.put(
                JSONObject()
                    .put("uid", e.uid)
                    .put("pid", e.pid)
                    .put("requestCode", e.requestCode)
                    .put("packageName", e.packageName)
                    .put("appLabel", e.appLabel)
                    .put("status", e.status.name)
                    .put("requestedAtMs", e.requestedAtMs)
                    .put("updatedAtMs", e.updatedAtMs)
                    .put("source", e.source)
            )
        }
        prefs?.edit()?.putString(KEY_ENTRIES, arr.toString())?.apply()
    }

    companion object {
        private const val TAG = "ShizukuPermManager"
        private const val PREFS_NAME = "arkitak_shizuku_permissions"
        private const val KEY_ENTRIES = "requests_json"
    }
}

object ShizukuPermissionManager {
    @Volatile
    private var defaultStore: ShizukuPermissionStore? = null

    fun store(context: Context): ShizukuPermissionStore {
        return defaultStore ?: synchronized(this) {
            defaultStore ?: ShizukuPermissionStore(context.applicationContext).also { defaultStore = it }
        }
    }

    fun getRequestsFlow(context: Context): StateFlow<List<ShizukuAppRequest>> = store(context).requestsFlow
    fun getPendingRequests(context: Context): List<ShizukuAppRequest> = store(context).getPendingRequests()
    fun getGrantedApps(context: Context): List<ShizukuAppRequest> = store(context).getGrantedApps()
    fun getDeniedApps(context: Context): List<ShizukuAppRequest> = store(context).getDeniedApps()
    fun getAllRequests(context: Context): List<ShizukuAppRequest> = store(context).getAllRequests()

    fun onIncomingPermissionRequest(
        context: Context,
        uid: Int,
        pid: Int,
        requestCode: Int,
        packageName: String,
        appLabel: String? = null,
        source: String = "shizuku_ipc"
    ): ShizukuAppRequest = store(context).onIncomingPermissionRequest(uid, pid, requestCode, packageName, appLabel, source)

    fun grantAccess(context: Context, packageNameOrKey: String): Pair<Boolean, String> =
        store(context).grantAccess(packageNameOrKey)

    fun denyAccess(context: Context, packageNameOrKey: String): Pair<Boolean, String> =
        store(context).denyAccess(packageNameOrKey)

    fun grantPendingByVoice(context: Context, appName: String): JSONObject =
        store(context).grantPendingByVoice(appName)

    fun denyPendingByVoice(context: Context, appName: String): JSONObject =
        store(context).denyPendingByVoice(appName)

    fun syncFromLiveBinder(context: Context) = store(context).syncFromLiveBinder()
}
