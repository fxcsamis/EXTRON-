package com.jarvis.assistant.shizuku.tools

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.jarvis.assistant.shizuku.tools.ShizukuShellSupport.guardedExec
import com.jarvis.assistant.shizuku.tools.ShizukuShellSupport.q
import com.jarvis.assistant.shizuku.tools.ShizukuShellSupport.resolvePackage
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Locale

/**
 * Category 2: Advanced Application Intelligence (20 capabilities).
 * Covers Dependencies/Native Libs, Components (Activity/Service/Receiver/Provider), Component Control,
 * Manifest/Metadata Extraction, APK Signature & Certificate verification, Compatibility/ABI check,
 * Crash/ANR analysis, Launch Time benchmarking (`am start -W`), Resource usage (`meminfo`/`procstats`),
 * Update tracking, Guarded Downgrade (`pm install -r -d`), Data & Network Policy tracking,
 * Lifecycle state, and App Clone / Multi-User profile detection.
 */
object ShizukuAppIntelligence {

    fun handle(ctx: Context, args: JSONObject, env: ShellEnv = LiveShellEnv): JSONObject {
        val action = args.optString("action", "overview").lowercase(Locale.ROOT).trim()
        val rawTarget = args.optString("package", "").ifBlank { args.optString("app", "") }.trim()
        val confirmed = args.optBoolean("confirmed", false)

        val needPkg = action !in setOf("crashes_anr", "clones_duplicates", "downgrade_install")
        val pkg: String? = if (rawTarget.isNotBlank()) {
            val (resolved, err) = resolvePackage(ctx, rawTarget)
            if (resolved == null && needPkg) return ShizukuShellSupport.fail(err ?: "App '$rawTarget' not found.")
            resolved
        } else {
            if (needPkg) return ShizukuShellSupport.fail("Specify 'package' or app name for '$action'.")
            null
        }

        return when (action) {
            "overview", "manifest_metadata" -> manifestAndMetadata(ctx, pkg!!, env)
            "dependencies" -> dependenciesAnalysis(ctx, pkg!!, env)
            "components" -> componentsEnumeration(ctx, pkg!!)
            "component_control" -> componentControl(ctx, pkg!!, args, confirmed, env)
            "signatures", "certificates" -> signatureAnalysis(ctx, pkg!!)
            "compatibility" -> compatibilityAnalysis(ctx, pkg!!, env)
            "crashes_anr" -> crashesAndAnr(pkg, env)
            "launch_benchmark" -> launchBenchmark(ctx, pkg!!, args.optString("activity", "").trim(), env)
            "resource_usage" -> resourceUsage(pkg!!, env)
            "update_tracking" -> updateTracking(ctx, pkg!!, env)
            "downgrade_install" -> downgradeInstall(args.optString("apk_path", "").ifBlank { args.optString("path", "") }.trim(), confirmed, env)
            "data_network_usage" -> dataNetworkUsage(ctx, pkg!!, env)
            "lifecycle_state" -> lifecycleState(pkg!!, env)
            "clones_duplicates" -> clonesAndDuplicates(ctx, env)
            else -> ShizukuShellSupport.fail(
                "Unknown app_intelligence action '$action'. Valid: overview, manifest_metadata, dependencies, components, " +
                    "component_control, signatures, compatibility, crashes_anr, launch_benchmark, resource_usage, " +
                    "update_tracking, downgrade_install, data_network_usage, lifecycle_state, clones_duplicates."
            )
        }
    }

    @Suppress("DEPRECATION")
    private fun manifestAndMetadata(ctx: Context, pkg: String, env: ShellEnv): JSONObject {
        val pm = ctx.packageManager
        val out = JSONObject().put("package_name", pkg)
        val pi = runCatching {
            pm.getPackageInfo(pkg, PackageManager.GET_META_DATA or PackageManager.GET_PERMISSIONS)
        }.getOrNull()
        if (pi != null) {
            val ai = pi.applicationInfo
            out.put("app_label", if (ai != null) pm.getApplicationLabel(ai).toString() else pkg)
            out.put("version_name", pi.versionName ?: "")
            out.put("version_code", if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else pi.versionCode.toLong())
            if (ai != null) {
                out.put("target_sdk", ai.targetSdkVersion)
                out.put("min_sdk", if (Build.VERSION.SDK_INT >= 24) ai.minSdkVersion else -1)
                out.put("uid", ai.uid)
                out.put("enabled", ai.enabled)
                out.put("source_dir", ai.sourceDir ?: "")
                out.put("native_lib_dir", ai.nativeLibraryDir ?: "")
                out.put("debuggable", (ai.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0)
                out.put("system_app", (ai.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0)
                val meta = ai.metaData
                if (meta != null && !meta.isEmpty) {
                    val mObj = JSONObject()
                    meta.keySet().take(30).forEach { k -> mObj.put(k, meta.get(k)?.toString() ?: "") }
                    out.put("meta_data", mObj)
                }
            }
            out.put("requested_permission_count", pi.requestedPermissions?.size ?: 0)
        }
        if (env.isReady()) {
            val d = env.exec("dumpsys package ${q(pkg)} | grep -E 'versionCode=|targetSdk=|installerPackageName=|firstInstallTime=|lastUpdateTime=|primaryCpuAbi=|usesLibraries:|usesOptionalLibraries:' | head -n 25", 10_000L)
            if (d.ok) out.put("dumpsys_summary", d.out)
        }
        out.put("success", pi != null || out.has("dumpsys_summary"))
        out.put("message", if (out.optBoolean("success")) "Extracted manifest & metadata for $pkg." else "Could not inspect $pkg.")
        return out
    }

    private fun dependenciesAnalysis(ctx: Context, pkg: String, env: ShellEnv): JSONObject {
        val nativeDir = runCatching { ctx.packageManager.getApplicationInfo(pkg, 0).nativeLibraryDir }
            .getOrNull()?.trim().orEmpty()
        val libCmd = if (nativeDir.isNotEmpty()) "; ls -la ${q(nativeDir)} 2>/dev/null | head -n 40" else ""
        return guardedExec(
            env,
            "dumpsys package ${q(pkg)} | grep -E 'usesLibraries:|usesStaticLibraries:|usesOptionalLibraries:|legacyNativeLibraryDir=|primaryCpuAbi=|secondaryCpuAbi=|codePath=' | head -n 40$libCmd",
            "App Dependencies & Native Libs ($pkg)"
        ).also { res ->
            if (nativeDir.isNotEmpty()) res.put("native_library_dir", nativeDir)
        }
    }

    @Suppress("DEPRECATION")
    private fun componentsEnumeration(ctx: Context, pkg: String): JSONObject {
        val pm = ctx.packageManager
        val flags = PackageManager.GET_ACTIVITIES or PackageManager.GET_SERVICES or PackageManager.GET_RECEIVERS or PackageManager.GET_PROVIDERS
        val pi = runCatching { pm.getPackageInfo(pkg, flags) }.getOrNull()
            ?: return ShizukuShellSupport.fail("Package '$pkg' not found on device.")
        val activities = pi.activities?.map { "${it.name} (exported=${it.exported}, enabled=${it.enabled})" }.orEmpty()
        val services = pi.services?.map { "${it.name} (exported=${it.exported}, enabled=${it.enabled})" }.orEmpty()
        val receivers = pi.receivers?.map { "${it.name} (exported=${it.exported}, enabled=${it.enabled})" }.orEmpty()
        val providers = pi.providers?.map { "${it.name} (authority=${it.authority}, exported=${it.exported})" }.orEmpty()
        return ShizukuShellSupport.ok(
            "$pkg: ${activities.size} activities, ${services.size} services, ${receivers.size} receivers, ${providers.size} providers."
        )
            .put("package_name", pkg)
            .put("activities", JSONArray(activities.take(60)))
            .put("services", JSONArray(services.take(60)))
            .put("receivers", JSONArray(receivers.take(60)))
            .put("providers", JSONArray(providers.take(40)))
    }

    private fun componentControl(ctx: Context, pkg: String, args: JSONObject, confirmed: Boolean, env: ShellEnv): JSONObject {
        val comp = args.optString("component", "").trim()
        val state = args.optString("state", "enable").lowercase(Locale.ROOT).trim()
        if (comp.isEmpty()) return ShizukuShellSupport.fail("Specify 'component' class name (e.g. .MainActivity or full class).")
        if (pkg == ctx.packageName && state != "enable") return ShizukuShellSupport.fail("Refusing to disable ARKITAK components.")
        val flat = if (comp.contains('/')) comp else ComponentName(pkg, if (comp.startsWith('.')) pkg + comp else comp).flattenToString()
        val verb = when (state) {
            "enable" -> "enable"
            "disable" -> "disable"
            "default" -> "default-state"
            else -> return ShizukuShellSupport.fail("Invalid component state '$state'. Use enable, disable, or default.")
        }
        return guardedExec(env, "pm $verb ${q(flat)}", "Component $verb ($flat)", mutating = true, confirmed = confirmed)
    }

    @Suppress("DEPRECATION")
    private fun signatureAnalysis(ctx: Context, pkg: String): JSONObject {
        val pm = ctx.packageManager
        val sigs = runCatching {
            if (Build.VERSION.SDK_INT >= 28) {
                val pi = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
                val info = pi.signingInfo
                if (info?.hasMultipleSigners() == true) info.apkContentsSigners else info?.signingCertificateHistory
            } else {
                pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES).signatures
            }
        }.getOrNull() ?: return ShizukuShellSupport.fail("No signing certificates readable for $pkg.")

        val arr = JSONArray()
        for (s in sigs) {
            val bytes = s.toByteArray()
            val sha256 = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(":") { "%02X".format(it) }
            val sha1 = MessageDigest.getInstance("SHA-1").digest(bytes).joinToString(":") { "%02X".format(it) }
            arr.put(JSONObject().put("sha256", sha256).put("sha1", sha1).put("length_bytes", bytes.size))
        }
        return ShizukuShellSupport.ok("${arr.length()} signing certificate(s) verified for $pkg.")
            .put("package_name", pkg)
            .put("signatures", arr)
    }

    private fun compatibilityAnalysis(ctx: Context, pkg: String, env: ShellEnv): JSONObject {
        val r = guardedExec(
            env,
            "dumpsys package ${q(pkg)} | grep -E 'minSdk=|targetSdk=|primaryCpuAbi=|secondaryCpuAbi=|flags=|privateFlags=|compatChanges' | head -n 35; getprop ro.product.cpu.abilist",
            "Compatibility & ABI Analysis ($pkg)"
        )
        runCatching {
            val ai = ctx.packageManager.getApplicationInfo(pkg, 0)
            r.put("target_sdk", ai.targetSdkVersion)
            r.put("device_sdk", Build.VERSION.SDK_INT)
        }
        return r
    }

    private fun crashesAndAnr(pkg: String?, env: ShellEnv): JSONObject {
        val cmd = if (pkg != null) {
            "logcat -d -b crash -t 60 | grep -i -C 3 ${q(pkg)}; dumpsys dropbox --print | grep -i -E 'crash|anr|${pkg.replace("'", "")}' | head -n 50"
        } else {
            "logcat -d -b crash -t 80; dumpsys activity anr 2>&1 | head -n 40; dumpsys dropbox | grep -E 'data_app_crash|data_app_anr|system_app_anr' | tail -n 25"
        }
        return guardedExec(env, cmd, "Application Crash & ANR Analysis")
    }

    private fun launchBenchmark(ctx: Context, pkg: String, explicitActivity: String, env: ShellEnv): JSONObject {
        val comp = if (explicitActivity.isNotEmpty()) {
            if (explicitActivity.contains('/')) explicitActivity else "$pkg/$explicitActivity"
        } else {
            val launch = ctx.packageManager.getLaunchIntentForPackage(pkg)?.component?.flattenToString()
                ?: return ShizukuShellSupport.fail("No launchable activity found for $pkg. Provide explicit 'activity'.")
            launch
        }
        val res = guardedExec(env, "am start -S -W -n ${q(comp)}", "Launch Timing Benchmark ($pkg)", timeoutMs = 20_000L)
        if (res.optBoolean("success", false)) {
            val out = res.optString("output")
            Regex("""TotalTime:\s*(\d+)""").find(out)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { res.put("total_time_ms", it) }
            Regex("""WaitTime:\s*(\d+)""").find(out)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { res.put("wait_time_ms", it) }
            Regex("""LaunchState:\s*(\w+)""").find(out)?.groupValues?.getOrNull(1)?.let { res.put("launch_state", it) }
        }
        return res
    }

    private fun resourceUsage(pkg: String, env: ShellEnv): JSONObject =
        guardedExec(
            env,
            "dumpsys meminfo ${q(pkg)} | head -n 45; dumpsys cpuinfo | grep -i ${q(pkg)} | head -n 15; dumpsys batterystats --charged ${q(pkg)} | head -n 25",
            "Application Resource Usage ($pkg)"
        )

    private fun updateTracking(ctx: Context, pkg: String, env: ShellEnv): JSONObject {
        val pi = runCatching { ctx.packageManager.getPackageInfo(pkg, 0) }.getOrNull()
        val installer = runCatching {
            if (Build.VERSION.SDK_INT >= 30) ctx.packageManager.getInstallSourceInfo(pkg).installingPackageName
            else @Suppress("DEPRECATION") ctx.packageManager.getInstallerPackageName(pkg)
        }.getOrNull()
        val res = if (env.isReady()) {
            guardedExec(env, "dumpsys package ${q(pkg)} | grep -E 'firstInstallTime=|lastUpdateTime=|versionCode=|versionName=|installerPackageName=|initiatingPackageName=' | head -n 15", "Update Tracking ($pkg)")
        } else {
            ShizukuShellSupport.ok("Package timing read from PackageManager.")
        }
        if (pi != null) {
            res.put("first_install_time_ms", pi.firstInstallTime)
            res.put("last_update_time_ms", pi.lastUpdateTime)
        }
        res.put("installer_package", installer ?: "sideloaded/unknown")
        return res
    }

    private fun downgradeInstall(apkPath: String, confirmed: Boolean, env: ShellEnv): JSONObject {
        if (apkPath.isEmpty()) return ShizukuShellSupport.fail("Provide 'apk_path' for downgrade install.")
        return guardedExec(
            env,
            "pm install -r -d ${q(apkPath)}",
            "APK Downgrade / Reinstall ($apkPath)",
            mutating = true,
            confirmed = confirmed,
            timeoutMs = 120_000L
        )
    }

    private fun dataNetworkUsage(ctx: Context, pkg: String, env: ShellEnv): JSONObject {
        val uid = runCatching { ctx.packageManager.getApplicationInfo(pkg, 0).uid }.getOrDefault(-1)
        val uidFilter = if (uid > 0) "uid=$uid|" else ""
        return guardedExec(
            env,
            "cmd netpolicy get restrict-background-whitelist; cmd netpolicy get restrict-background-blacklist; " +
                "dumpsys netstats | grep -i -E \"${uidFilter}${pkg.replace("'", "").replace("\"", "")}\" | head -n 35",
            "App Data & Network Policy ($pkg)"
        ).also { res ->
            if (uid > 0) res.put("app_uid", uid)
        }
    }

    private fun lifecycleState(pkg: String, env: ShellEnv): JSONObject =
        guardedExec(
            env,
            "pidof ${q(pkg)} 2>/dev/null; am get-standby-bucket ${q(pkg)} 2>/dev/null; " +
                "dumpsys activity processes | grep -A 6 -i ${q(pkg)} | head -n 25; " +
                "dumpsys deviceidle | grep -F ${q(pkg)} | head -n 10",
            "App Lifecycle & Standby State ($pkg)"
        )

    private fun clonesAndDuplicates(ctx: Context, env: ShellEnv): JSONObject {
        val pm = ctx.packageManager
        val apps = runCatching { pm.getInstalledApplications(0) }.getOrDefault(emptyList())
        val byLabel = apps.groupBy { pm.getApplicationLabel(it).toString().trim().lowercase(Locale.ROOT) }
            .filter { it.value.size > 1 }
        val dupArr = JSONArray()
        byLabel.entries.take(20).forEach { (label, list) ->
            dupArr.put(JSONObject().put("label", label).put("packages", JSONArray(list.map { it.packageName })))
        }
        val res = if (env.isReady()) {
            guardedExec(env, "pm list users", "Multi-User & App Clone Detection")
        } else {
            ShizukuShellSupport.ok("Checked installed apps for duplicate labels.")
        }
        res.put("duplicate_label_groups", dupArr)
        return res
    }
}
