package com.jarvis.assistant.terminal

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Runs commands inside the Termux app through Termux's official RUN_COMMAND intent. Termux has the Linux
 * userland (git, node, python, pkg, nmap ...) and is allowed by Android to execute it; ARKITAK sends the
 * command and reads stdout, stderr and the exit code.
 *
 * Needs: Termux installed (F-Droid / GitHub build), the "com.termux.permission.RUN_COMMAND" permission
 * granted to ARKITAK, and `allow-external-apps = true` in ~/.termux/termux.properties (set once in Termux).
 * Every failure is classified into an [Issue] so the screen can show the exact fix.
 */
object TermuxBridge {

    const val PKG = "com.termux"
    const val PERM = "com.termux.permission.RUN_COMMAND"
    const val HOME = "/data/data/com.termux/files/home"
    const val PREFIX = "/data/data/com.termux/files/usr"
    private const val BASH = "$PREFIX/bin/bash"

    enum class Issue { NONE, NOT_INSTALLED, NO_PERMISSION, EXTERNAL_APPS_DISABLED, BACKGROUND_BLOCKED, TIMEOUT, OTHER }

    data class Result(val stdout: String, val stderr: String, val exitCode: Int, val error: String?)

    data class Diagnosis(val issue: Issue, val lines: List<String>) {
        val ok: Boolean get() = issue == Issue.NONE
    }

    /** The problem found by the most recent call (NONE after a successful one). */
    @Volatile var lastIssue: Issue = Issue.NONE

    /** True once a command has really round-tripped through Termux (false again after any failure). */
    @Volatile var verified: Boolean = false

    private val pending = ConcurrentHashMap<String, CompletableDeferred<Result>>()

    fun isInstalled(ctx: Context): Boolean = try {
        ctx.packageManager.getPackageInfo(PKG, 0)
        true
    } catch (_: Exception) {
        false
    }

    fun hasPermission(ctx: Context): Boolean =
        ContextCompat.checkSelfPermission(ctx, PERM) == PackageManager.PERMISSION_GRANTED

    fun isReady(ctx: Context): Boolean = isInstalled(ctx) && hasPermission(ctx)

    internal fun complete(id: String, result: Result) {
        pending.remove(id)?.complete(result)
    }

    /** Stops waiting for everything that is pending (the command may still finish inside Termux). */
    fun cancelPending() {
        for (id in pending.keys.toList()) {
            pending.remove(id)?.complete(Result("", "", 130, "Cancelled here. The command may still be running inside Termux."))
        }
    }

    fun launchTermux(ctx: Context): Boolean = try {
        val i = ctx.packageManager.getLaunchIntentForPackage(PKG)
        if (i == null) {
            false
        } else {
            ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        }
    } catch (_: Exception) {
        false
    }

    /** Runs [script] with bash in Termux (login shell, working folder [workdir]) and waits for the result. */
    suspend fun run(ctx: Context, script: String, workdir: String, timeoutMs: Long): Result =
        runExec(ctx, BASH, arrayOf("-lc", script), workdir, timeoutMs)

    /** Runs one executable with arguments in Termux and waits for stdout, stderr and the exit code. */
    suspend fun runExec(ctx: Context, path: String, args: Array<String>, workdir: String, timeoutMs: Long): Result {
        val app = ctx.applicationContext
        val id = UUID.randomUUID().toString()
        val waiter = CompletableDeferred<Result>()
        pending[id] = waiter
        try {
            val resultIntent = Intent(app, TermuxResultReceiver::class.java)
                .setAction("com.jarvis.assistant.TERMUX_RESULT")
                .putExtra("exec_id", id)
            val mutable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val pi = PendingIntent.getBroadcast(app, id.hashCode(), resultIntent, PendingIntent.FLAG_ONE_SHOT or mutable)

            val intent = Intent("com.termux.RUN_COMMAND")
                .setClassName(PKG, "com.termux.app.RunCommandService")
                .putExtra("com.termux.RUN_COMMAND_PATH", path)
                .putExtra("com.termux.RUN_COMMAND_ARGUMENTS", args)
                .putExtra("com.termux.RUN_COMMAND_WORKDIR", workdir)
                .putExtra("com.termux.RUN_COMMAND_BACKGROUND", true)
                .putExtra("com.termux.RUN_COMMAND_PENDING_INTENT", pi)
            try {
                ContextCompat.startForegroundService(app, intent)
            } catch (first: SecurityException) {
                throw first
            } catch (first: Exception) {
                // Some Android versions refuse a foreground start here; a plain start works while ARKITAK is visible.
                app.startService(intent)
            }

            val r = withTimeoutOrNull(timeoutMs) { waiter.await() }
                ?: Result("", "", -1, "Timed out after ${timeoutMs / 1000}s waiting for Termux.")
            lastIssue = classify(r.error)
            verified = r.error == null
            TermuxStatusNotifier.update(app)
            return r
        } catch (e: Exception) {
            val r = Result("", "", -1, "Could not start the Termux command: ${e.message}")
            lastIssue = classify(r.error)
            verified = false
            TermuxStatusNotifier.update(app)
            return r
        } finally {
            pending.remove(id)
        }
    }

    // ------------------------------------------------------------------ live output

    data class LiveResult(val exitCode: Int, val cwd: String?, val error: String?)

    @Volatile private var liveCancelled = false
    @Volatile private var livePid: String? = null
    @Volatile private var activeRunId: String? = null
    /** The stdin pipe of the command currently running live, if any (so a prompt like [Y/n] can be answered). */
    @Volatile private var activeStdinPath: String? = null

    /**
     * Ctrl+C for a live command. Sets the stop flag for the polling loop AND, instead of waiting for its
     * next check (up to ~1.6s away), fires the kill immediately -- by the script's own file name, not just
     * the PID, since the PID may not have been read back yet when Ctrl+C is pressed.
     */
    fun cancelLive(ctx: Context) {
        liveCancelled = true
        val id = activeRunId ?: return
        val app = ctx.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            runExec(
                app, BASH,
                arrayOf(
                    "-c",
                    "pkill -TERM -f '\\.arkitak/run/$id\\.sh' 2>/dev/null; " +
                        "pkill -TERM -f '\\.arkitak/run/$id\\.in' 2>/dev/null; true"
                ),
                HOME, 8_000L
            )
        }
    }

    /** True while a live command is running and can receive stdin right now. */
    fun hasActiveStdin(): Boolean = activeStdinPath != null

    /**
     * Sends [text] (plus a newline) to the currently running live command's stdin -- e.g. answering a
     * "Do you want to continue? [Y/n]" prompt. Returns false if nothing is running or the write failed.
     */
    suspend fun sendStdin(ctx: Context, text: String): Boolean {
        val path = activeStdinPath ?: return false
        val r = runExec(
            ctx.applicationContext, BASH,
            arrayOf("-c", "printf '%s\n' " + shQuote(text) + " > " + shQuote(path) + " 2>/dev/null"),
            HOME, 8_000L
        )
        return r.error == null
    }

    private suspend fun killLive(app: Context) {
        val id = activeRunId
        val pid = livePid
        val parts = mutableListOf<String>()
        if (!pid.isNullOrEmpty() && pid.all { it.isDigit() }) {
            parts += "kill -TERM $pid 2>/dev/null"
            parts += "pkill -TERM -P $pid 2>/dev/null"
        }
        if (id != null) {
            // Falls back to matching by the script's own file name -- works even if the pid line has
            // not been read back from the log yet.
            parts += "pkill -TERM -f '\\.arkitak/run/$id\\.sh' 2>/dev/null"
        }
        if (parts.isEmpty()) return
        runExec(app, BASH, arrayOf("-c", parts.joinToString("; ") + "; true"), HOME, 10_000L)
    }

    /**
     * Runs [script] detached inside Termux and streams its output line by line while it runs: the output goes to a
     * log file in Termux and is read back every second or two with a tiny `tail` call. Returns when the command ends.
     */
    suspend fun runLive(ctx: Context, script: String, workdir: String, timeoutMs: Long, onLine: (String) -> Unit): LiveResult {
        val app = ctx.applicationContext
        val id = UUID.randomUUID().toString().replace("-", "").take(12)
        val delim = "ARK_EOF_" + UUID.randomUUID().toString().replace("-", "")
        val pidMark = "__ARK_PID_${id}__"
        val doneMark = "__ARK_DONE_${id}__"
        val logPath = "$HOME/.arkitak/run/$id.log"
        val stdinPath = "$HOME/.arkitak/run/$id.in"
        liveCancelled = false
        livePid = null
        activeStdinPath = stdinPath
        activeRunId = id

        val body = "trap 'echo \"$doneMark \$? \$PWD\"' EXIT\n" +
            "echo \"$pidMark \$\$\"\n" +
            "cd ${shQuote(workdir)} 2>/dev/null\n" +
            script + "\n"
        // mkfifo + the "<>" (read-write) open is the standard trick to attach a pipe as stdin without the
        // command's own startup blocking while it waits for a writer -- a real [Y/n] prompt will still
        // correctly block on read() until sendStdin() above writes an answer into it.
        val start = "mkdir -p \"\$HOME/.arkitak/run\" && cd \"\$HOME/.arkitak/run\" || exit 1\n" +
            "ls -t 2>/dev/null | tail -n +60 | xargs -r rm -f\n" +
            "cat > $id.sh <<'$delim'\n$body\n$delim\n" +
            "mkfifo $id.in 2>/dev/null\n" +
            "nohup bash -c 'exec 0<>$id.in; exec bash -l $id.sh' > $id.log 2>&1 &\n" +
            "echo started"
        val s = run(app, start, HOME, 30_000L)
        if (s.error != null || !s.stdout.contains("started")) {
            return LiveResult(-1, null, s.error ?: ("Could not start the command inside Termux: " + s.stdout.take(120)))
        }

        val began = SystemClock.elapsedRealtime()
        // Byte offset, not line number: many tools (apt, pip, curl, wget) redraw a single progress line
        // with '\r' and never send a '\n' until they are done, so reading by completed lines would show
        // nothing at all while such a line is in progress.
        var nextByte = 1L
        var carry = ""
        var sawCR = false
        var polls = 0
        var failures = 0
        var exit: Int? = null
        var cwd: String? = null
        var error: String? = null
        while (exit == null) {
            delay(if (polls < 4) 400L else if (polls < 20) 900L else 1_600L)
            polls++
            if (liveCancelled) {
                killLive(app)
                error = "Cancelled."
                break
            }
            if (SystemClock.elapsedRealtime() - began > timeoutMs) {
                killLive(app)
                error = "Timed out after ${timeoutMs / 1000}s. The command was stopped."
                break
            }
            val r = runExec(app, "$PREFIX/bin/tail", arrayOf("-c", "+$nextByte", logPath), HOME, 20_000L)
            if (r.error != null) {
                failures++
                if (failures >= 4) {
                    error = "Lost contact with Termux: " + cleanError(r.error)
                    break
                }
                continue
            }
            failures = 0
            if (r.stdout.isEmpty()) continue
            nextByte += r.stdout.toByteArray(Charsets.UTF_8).size.toLong()

            // Split on '\n' (a finished log line) AND bare '\r' (a progress bar redrawing in place),
            // treating "\r\n" as one break like any normal text reader would.
            val segments = ArrayList<String>()
            val sb = StringBuilder()
            for (ch in carry + r.stdout) {
                if (sawCR && ch == '\n') {
                    sawCR = false
                    continue
                }
                sawCR = false
                if (ch == '\n' || ch == '\r') {
                    segments.add(sb.toString())
                    sb.setLength(0)
                    if (ch == '\r') sawCR = true
                } else {
                    sb.append(ch)
                }
            }
            carry = sb.toString()

            for (l in segments) {
                when {
                    l.startsWith(pidMark) -> livePid = l.removePrefix(pidMark).trim()
                    l.startsWith(doneMark) -> {
                        val m = l.removePrefix(doneMark).trim()
                        exit = m.substringBefore(' ').toIntOrNull() ?: 0
                        cwd = m.substringAfter(' ', "").ifBlank { null }
                    }
                    l.isNotBlank() -> onLine(l)
                }
            }
            if (exit != null) break
        }
        activeStdinPath = null
        activeRunId = null
        return LiveResult(exit ?: (if (liveCancelled) 130 else -1), cwd, error)
    }

    fun classify(error: String?): Issue {
        if (error == null) return Issue.NONE
        val e = error.lowercase()
        return when {
            "allow-external-apps" in e -> Issue.EXTERNAL_APPS_DISABLED
            "timed out" in e -> Issue.TIMEOUT
            "permission" in e -> Issue.NO_PERMISSION
            "not allowed" in e || "foregroundservice" in e || "background" in e -> Issue.BACKGROUND_BLOCKED
            else -> Issue.OTHER
        }
    }

    /** Termux wraps its message in markdown fences; show it as one clean sentence. */
    fun cleanError(error: String): String =
        error.replace("```", "")
            .lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("Error Code") && it != "Error Message:" }
            .joinToString(" ")

    /** The exact fix for an [Issue], in plain words (English, with a Bengali hint for the main one). */
    fun guidance(issue: Issue): String = when (issue) {
        Issue.EXTERNAL_APPS_DISABLED ->
            "Termux is blocking outside apps. Fix: Setup -> 'Open Termux (command is copied)', paste the command in Termux and press Enter, " +
                "then fully close Termux (Exit in its notification) and open it again. (Termux-এ একবার কমান্ড পেস্ট করতে হবে।)"
        Issue.NO_PERMISSION ->
            "ARKITAK may not run commands in Termux yet. Fix: Setup -> step 1 and allow it."
        Issue.BACKGROUND_BLOCKED ->
            "Android refused to start Termux from the background. Fix: Setup steps 3 and 4 (Termux: display over other apps, battery Unrestricted), then retry."
        Issue.NOT_INSTALLED ->
            "Termux is not installed. Install the F-Droid or GitHub build (not the Play Store one)."
        Issue.TIMEOUT ->
            "Termux did not answer in time. Open Termux once so it is running, then retry."
        Issue.OTHER, Issue.NONE -> ""
    }

    /** Checks every requirement and a real command round trip. Safe to call any time. */
    suspend fun selfTest(ctx: Context): Diagnosis {
        val lines = ArrayList<String>()
        if (!isInstalled(ctx)) {
            lastIssue = Issue.NOT_INSTALLED
            verified = false
            return Diagnosis(Issue.NOT_INSTALLED, listOf("Termux app: NOT installed"))
        }
        lines += "Termux app: installed"
        if (!hasPermission(ctx)) {
            lastIssue = Issue.NO_PERMISSION
            verified = false
            lines += "Permission to run commands in Termux: MISSING"
            return Diagnosis(Issue.NO_PERMISSION, lines)
        }
        lines += "Permission to run commands in Termux: granted"
        val started = SystemClock.elapsedRealtime()
        val r = run(ctx, "echo ARKITAK_BRIDGE_OK; uname -m", HOME, 25_000L)
        val ms = SystemClock.elapsedRealtime() - started
        var issue = classify(r.error)
        if (issue != Issue.NONE) {
            lines += "Termux answered with an error: " + cleanError(r.error.orEmpty())
        } else if (r.stdout.contains("ARKITAK_BRIDGE_OK")) {
            val cpu = r.stdout.lineSequence().drop(1).firstOrNull()?.trim().orEmpty()
            lines += "Command round trip: OK ($ms ms${if (cpu.isNotEmpty()) ", CPU $cpu" else ""})"
        } else {
            issue = Issue.OTHER
            lines += "Termux ran the command but the answer was unexpected: " + r.stdout.take(80)
        }
        lastIssue = issue
        return Diagnosis(issue, lines)
    }
}

/** Receives the result Termux sends back for a RUN_COMMAND. */
class TermuxResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val id = intent?.getStringExtra("exec_id") ?: return
        val b = intent.getBundleExtra("result")
        TermuxBridge.complete(
            id,
            TermuxBridge.Result(
                stdout = b?.getString("stdout").orEmpty(),
                stderr = b?.getString("stderr").orEmpty(),
                exitCode = b?.getInt("exitCode", -1) ?: -1,
                error = b?.getString("errmsg")?.takeIf { it.isNotBlank() }
            )
        )
    }
}
