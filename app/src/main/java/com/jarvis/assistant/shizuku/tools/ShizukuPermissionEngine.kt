package com.jarvis.assistant.shizuku.tools

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import com.jarvis.assistant.shizuku.tools.ShizukuShellSupport.guardedExec
import com.jarvis.assistant.shizuku.tools.ShizukuShellSupport.q
import com.jarvis.assistant.shizuku.tools.ShizukuShellSupport.resolvePackage
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Category 3: Permission, AppOps & Privacy Governance Engine (15 capabilities).
 * Supports per-app runtime & install permission auditing, permission group risk categorization,
 * special-access AppOps audits, real risk scoring, in-memory baseline snapshot & diff,
 * and guarded grant/revoke/AppOp mutations.
 */
object ShizukuPermissionEngine {

    private val baselines = ConcurrentHashMap<String, Set<String>>()

    private val HIGH_RISK_PERMS = mapOf(
        "android.permission.READ_SMS" to 15,
        "android.permission.RECEIVE_SMS" to 12,
        "android.permission.SEND_SMS" to 15,
        "android.permission.READ_CALL_LOG" to 14,
        "android.permission.PROCESS_OUTGOING_CALLS" to 12,
        "android.permission.CALL_PHONE" to 10,
        "android.permission.READ_CONTACTS" to 10,
        "android.permission.RECORD_AUDIO" to 15,
        "android.permission.CAMERA" to 12,
        "android.permission.ACCESS_FINE_LOCATION" to 12,
        "android.permission.ACCESS_BACKGROUND_LOCATION" to 20,
        "android.permission.READ_EXTERNAL_STORAGE" to 8,
        "android.permission.MANAGE_EXTERNAL_STORAGE" to 16,
        "android.permission.SYSTEM_ALERT_WINDOW" to 16,
        "android.permission.REQUEST_INSTALL_PACKAGES" to 15
    )

    private val SPECIAL_APPOPS = listOf(
        "SYSTEM_ALERT_WINDOW", "GET_USAGE_STATS", "MANAGE_EXTERNAL_STORAGE",
        "WRITE_SETTINGS", "REQUEST_INSTALL_PACKAGES", "ACCESS_RESTRICTED_SETTINGS",
        "READ_CLIPBOARD", "WRITE_CLIPBOARD", "PROJECT_MEDIA", "RUN_ANY_IN_BACKGROUND",
        "SCHEDULE_EXACT_ALARM", "COARSE_LOCATION", "FINE_LOCATION"
    )

    fun handle(ctx: Context, args: JSONObject, env: ShellEnv = LiveShellEnv): JSONObject {
        val action = args.optString("action", "audit_app").lowercase(Locale.ROOT).trim()
        val rawPkg = args.optString("package", "").ifBlank { args.optString("app", "") }.trim()
        val confirmed = args.optBoolean("confirmed", false)

        return when (action) {
            "audit_app", "permission_groups" -> {
                val (pkg, err) = resolvePackage(ctx, rawPkg)
                if (pkg == null) return ShizukuShellSupport.fail(err ?: "Specify package.")
                auditApp(ctx, pkg, env)
            }
            "risk_scoring" -> {
                val (pkg, err) = resolvePackage(ctx, rawPkg)
                if (pkg == null) return ShizukuShellSupport.fail(err ?: "Specify package.")
                scoreRisk(ctx, pkg, env)
            }
            "special_access_audit" -> {
                val pkg = if (rawPkg.isNotBlank()) resolvePackage(ctx, rawPkg).first else null
                specialAccessAudit(pkg, env)
            }
            "snapshot_save" -> saveBaseline(ctx, rawPkg, env)
            "snapshot_diff" -> diffBaseline(ctx, rawPkg, env)
            "grant_permission" -> {
                val (pkg, err) = resolvePackage(ctx, rawPkg)
                val perm = args.optString("permission", "").trim()
                if (pkg == null || perm.isEmpty()) return ShizukuShellSupport.fail(err ?: "Provide package and permission.")
                val full = if (perm.contains('.')) perm else "android.permission.$perm"
                val mutating = pkg != ctx.packageName
                guardedExec(env, "pm grant ${q(pkg)} ${q(full)}", "Grant $full to $pkg", mutating = mutating, confirmed = confirmed)
            }
            "revoke_permission" -> {
                val (pkg, err) = resolvePackage(ctx, rawPkg)
                val perm = args.optString("permission", "").trim()
                if (pkg == null || perm.isEmpty()) return ShizukuShellSupport.fail(err ?: "Provide package and permission.")
                val full = if (perm.contains('.')) perm else "android.permission.$perm"
                guardedExec(env, "pm revoke ${q(pkg)} ${q(full)}", "Revoke $full from $pkg", mutating = true, confirmed = confirmed)
            }
            "set_appop" -> {
                val (pkg, err) = resolvePackage(ctx, rawPkg)
                val op = args.optString("op", "").trim()
                val mode = args.optString("mode", "").lowercase(Locale.ROOT).trim()
                if (pkg == null || op.isEmpty() || mode !in setOf("allow", "ignore", "deny", "default")) {
                    return ShizukuShellSupport.fail(err ?: "Provide package, op, and mode (allow|ignore|deny|default).")
                }
                val mutating = pkg != ctx.packageName
                guardedExec(env, "cmd appops set ${q(pkg)} ${q(op)} $mode", "AppOp $op=$mode on $pkg", mutating = mutating, confirmed = confirmed)
            }
            "reset_appops" -> {
                val (pkg, err) = resolvePackage(ctx, rawPkg)
                if (pkg == null) return ShizukuShellSupport.fail(err ?: "Specify package.")
                guardedExec(env, "cmd appops reset ${q(pkg)}", "Reset AppOps for $pkg", mutating = true, confirmed = confirmed)
            }
            else -> ShizukuShellSupport.fail(
                "Unknown permissions_audit action '$action'. Valid: audit_app, permission_groups, risk_scoring, " +
                    "special_access_audit, snapshot_save, snapshot_diff, grant_permission, revoke_permission, set_appop, reset_appops."
            )
        }
    }

    @Suppress("DEPRECATION")
    private fun grantedRequestedPairs(ctx: Context, pkg: String): Pair<List<String>, List<String>>? {
        val pi = runCatching {
            ctx.packageManager.getPackageInfo(pkg, PackageManager.GET_PERMISSIONS)
        }.getOrNull() ?: return null
        val req = pi.requestedPermissions ?: return emptyList<String>() to emptyList()
        val flags = pi.requestedPermissionsFlags
        val granted = ArrayList<String>()
        val denied = ArrayList<String>()
        for (i in req.indices) {
            val isGranted = flags != null && (flags[i] and PackageInfo.REQUESTED_PERMISSION_GRANTED) != 0
            if (isGranted) granted.add(req[i]) else denied.add(req[i])
        }
        return granted to denied
    }

    fun auditApp(ctx: Context, pkg: String, env: ShellEnv): JSONObject {
        val pairs = grantedRequestedPairs(ctx, pkg)
            ?: return ShizukuShellSupport.fail("Package '$pkg' not found.")
        val granted = pairs.first
        val denied = pairs.second
        val appOpsOut = if (env.isReady()) env.exec("cmd appops get ${q(pkg)} | head -n 60", 10_000L).out else ""

        val groups = linkedMapOf(
            "location" to granted.filter { it.contains("LOCATION") },
            "comms_sms_calls_contacts" to granted.filter { it.contains("SMS") || it.contains("CALL") || it.contains("CONTACTS") },
            "media_sensors" to granted.filter { it.contains("CAMERA") || it.contains("AUDIO") || it.contains("BODY_SENSORS") },
            "storage_files" to granted.filter { it.contains("STORAGE") || it.contains("READ_MEDIA_") }
        )
        return ShizukuShellSupport.ok("$pkg has ${granted.size} granted, ${denied.size} denied permissions.")
            .put("package_name", pkg)
            .put("granted_count", granted.size)
            .put("denied_count", denied.size)
            .put("granted", JSONArray(granted.take(80)))
            .put("denied", JSONArray(denied.take(60)))
            .put("groups", JSONObject(groups.mapValues { JSONArray(it.value) }))
            .put("appops", appOpsOut)
    }

    fun scoreRisk(ctx: Context, pkg: String, env: ShellEnv): JSONObject {
        val pairs = grantedRequestedPairs(ctx, pkg)
            ?: return ShizukuShellSupport.fail("Package '$pkg' not found.")
        val granted = pairs.first.toSet()
        val contributors = JSONArray()
        var score = 0
        for ((perm, weight) in HIGH_RISK_PERMS) {
            if (perm in granted) {
                score += weight
                contributors.put(JSONObject().put("permission", perm).put("weight", weight))
            }
        }
        if (env.isReady()) {
            val ops = env.exec("cmd appops get ${q(pkg)}", 8_000L).out
            SPECIAL_APPOPS.forEach { op ->
                if (ops.contains("$op: allow", ignoreCase = true)) {
                    score += 8
                    contributors.put(JSONObject().put("appop", op).put("weight", 8))
                }
            }
        }
        val capped = score.coerceIn(0, 100)
        val level = when {
            capped >= 65 -> "HIGH"
            capped >= 30 -> "MEDIUM"
            else -> "LOW"
        }
        return ShizukuShellSupport.ok("Privacy/Permission risk for $pkg: $level ($capped/100).")
            .put("package_name", pkg)
            .put("risk_score", capped)
            .put("risk_level", level)
            .put("risk_factors", contributors)
    }

    private fun specialAccessAudit(pkg: String?, env: ShellEnv): JSONObject {
        if (!env.isReady()) return ShizukuShellSupport.disconnected("Special Access Audit")
        val cmd = if (pkg != null) {
            "cmd appops get ${q(pkg)}; cmd notification get_listener_components 2>/dev/null; settings get secure enabled_accessibility_services; dpm list-owners 2>/dev/null"
        } else {
            "settings get secure enabled_accessibility_services; cmd notification list_listeners 2>/dev/null; dumpsys device_policy | grep -E 'Admin|Owner' | head -n 20; " +
                "cmd appops query-op SYSTEM_ALERT_WINDOW allow; cmd appops query-op MANAGE_EXTERNAL_STORAGE allow; cmd appops query-op GET_USAGE_STATS allow; cmd appops query-op ACCESS_RESTRICTED_SETTINGS allow"
        }
        return guardedExec(env, cmd, "Special App Access Audit")
    }

    private fun saveBaseline(ctx: Context, rawPkg: String, env: ShellEnv): JSONObject {
        val (pkg, err) = resolvePackage(ctx, rawPkg)
        if (pkg == null) return ShizukuShellSupport.fail(err ?: "Specify package.")
        val granted = grantedRequestedPairs(ctx, pkg)?.first?.toSet()
            ?: return ShizukuShellSupport.fail("Package '$pkg' not found.")
        baselines[pkg] = granted
        return ShizukuShellSupport.ok("Saved permission baseline for $pkg (${granted.size} granted permissions).")
            .put("package_name", pkg)
            .put("baseline_count", granted.size)
    }

    private fun diffBaseline(ctx: Context, rawPkg: String, env: ShellEnv): JSONObject {
        val (pkg, err) = resolvePackage(ctx, rawPkg)
        if (pkg == null) return ShizukuShellSupport.fail(err ?: "Specify package.")
        val prev = baselines[pkg]
            ?: return ShizukuShellSupport.fail("No saved baseline for $pkg. Run action='snapshot_save' first.")
        val now = grantedRequestedPairs(ctx, pkg)?.first?.toSet()
            ?: return ShizukuShellSupport.fail("Package '$pkg' not found.")
        val added = (now - prev).sorted()
        val removed = (prev - now).sorted()
        return ShizukuShellSupport.ok("Permission diff for $pkg: +${added.size} added, -${removed.size} removed.")
            .put("package_name", pkg)
            .put("added", JSONArray(added))
            .put("removed", JSONArray(removed))
    }
}
