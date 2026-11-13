package com.jarvis.assistant.util

import android.util.Log
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Minimal root helper. Only used for a fixed whitelist of device settings (see [DeviceControl]) and
 * read-only diagnostics. It never runs commands that come from the AI model.
 */
object RootShell {

    private const val TAG = "RootShell"

    @Volatile
    private var accessCached: Boolean? = null

    /** Cheap check: is an su binary present? (does not show a root-grant prompt) */
    fun looksRooted(): Boolean {
        val paths = listOf(
            "/system/bin/su", "/system/xbin/su", "/sbin/su", "/su/bin/su",
            "/system/sbin/su", "/vendor/bin/su", "/data/adb/magisk", "/data/adb/ksu"
        )
        return paths.any { try { File(it).exists() } catch (_: Exception) { false } }
    }

    /** Real check: can we actually run a command as root? (may show the root-grant prompt once) */
    fun hasRootAccess(): Boolean {
        accessCached?.let { return it }
        if (!looksRooted()) {
            accessCached = false
            return false
        }
        val out = run("id", 8_000L)
        val ok = out != null && out.contains("uid=0")
        accessCached = ok
        return ok
    }

    /** Runs one command as root. Returns combined output, or null when it could not run / timed out. */
    fun run(command: String, timeoutMs: Long = 6_000L): String? {
        return try {
            val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
            val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                process.destroyForcibly()
                Log.w(TAG, "Root command timed out")
                return null
            }
            process.inputStream.bufferedReader().readText().trim()
        } catch (e: Exception) {
            Log.w(TAG, "Root command failed: ${e.message}")
            null
        }
    }
}
