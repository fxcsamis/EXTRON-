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

    fun buildLaunchCommand(context: Context): String {
        val pkg = context.packageName
        val apk = context.applicationInfo.sourceDir
        val appProcess = if (Process.is64Bit()) {
            File("/system/bin/app_process64").takeIf { it.exists() }?.absolutePath ?: "/system/bin/app_process"
        } else {
            File("/system/bin/app_process32").takeIf { it.exists() }?.absolutePath ?: "/system/bin/app_process"
        }
        val escapedApk = apk.replace("'", "'\\''")
        val launchArgs = "env CLASSPATH='$escapedApk' $appProcess /system/bin " +
            "--nice-name=${ServerConstants.SERVER_NICE_NAME} " +
            "${ArkitakShizukuServerMain::class.java.name} $pkg '$escapedApk'"
        return "pkill -f '${ArkitakShizukuServerMain::class.java.name}' 2>/dev/null || true; " +
            "trap '' HUP; " +
            "(if command -v setsid >/dev/null 2>&1; then exec setsid $launchArgs; " +
            "else exec nohup $launchArgs; fi) " +
            "</dev/null >${ServerConstants.SERVER_LOG_PATH} 2>&1 & " +
            "sleep 1; echo LAUNCHED"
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
            val verified = waitForBinder(timeoutMs = 7_000L)
            val uid = if (verified) runCatching { Shizuku.getUid() }.getOrDefault(-1) else -1
            if (verified) {
                ServerLaunchResult(true, true, uid, "Shizuku server started over Wireless ADB (UID $uid).", out)
            } else {
                ServerLaunchResult(true, false, uid, "Server process launched over ADB, waiting for Binder handshake.", out)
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
            if (!finished || proc.exitValue() != 0) {
                ServerLaunchResult(false, false, -1, "Root launch declined or failed (exit=${if (finished) proc.exitValue() else -1}).", out)
            } else {
                val verified = waitForBinder(7_000L)
                val uid = if (verified) runCatching { Shizuku.getUid() }.getOrDefault(-1) else -1
                ServerLaunchResult(
                    launched = true,
                    binderVerified = verified,
                    uid = uid,
                    message = if (verified) "Shizuku server started with Root access (UID $uid)." else "Root process spawned, waiting for Binder confirmation.",
                    output = out
                )
            }
        } catch (t: Throwable) {
            ServerLaunchResult(false, false, -1, "Root launch error: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    fun waitForBinder(timeoutMs: Long = 6_000L): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val alive = try { Shizuku.pingBinder() } catch (_: Throwable) { false }
            if (alive) return true
            try { Thread.sleep(120L) } catch (_: InterruptedException) { break }
        }
        return false
    }
}
