package com.jarvis.assistant.shizuku.tools

import android.content.Context
import com.jarvis.assistant.shizuku.tools.ShizukuShellSupport.guardedExec
import com.jarvis.assistant.shizuku.tools.ShizukuShellSupport.q
import com.jarvis.assistant.shizuku.tools.ShizukuShellSupport.resolvePackage
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Categories 6 & 7: Storage/Filesystem Intelligence & Network/Socket Intelligence.
 * Covers storage mounts/`df`/diskstats, large files search, SHA-256 duplicate finder & file integrity hashes,
 * app storage footprint (`dumpsys diskstats`), APK binary extraction/backup, cache cleanup advice/trim,
 * interfaces/Wi-Fi RSSI/routes/DNS/VPN/proxy overview, open sockets, ping/DNS check, and netpolicy control.
 */
object ShizukuStorageNetworkEngine {

    fun handle(ctx: Context, args: JSONObject, env: ShellEnv = LiveShellEnv): JSONObject {
        val action = args.optString("action", "storage_overview").lowercase(Locale.ROOT).trim()
        val path = args.optString("path", "/sdcard").trim().ifEmpty { "/sdcard" }
        val confirmed = args.optBoolean("confirmed", false)

        return when (action) {
            "storage_overview" -> guardedExec(
                env,
                "df -h /data /sdcard /storage/emulated 2>/dev/null | head -n 20; dumpsys diskstats | head -n 45; dumpsys storaged | head -n 20",
                "Storage Mounts & Disk Statistics"
            )
            "find_large_files" -> {
                val minMb = args.optInt("min_mb", 50).coerceIn(1, 10_000)
                if (path.contains("..")) return ShizukuShellSupport.fail("Invalid path.")
                guardedExec(
                    env,
                    "find ${q(path)} -type f -size +${minMb}M -exec ls -lh {} + 2>/dev/null | sort -k5 -hr | head -n 40",
                    "Large Files (> ${minMb}MB in $path)"
                )
            }
            "find_duplicates" -> findDuplicates(path, env)
            "file_integrity" -> {
                val targetFile = args.optString("path", "").trim()
                if (targetFile.isEmpty() || targetFile.contains("..")) return ShizukuShellSupport.fail("Provide a valid file 'path'.")
                guardedExec(env, "sha256sum ${q(targetFile)} && stat -c '%n|%s|%y|%a' ${q(targetFile)}", "SHA-256 & File Integrity ($targetFile)")
            }
            "app_storage_footprint" -> {
                val rawPkg = args.optString("package", "").trim()
                if (rawPkg.isNotEmpty()) {
                    val (pkg, err) = resolvePackage(ctx, rawPkg)
                    if (pkg == null) return ShizukuShellSupport.fail(err ?: "Package not found.")
                    guardedExec(env, "dumpsys diskstats | grep -i -E 'Data|Cache|${pkg.replace("'", "")}' | head -n 25; pm path ${q(pkg)}", "App Storage Footprint ($pkg)")
                } else {
                    guardedExec(env, "dumpsys diskstats | grep -A 15 'Package Names:' | head -n 35", "Top App Storage Footprints")
                }
            }
            "apk_backup" -> backupApk(ctx, args, env)
            "cleanup_recommendations" -> cleanupRecommendations(args, confirmed, env)
            "network_overview" -> guardedExec(
                env,
                "ip addr show | grep -E '^[0-9]+:|inet ' | head -n 35; " +
                    "ip route show | head -n 15; " +
                    "settings get global private_dns_mode; settings get global private_dns_specifier; settings get global http_proxy; " +
                    "dumpsys wifi | grep -E 'mWifiInfo|RSSI|LinkSpeed|SSID' | head -n 10; " +
                    "dumpsys connectivity | grep -E 'NetworkAgentInfo|VPN|VALIDATED|DnsAddresses' | head -n 25",
                "Network, Wi-Fi, Routes, DNS & VPN Overview"
            )
            "open_sockets" -> guardedExec(
                env,
                "ss -tulnap 2>/dev/null | head -n 60 || (cat /proc/net/tcp /proc/net/tcp6 /proc/net/udp 2>/dev/null | head -n 60)",
                "Active Open Sockets & Listening Ports"
            )
            "network_test" -> {
                val host = args.optString("host", "1.1.1.1").trim().ifEmpty { "1.1.1.1" }
                if (!host.all { it.isLetterOrDigit() || it == '.' || it == '-' || it == ':' }) {
                    return ShizukuShellSupport.fail("Invalid hostname or IP '$host'.")
                }
                guardedExec(
                    env,
                    "ping -c 3 -W 2 ${q(host)} 2>&1; getprop net.dns1; getprop net.dns2",
                    "Network Reachability Test ($host)"
                )
            }
            "network_policy" -> networkPolicy(ctx, args, confirmed, env)
            else -> ShizukuShellSupport.fail(
                "Unknown storage_network action '$action'. Valid: storage_overview, find_large_files, find_duplicates, " +
                    "file_integrity, app_storage_footprint, apk_backup, cleanup_recommendations, network_overview, " +
                    "open_sockets, network_test, network_policy."
            )
        }
    }

    private fun findDuplicates(dirPath: String, env: ShellEnv): JSONObject {
        if (dirPath.contains("..")) return ShizukuShellSupport.fail("Invalid directory path.")
        val res = guardedExec(
            env,
            "find ${q(dirPath)} -type f -size +100k -exec sha256sum {} + 2>/dev/null | sort | uniq -w64 -D | head -n 60",
            "Duplicate File Hash Scan ($dirPath)",
            timeoutMs = 25_000L
        )
        if (res.optBoolean("success", false)) {
            val groups = LinkedHashMap<String, MutableList<String>>()
            res.optString("output").lineSequence().forEach { line ->
                val parts = line.trim().split(Regex("\\s+"), limit = 2)
                if (parts.size == 2) groups.getOrPut(parts[0]) { mutableListOf() }.add(parts[1])
            }
            val arr = JSONArray()
            groups.filter { it.value.size > 1 }.forEach { (hash, files) ->
                arr.put(JSONObject().put("sha256", hash).put("files", JSONArray(files)))
            }
            res.put("duplicate_groups", arr)
            res.put("duplicate_group_count", arr.length())
        }
        return res
    }

    private fun backupApk(ctx: Context, args: JSONObject, env: ShellEnv): JSONObject {
        val raw = args.optString("package", "").trim()
        val (pkg, err) = resolvePackage(ctx, raw)
        if (pkg == null) return ShizukuShellSupport.fail(err ?: "Specify 'package' to backup APK.")
        val destDir = args.optString("dest_dir", "/sdcard/Download/ARKITAK_Backups").trim()
        if (destDir.contains("..")) return ShizukuShellSupport.fail("Invalid destination folder.")
        var srcApk = runCatching { ctx.packageManager.getApplicationInfo(pkg, 0).sourceDir }.getOrNull()?.trim().orEmpty()
        if (srcApk.isEmpty() && env.isReady()) {
            val pmPath = env.exec("pm path ${q(pkg)}", 8_000L)
            if (pmPath.ok) {
                srcApk = pmPath.out.lineSequence()
                    .map { it.trim().removePrefix("package:") }
                    .firstOrNull { it.isNotEmpty() }
                    .orEmpty()
            }
        }
        if (srcApk.isEmpty()) return ShizukuShellSupport.fail("Could not resolve APK path for $pkg.")
        val destApk = "$destDir/$pkg.apk"
        val cmd = "mkdir -p ${q(destDir)} && cp ${q(srcApk)} ${q(destApk)} && sha256sum ${q(destApk)}"
        return guardedExec(env, cmd, "Backup base.apk for $pkg").also { res ->
            res.put("source_apk", srcApk)
            res.put("backup_path", destApk)
        }
    }

    private fun cleanupRecommendations(args: JSONObject, confirmed: Boolean, env: ShellEnv): JSONObject {
        val doTrim = args.optBoolean("trim_caches", false)
        return if (doTrim) {
            val targetSize = args.optString("desired_free", "500M").trim()
            guardedExec(env, "pm trim-caches ${q(targetSize)}", "Trim App Caches ($targetSize)", mutating = true, confirmed = confirmed)
        } else {
            guardedExec(
                env,
                "find /sdcard/Download /sdcard/Android/data -type f -size +25M -exec ls -lh {} + 2>/dev/null | head -n 25; df -h /data /sdcard 2>/dev/null",
                "Storage Cleanup Inspection (no files deleted)"
            )
        }
    }

    private fun networkPolicy(ctx: Context, args: JSONObject, confirmed: Boolean, env: ShellEnv): JSONObject {
        val op = args.optString("operation", "inspect").lowercase(Locale.ROOT).trim()
        if (op == "inspect" || op.isEmpty()) {
            return guardedExec(
                env,
                "cmd netpolicy get restrict-background; cmd netpolicy list wifi-networks; " +
                    "cmd netpolicy get restrict-background-whitelist; cmd netpolicy get restrict-background-blacklist",
                "Network Policy Inspection"
            )
        }
        val rawPkg = args.optString("package", "").trim()
        val (pkg, err) = resolvePackage(ctx, rawPkg)
        if (pkg == null) return ShizukuShellSupport.fail(err ?: "Specify package.")
        if (pkg == ctx.packageName && op == "restrict_bg") return ShizukuShellSupport.fail("Refusing to restrict ARKITAK's own background network.")
        val uid = runCatching { ctx.packageManager.getApplicationInfo(pkg, 0).uid }.getOrDefault(-1)
        if (uid <= 0) return ShizukuShellSupport.fail("Could not determine numeric UID for $pkg.")
        val cmd = when (op) {
            "restrict_bg" -> "cmd netpolicy add restrict-background-blacklist $uid"
            "allow_bg" -> "cmd netpolicy add restrict-background-whitelist $uid"
            "clear_bg" -> "cmd netpolicy remove restrict-background-blacklist $uid; cmd netpolicy remove restrict-background-whitelist $uid"
            else -> return ShizukuShellSupport.fail("Invalid network_policy operation '$op'. Use inspect, restrict_bg, allow_bg, or clear_bg.")
        }
        return guardedExec(env, cmd, "Network Policy ($op for $pkg)", mutating = true, confirmed = confirmed)
    }
}
