package com.jarvis.assistant.shizuku.server

import android.content.Context
import android.os.Process
import android.util.Log
import com.jarvis.assistant.shizuku.adb.AdbClient
import com.jarvis.assistant.shizuku.adb.AdbKey
import com.jarvis.assistant.shizuku.adb.PreferenceAdbKeyStore
import rikka.shizuku.Shizuku
import java.io.File
import java.util.concurrent.TimeUnit

data class ServerLaunchResult(
    val launched: Boolean,
    val binderVerified: Boolean,
    val uid: Int,
    val message: String,
    val output: String = ""
)

/**
 * Builds and executes the Shizuku server launch script via Wireless ADB or Root,
 * then waits for genuine Shizuku Binder confirmation (`Shizuku.pingBinder()`).
 */
object ShizukuStarter {
    private const val TAG = "ShizukuStarter"

    fun buildClasspath(context: Context): String {
        val ai = context.applicationInfo
        val apks = ArrayList<String>(4)
        ai.sourceDir?.takeIf { it.isNotBlank() }?.let { apks.add(it) }
        ai.splitSourceDirs?.forEach { split ->
            if (!split.isNullOrBlank() && split !in apks) apks.add(split)
        }
        return apks.joinToString(":")
    }

    fun buildLaunchCommand(context: Context): String {
        val pkg = context.packageName
        val primaryApk = context.applicationInfo.sourceDir.orEmpty()
        val classpath = buildClasspath(context).ifBlank { primaryApk }
        val appProcess = if (Process.is64Bit()) {
            File("/system/bin/app_process64").takeIf { it.exists() }?.absolutePath ?: "/system/bin/app_process"
        } else {
            File("/system/bin/app_process32").takeIf { it.exists() }?.absolutePath ?: "/system/bin/app_process"
        }
        val escapedApk = primaryApk.replace("'", "'\\''")
        val escapedCp = classpath.replace("'", "'\\''")
        val mainClass = ArkitakShizukuServerMain::class.java.name
        // Character-class bracket '[A]' ensures pkill -f never matches this outer `sh -c "..."` command line!
        val bracketedMain = if (mainClass.startsWith("com.")) "[c]${mainClass.removePrefix("c")}" else mainClass
        val launchArgs = "env CLASSPATH='$escapedCp' $appProcess /system/bin " +
            "--nice-name=${ServerConstants.SERVER_NICE_NAME} " +
            "$mainClass $pkg '$escapedApk'"

        return "LOG_FILE=\"/data/local/tmp/arkitak_shizuku_\$(id -u).log\"; " +
            "for p in \$(pidof ${ServerConstants.SERVER_NICE_NAME} 2>/dev/null); do [ \"\$p\" != \"\$\$\" ] && kill -9 \"\$p\" 2>/dev/null || true; done; " +
            "pkill -9 -f '$bracketedMain' 2>/dev/null || true; " +
            "rm -f \"\$LOG_FILE\" 2>/dev/null || true; " +
            "trap '' HUP; " +
            "(if command -v setsid >/dev/null 2>&1; then exec setsid $launchArgs; " +
            "else exec nohup $launchArgs; fi) " +
            "</dev/null >\"\$LOG_FILE\" 2>&1 & " +
            "PID=\$!; sleep 1; " +
            "if kill -0 \$PID 2>/dev/null; then echo LAUNCH_OK pid=\$PID; " +
            "else echo LAUNCH_EXITED pid=\$PID; tail -n 20 \"\$LOG_FILE\" 2>/dev/null || true; fi; " +
            "echo LAUNCHED"
    }

    fun startViaAdb(context: Context, host: String, port: Int): ServerLaunchResult {
        val prefs = context.getSharedPreferences("arkitak_shizuku_adb", Context.MODE_PRIVATE)
        val key = AdbKey(PreferenceAdbKeyStore(prefs), "ARKITAK")
        val cmd = buildLaunchCommand(context)
        return try {
            val out = AdbClient(host, port, key).use { client ->
                client.connect(10_000)
                client.execCollect(cmd)
            }
            val spawned = out.contains("LAUNCH_OK")
            if (!spawned) {
                val cleanOut = out.trim().ifBlank { "Shell terminated before starting Shizuku server process." }
                return ServerLaunchResult(
                    launched = false,
                    binderVerified = false,
                    uid = -1,
                    message = "Shizuku server process exited on launch: ${cleanOut.take(260)}",
                    output = out
                )
            }

            val verified = waitForBinder(timeoutMs = 9_000L)
            val uid = if (verified) runCatching { Shizuku.getUid() }.getOrDefault(-1) else -1
            if (verified) {
                ServerLaunchResult(true, true, uid, "Shizuku server connected over Wireless ADB (UID $uid).", out)
            } else {
                val diagTail = runCatching {
                    AdbClient(host, port, key).use { c2 ->
                        c2.connect(5_000)
                        c2.execCollect("tail -n 20 /data/local/tmp/arkitak_shizuku_\$(id -u).log 2>/dev/null || true")
                    }.trim()
                }.getOrDefault("")
                val detailSuffix = if (diagTail.isNotBlank()) " Server log: ${diagTail.take(240)}" else ""
                ServerLaunchResult(
                    launched = true,
                    binderVerified = false,
                    uid = uid,
                    message = "Server process launched, but Binder did not respond yet.$detailSuffix",
                    output = out + if (diagTail.isNotBlank()) "\n$diagTail" else ""
                )
            }
        } catch (t: Throwable) {
            Log.w(TAG, "startViaAdb($host:$port) failed: ${t.message}")
            ServerLaunchResult(false, false, -1, "ADB server start failed: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    fun isRootAvailable(): Boolean {
        val paths = listOf("/system/bin/su", "/system/xbin/su", "/sbin/su", "/su/bin/su")
        return paths.any { File(it).exists() }
    }

    fun startViaRoot(context: Context): ServerLaunchResult {
        if (!isRootAvailable()) {
            return ServerLaunchResult(false, false, -1, "Root (su) binary is not present on this device.")
        }
        val cmd = buildLaunchCommand(context)
        return try {
            val proc = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
            val finished = proc.waitFor(12_000L, TimeUnit.MILLISECONDS)
            val out = runCatching { proc.inputStream.bufferedReader().readText() }.getOrDefault("")
            if (!finished || proc.exitValue() != 0 || !out.contains("LAUNCH_OK")) {
                ServerLaunchResult(
                    false,
                    false,
                    -1,
                    "Root launch declined or exited early (exit=${if (finished) proc.exitValue() else -1}): ${out.trim().take(200)}",
                    out
                )
            } else {
                val verified = waitForBinder(9_000L)
                val uid = if (verified) runCatching { Shizuku.getUid() }.getOrDefault(-1) else -1
                ServerLaunchResult(
                    launched = true,
                    binderVerified = verified,
                    uid = uid,
                    message = if (verified) "Shizuku server connected with Root access (UID $uid)." else "Root process spawned, waiting for Binder confirmation.",
                    output = out
                )
            }
        } catch (t: Throwable) {
            ServerLaunchResult(false, false, -1, "Root launch error: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    fun waitForBinder(timeoutMs: Long = 9_000L): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val alive = try { Shizuku.pingBinder() } catch (_: Throwable) { false }
            if (alive) return true
            try { Thread.sleep(120L) } catch (_: InterruptedException) { break }
        }
        return false
    }
}
