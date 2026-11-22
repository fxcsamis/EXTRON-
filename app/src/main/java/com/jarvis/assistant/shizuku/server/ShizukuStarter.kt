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

    /**
     * Fast O(1) cleanup of previous server instances (< 10ms) without EVER using `pkill -f`
     * (which would SIGKILL the outer `sh -c` shell) and without spawning thousands of
     * per-PID subshells scanning `/proc/[0-9]*` (which stalls ADB shell streams past timeout).
     */
    internal fun buildCleanupSnippet(): String {
        val niceName = ServerConstants.SERVER_NICE_NAME
        val mainSimple = ArkitakShizukuServerMain::class.java.simpleName
        return "PID_FILE=\"/data/local/tmp/arkitak_shizuku_\$(id -u).pid\"; " +
            "if [ -f \"\$PID_FILE\" ]; then " +
            "OLD_PID=\$(cat \"\$PID_FILE\" 2>/dev/null); " +
            "if [ -n \"\$OLD_PID\" ] && [ \"\$OLD_PID\" != \"\$\$\" ] && [ \"\$OLD_PID\" != \"\$PPID\" ]; then " +
            "case \"\$(cat /proc/\$OLD_PID/comm 2>/dev/null)\" in " +
            "$niceName|app_process*|main) kill -9 \"\$OLD_PID\" 2>/dev/null || true;; " +
            "esac; fi; fi; " +
            "for p in \$(pidof $niceName 2>/dev/null); do " +
            "[ \"\$p\" != \"\$\$\" ] && [ \"\$p\" != \"\$PPID\" ] && kill -9 \"\$p\" 2>/dev/null || true; " +
            "done; " +
            ": \"cleanup_$mainSimple\""
    }

    fun buildLaunchCommand(context: Context): String {
        val pkg = context.packageName
        val primaryApk = context.applicationInfo.sourceDir.orEmpty()
        val classpath = buildClasspath(context).ifBlank { primaryApk }
        val hostUserId = Process.myUid() / 100_000
        val appProcess = if (Process.is64Bit()) {
            File("/system/bin/app_process64").takeIf { it.exists() }?.absolutePath ?: "/system/bin/app_process"
        } else {
            File("/system/bin/app_process32").takeIf { it.exists() }?.absolutePath ?: "/system/bin/app_process"
        }
        val escapedApk = primaryApk.replace("'", "'\\''")
        val escapedCp = classpath.replace("'", "'\\''")
        val mainClass = ArkitakShizukuServerMain::class.java.name
        val launchArgs = "env CLASSPATH='$escapedCp' $appProcess /system/bin " +
            "--nice-name=${ServerConstants.SERVER_NICE_NAME} " +
            "$mainClass $pkg '$escapedApk' $hostUserId"

        return "LOG_FILE=\"/data/local/tmp/arkitak_shizuku_\$(id -u).log\"; " +
            "${buildCleanupSnippet()}; " +
            "rm -f \"\$PID_FILE\" \"\$LOG_FILE\" 2>/dev/null || true; " +
            "trap '' HUP; " +
            "((if command -v setsid >/dev/null 2>&1; then exec setsid $launchArgs; " +
            "else exec nohup $launchArgs; fi) </dev/null >\"\$LOG_FILE\" 2>&1 & " +
            "echo \$! >\"\$PID_FILE\" 2>/dev/null || true); " +
            "(sleep 0.4 2>/dev/null || sleep 1); " +
            "PID=\$(cat \"\$PID_FILE\" 2>/dev/null); " +
            "ALIVE_PIDS=\$(pidof ${ServerConstants.SERVER_NICE_NAME} 2>/dev/null); " +
            "if [ -n \"\$ALIVE_PIDS\" ] || ([ -n \"\$PID\" ] && kill -0 \"\$PID\" 2>/dev/null); then " +
            "echo LAUNCH_OK pid=\${PID:-none} active=\$ALIVE_PIDS; " +
            "else echo LAUNCH_EXITED pid=\${PID:-none}; tail -n 30 \"\$LOG_FILE\" 2>/dev/null || true; fi; " +
            "echo LAUNCHED"
    }

    fun startViaAdb(context: Context, host: String, port: Int): ServerLaunchResult {
        val prefs = context.getSharedPreferences("arkitak_shizuku_adb", Context.MODE_PRIVATE)
        val key = AdbKey.getOrCreate(PreferenceAdbKeyStore(prefs), "ARKITAK")
        val cmd = buildLaunchCommand(context)
        var lastStage = "init"
        val partial = java.io.ByteArrayOutputStream()
        return try {
            val out = AdbClient(host, port, key).use { client ->
                lastStage = "connect"
                client.connect(10_000)
                lastStage = client.currentStage()
                try {
                    client.shellCommand(cmd, readTimeoutMs = 20_000) { chunk ->
                        partial.write(chunk)
                    }
                    partial.toString(Charsets.UTF_8.name())
                } catch (streamErr: Throwable) {
                    lastStage = client.currentStage()
                    val collected = partial.toString(Charsets.UTF_8.name())
                    if (collected.contains("LAUNCH_OK")) {
                        collected
                    } else {
                        throw streamErr
                    }
                }
            }
            val spawned = out.contains("LAUNCH_OK")
            if (!spawned) {
                val cleanOut = out.trim().ifBlank { "Shell terminated before starting Shizuku server process." }
                return ServerLaunchResult(
                    launched = false,
                    binderVerified = false,
                    uid = -1,
                    message = "Shizuku server process exited on launch: ${cleanOut.take(320)}",
                    output = out
                )
            }

            val verified = waitForBinder(timeoutMs = 10_000L)
            val uid = if (verified) runCatching { Shizuku.getUid() }.getOrDefault(-1) else -1
            if (verified) {
                ServerLaunchResult(true, true, uid, "Shizuku server connected over Wireless ADB (UID $uid).", out)
            } else {
                val diagTail = runCatching {
                    AdbClient(host, port, key).use { c2 ->
                        c2.connect(5_000)
                        c2.execCollect(
                            "echo pids=\$(pidof ${ServerConstants.SERVER_NICE_NAME} 2>/dev/null); " +
                                "tail -n 30 /data/local/tmp/arkitak_shizuku_\$(id -u).log 2>/dev/null || true",
                            readTimeoutMs = 8_000
                        )
                    }.trim()
                }.getOrDefault("")
                val detailSuffix = if (diagTail.isNotBlank()) " Server log: ${diagTail.take(320)}" else ""
                ServerLaunchResult(
                    launched = true,
                    binderVerified = false,
                    uid = uid,
                    message = "Server process launched, but Binder did not respond yet.$detailSuffix",
                    output = out + if (diagTail.isNotBlank()) "\n$diagTail" else ""
                )
            }
        } catch (t: Throwable) {
            Log.w(TAG, "startViaAdb($host:$port) failed at $lastStage: ${t.message}")
            ServerLaunchResult(
                false,
                false,
                -1,
                "ADB server start failed ($lastStage): ${t.message ?: t.javaClass.simpleName}"
            )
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
        if (try { Shizuku.pingBinder() } catch (_: Throwable) { false }) return true
        val latch = java.util.concurrent.CountDownLatch(1)
        val listener = Shizuku.OnBinderReceivedListener {
            if (try { Shizuku.pingBinder() } catch (_: Throwable) { false }) {
                latch.countDown()
            }
        }
        runCatching { Shizuku.addBinderReceivedListener(listener) }
        try {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                if (try { Shizuku.pingBinder() } catch (_: Throwable) { false }) return true
                val slice = (deadline - System.currentTimeMillis()).coerceIn(1L, 80L)
                if (latch.await(slice, TimeUnit.MILLISECONDS)) {
                    if (try { Shizuku.pingBinder() } catch (_: Throwable) { false }) return true
                }
            }
            return false
        } finally {
            runCatching { Shizuku.removeBinderReceivedListener(listener) }
        }
    }
}
