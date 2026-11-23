package com.jarvis.assistant.shizuku.tools

import android.content.Context
import android.os.Build
import com.jarvis.assistant.shizuku.ShizukuGuard
import com.jarvis.assistant.shizuku.ShizukuManager
import org.json.JSONArray
import org.json.JSONObject
import rikka.shizuku.Shizuku

/**
 * Shared execution & pre-flight validation primitives for all ARKITAK Shizuku domain engines.
 *
 * Guarantees Section 28 honesty:
 *  - Every result is backed by live Shizuku shell/binder execution via [ShellEnv].
 *  - UID 2000 (ADB shell) vs UID 0 (Root) and Android SDK requirements are verified before claiming availability.
 *  - Destructive or mutating operations require `confirmed = true` and pass [ShizukuGuard].
 */
interface ShellEnv {
    fun isReady(): Boolean
    fun uid(): Int
    fun sdkInt(): Int
    fun exec(command: String, timeoutMs: Long = 15_000L): ShizukuManager.Result
}

object LiveShellEnv : ShellEnv {
    override fun isReady(): Boolean = ShizukuManager.hasPermission()
    override fun uid(): Int = if (isReady()) runCatching { Shizuku.getUid() }.getOrDefault(-1) else -1
    override fun sdkInt(): Int = Build.VERSION.SDK_INT
    override fun exec(command: String, timeoutMs: Long): ShizukuManager.Result =
        ShizukuManager.exec(command, timeoutMs)
}

object ShizukuShellSupport {

    fun q(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    fun ok(message: String): JSONObject = JSONObject()
        .put("success", true)
        .put("message", message)

    fun fail(message: String): JSONObject = JSONObject()
        .put("success", false)
        .put("message", message)

    fun disconnected(feature: String): JSONObject = fail(
        "$feature unavailable: Shizuku is not connected right now. Open Advanced Access to pair and start the server."
    ).put("error_code", "SHIZUKU_DISCONNECTED")

    fun rootRequired(feature: String, uid: Int): JSONObject = fail(
        "$feature requires Root (UID 0), while Shizuku is running as ADB shell (UID $uid)."
    ).put("error_code", "ROOT_REQUIRED")
        .put("uid", uid)
        .put("unsupported_by_uid", true)

    fun sdkUnsupported(feature: String, minSdk: Int, currentSdk: Int): JSONObject = fail(
        "$feature requires Android SDK $minSdk+ (this device is SDK $currentSdk)."
    ).put("error_code", "SDK_UNSUPPORTED")
        .put("min_sdk", minSdk)
        .put("sdk_int", currentSdk)

    fun confirmationRequired(actionDesc: String): JSONObject = fail(
        "Confirmation required before running: $actionDesc. Ask the user for a clear yes, then retry with confirmed=true."
    ).put("requires_confirmation", true)

    /** Safe package token validator to avoid malformed shell tokens before quoting. */
    fun validPackageName(pkg: String): Boolean {
        val clean = pkg.trim()
        return clean.isNotEmpty() &&
            clean.length <= 160 &&
            clean.all { it.isLetterOrDigit() || it == '.' || it == '_' || it == '-' }
    }

    /** Resolves app name or package name using PackageManager cleanly. */
    fun resolvePackage(ctx: Context, nameOrPkg: String): Pair<String?, String?> {
        val raw = nameOrPkg.trim()
        if (raw.isEmpty()) return null to "No package or app name provided."
        if (raw.contains('.') && !raw.contains(' ') && validPackageName(raw)) return raw to null
        val pm = ctx.packageManager
        val apps = runCatching { pm.getInstalledApplications(0) }.getOrDefault(emptyList())
        val hits = apps.filter {
            pm.getApplicationLabel(it).toString().contains(raw, ignoreCase = true) ||
                it.packageName.equals(raw, ignoreCase = true)
        }
        return when {
            hits.isEmpty() -> null to "No installed app matched '$raw'."
            hits.size == 1 -> hits.first().packageName to null
            else -> {
                val exact = hits.firstOrNull {
                    pm.getApplicationLabel(it).toString().equals(raw, ignoreCase = true) ||
                        it.packageName.equals(raw, ignoreCase = true)
                }
                if (exact != null) exact.packageName to null
                else null to "Multiple apps match '$raw': ${hits.take(6).joinToString { pm.getApplicationLabel(it).toString() + " (" + it.packageName + ")" }}. Specify exact package name."
            }
        }
    }

    /**
     * Runs a command through [env] with strict pre-flight gating:
     * 1) Confirmation gate if [mutating] & ![confirmed]
     * 2) [ShizukuGuard] classification
     * 3) Live Shizuku binder check
     * 4) SDK & UID checks
     */
    fun guardedExec(
        env: ShellEnv,
        command: String,
        feature: String,
        mutating: Boolean = false,
        confirmed: Boolean = false,
        requiresRoot: Boolean = false,
        minSdk: Int = 21,
        timeoutMs: Long = 15_000L
    ): JSONObject {
        val verdict = ShizukuGuard.classify(command.trim())
        if (verdict.risk == ShizukuGuard.Risk.DENY) {
            return fail("Blocked dangerous command for $feature: ${verdict.why}.")
                .put("error_code", "GUARD_DENIED")
        }
        if ((mutating || verdict.risk == ShizukuGuard.Risk.CONFIRM) && !confirmed) {
            return confirmationRequired("$feature (${verdict.why})")
        }
        if (!env.isReady()) return disconnected(feature)
        val sdk = env.sdkInt()
        if (sdk < minSdk) return sdkUnsupported(feature, minSdk, sdk)
        val uid = env.uid()
        if (requiresRoot && uid != 0) return rootRequired(feature, uid)

        val res = env.exec(command, timeoutMs)
        val out = JSONObject()
            .put("success", res.ok)
            .put("exit_code", res.code)
            .put("uid", uid)
            .put("sdk_int", sdk)
            .put("output", res.out.take(8_000))
        if (!res.ok && uid != 0 && res.out.contains("Permission denied", ignoreCase = true)) {
            out.put("unsupported_by_uid", true)
            out.put("error_code", "PERMISSION_DENIED_UID_$uid")
        }
        out.put(
            "message",
            if (res.ok) "$feature completed."
            else "$feature failed (exit ${res.code}): ${res.out.lineSequence().firstOrNull().orEmpty().take(180)}"
        )
        return out
    }

    fun toJsonLines(raw: String, maxLines: Int = 80): JSONArray {
        val arr = JSONArray()
        raw.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.take(maxLines).forEach { arr.put(it) }
        return arr
    }
}
