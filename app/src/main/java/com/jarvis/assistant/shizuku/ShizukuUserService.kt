package com.jarvis.assistant.shizuku

import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.system.exitProcess

/**
 * Runs inside a small helper process that Shizuku starts with shell (or root) UID - that is what
 * finally lets ARKITAK run real shell commands, instead of the old [ShizukuManager]-internal reflection
 * into Shizuku's now-removed `newProcess`, which is what produced the "Shizuku error" the user saw.
 * Shizuku starts this class directly (it is NOT declared as a normal Android <service>).
 */
class ShizukuUserService() : IShizukuUserService.Stub() {

    // Shizuku may also instantiate with a Context constructor on some versions; keep it harmless.
    constructor(unusedContext: android.content.Context) : this()

    override fun runCommand(command: String, timeoutMs: Long): String {
        var proc: Process? = null
        return try {
            val p = ProcessBuilder("sh", "-c", command).redirectErrorStream(true).start()
            proc = p
            val out = StringBuilder()
            val reader = thread(isDaemon = true) {
                try {
                    BufferedReader(InputStreamReader(p.inputStream)).use { r ->
                        val buf = CharArray(4096)
                        while (true) {
                            val n = r.read(buf)
                            if (n < 0) break
                            synchronized(out) { if (out.length < 60_000) out.append(buf, 0, n) }
                        }
                    }
                } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("ShizukuUserService", e) }
            }
            val finished = p.waitFor(timeoutMs.coerceIn(1_000L, 120_000L), TimeUnit.MILLISECONDS)
            if (!finished) { try { p.destroyForcibly() } catch (_: Throwable) { /* process cleanup */ }; return "-2\nTimed out after ${timeoutMs / 1000}s." }
            reader.join(2_000L)
            val code = try { p.exitValue() } catch (_: Throwable) { -1 }
            "$code\n${synchronized(out) { out.toString() }}"
        } catch (t: Throwable) {
            "-3\n${t.message ?: t.javaClass.simpleName}"
        } finally {
            try { proc?.let { if (it.isAlive) it.destroyForcibly() } } catch (_: Throwable) { /* process cleanup */ }
        }
    }

    override fun destroy() {
        try { exitProcess(0) } catch (_: Throwable) { /* service exit cleanup */ }
    }
}
