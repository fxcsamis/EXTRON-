package com.jarvis.assistant.terminal

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import com.jarvis.assistant.util.ActivityLauncherHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

/** Quotes text so a POSIX shell sees it as one literal word. */
internal fun shQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

private val ANSI = Regex("""\u001B\[[0-9;?]*[ -/]*[@-~]""")

/**
 * One terminal session: working folder, exported variables, history, and the command router.
 *
 * Two engines:
 *  - ANDROID: Android's own /system/bin/sh (toybox) in ARKITAK's private home folder, plus built-in commands.
 *    No PTY, so full-screen programs (vim, top) do not work; no git/node/python.
 *  - TERMUX: the Termux app's Linux userland through TermuxBridge (git, node, npm, python, pkg, claude ...).
 */
class TerminalSession(context: Context) {

    enum class Engine { AUTO, ANDROID, TERMUX }

    data class Result(
        val exitCode: Int,
        val needsConfirmation: Boolean = false,
        val reason: String = "",
        val clear: Boolean = false
    )

    private val app = context.applicationContext
    val androidHome: File = File(app.filesDir, "home").also { it.mkdirs() }

    @Volatile var engine: Engine = Engine.AUTO
    @Volatile var androidCwd: String = androidHome.absolutePath
    @Volatile var termuxCwd: String = TermuxBridge.HOME
    private val envVars = LinkedHashMap<String, String>()
    val history = ArrayList<String>()

    @Volatile private var running: Process? = null
    private val timers = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val http by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    fun activeEngine(): Engine = when (engine) {
        Engine.AUTO -> if (TermuxBridge.isReady(app)) Engine.TERMUX else Engine.ANDROID
        else -> engine
    }

    fun cwd(): String = if (activeEngine() == Engine.TERMUX) termuxCwd else androidCwd

    fun prompt(): String {
        val label = if (activeEngine() == Engine.TERMUX) "termux" else "android"
        val shown = cwd().replace(androidHome.absolutePath, "~").replace(TermuxBridge.HOME, "~")
        return "[$label] $shown \$ "
    }

    /** Ctrl+C: stops the running Android command, or stops waiting for a Termux one. */
    fun cancel() {
        try { running?.destroyForcibly() } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("TerminalSession", e) }
        TermuxBridge.cancelLive(app)
        TermuxBridge.cancelPending()
    }

    // ------------------------------------------------------------------ entry point

    suspend fun execute(rawLine: String, confirmed: Boolean, timeoutMs: Long, strict: Boolean = false, out: (String) -> Unit): Result {
        val line = rawLine.trim()
        if (line.isEmpty()) return Result(0)
        val safeLine = SecretRedactor.redact(line)
        if (history.lastOrNull() != safeLine) {
            history.add(safeLine)
            if (history.size > 500) history.removeAt(0)
        }

        if (strict) {
            val why = CommandRisk.forbidden(line)
            if (why != null) {
                out("BLOCKED by ARKITAK safety rules: this command $why. Do not retry it; choose another way.")
                return Result(126)
            }
        }

        handleBuiltin(line, confirmed, timeoutMs, out)?.let { return it }

        val engineNow = activeEngine()
        val first = line.substringBefore(' ')
        if (engineNow == Engine.ANDROID && first in TERMUX_ONLY) {
            out("'$first' needs the Termux engine (Android's own shell does not have it). Type 'setup' to connect Termux.")
            return Result(127)
        }
        if (!confirmed) {
            val verdict = CommandRisk.assess(line)
            if (verdict.needsConfirmation) return Result(-2, needsConfirmation = true, reason = verdict.reason)
        }
        val code = if (engineNow == Engine.TERMUX) runTermux(line, timeoutMs, out) else runAndroid(line, timeoutMs, out)
        return Result(code)
    }

    private fun emit(out: (String) -> Unit, text: String) {
        out(SecretRedactor.redact(ANSI.replace(text, "")))
    }

    private fun wrapScript(line: String, withExports: Boolean): String = buildString {
        if (withExports) for ((k, v) in envVars) append("export ").append(k).append('=').append(shQuote(v)).append('\n')
        append(line).append('\n')
        append("__rc=\$?\n")
        append("echo \"$MARK\$(pwd)\"\n")
        append("exit \$__rc\n")
    }

    // ------------------------------------------------------------------ Android engine

    private suspend fun runAndroid(line: String, timeoutMs: Long, out: (String) -> Unit): Int = withContext(Dispatchers.IO) {
        val script = "cd " + shQuote(androidCwd) + " 2>/dev/null || cd \"\$HOME\"\n" + wrapScript(line, false)
        val pb = ProcessBuilder("/system/bin/sh", "-c", script).redirectErrorStream(true)
        val env = pb.environment()
        env["HOME"] = androidHome.absolutePath
        env["TMPDIR"] = app.cacheDir.absolutePath
        env["TERM"] = "xterm-256color"
        env["PATH"] = androidHome.absolutePath + "/bin:" + (env["PATH"] ?: "/system/bin:/system/xbin")
        env.putAll(envVars)
        var code = -1
        val p = try { pb.start() } catch (e: Exception) {
            emit(out, "Could not start the Android shell: ${e.message}")
            return@withContext 126
        }
        running = p
        val killer = timers.launch {
            delay(timeoutMs)
            p.destroyForcibly()
        }
        try {
            try { p.outputStream.close() } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("TerminalSession", e) }
            p.inputStream.bufferedReader().use { r ->
                while (true) {
                    val l = r.readLine() ?: break
                    if (l.startsWith(MARK)) {
                        val dir = l.removePrefix(MARK)
                        if (dir.isNotBlank()) androidCwd = dir
                        continue
                    }
                    emit(out, l)
                }
            }
            code = p.waitFor()
        } finally {
            killer.cancel()
            running = null
            p.destroyForcibly()
        }
        code
    }

    // ------------------------------------------------------------------ Termux engine

    /** Runs [line] in Termux and shows its output live, line by line, while it runs. */
    private suspend fun runTermux(line: String, timeoutMs: Long, out: (String) -> Unit): Int {
        val script = buildString {
            for ((k, v) in envVars) append("export ").append(k).append('=').append(shQuote(v)).append('\n')
            append(line).append('\n')
        }
        val r = TermuxBridge.runLive(app, script, termuxCwd, timeoutMs) { l -> emit(out, l) }
        r.cwd?.let { if (it.isNotBlank()) termuxCwd = it }
        val err = r.error
        if (err != null) {
            emit(out, "[termux] " + TermuxBridge.cleanError(err))
            val hint = TermuxBridge.guidance(TermuxBridge.classify(err))
            if (hint.isNotEmpty()) emit(out, hint)
            return if (r.exitCode == -1) 126 else r.exitCode
        }
        return r.exitCode
    }

    // ------------------------------------------------------------------ built-in commands

    private fun tokenize(line: String): List<String> {
        val tokens = ArrayList<String>()
        val sb = StringBuilder()
        var quote: Char? = null
        for (c in line) {
            if (quote != null) {
                if (c == quote) quote = null else sb.append(c)
            } else if (c == '"' || c == '\'') {
                quote = c
            } else if (c.isWhitespace()) {
                if (sb.isNotEmpty()) { tokens.add(sb.toString()); sb.setLength(0) }
            } else {
                sb.append(c)
            }
        }
        if (sb.isNotEmpty()) tokens.add(sb.toString())
        return tokens
    }

    private fun resolveAndroid(path: String): File {
        val f = File(path)
        return if (f.isAbsolute) f else File(androidCwd, path)
    }

    private suspend fun handleBuiltin(line: String, confirmed: Boolean, timeoutMs: Long, out: (String) -> Unit): Result? {
        val t = tokenize(line)
        if (t.isEmpty()) return null
        val args = t.drop(1)
        return when (t[0]) {
            "help" -> { out(HELP); Result(0) }
            "clear" -> Result(0, clear = true)
            "history" -> { history.forEachIndexed { i, h -> out("${i + 1}  $h") }; Result(0) }
            "engine" -> engineCommand(args, out)
            "status" -> { statusReport(out); Result(0) }
            "setup" -> setupCommand(args, out)
            "download" -> downloadCommand(args, timeoutMs, out)
            "unzip" -> if (activeEngine() == Engine.TERMUX) null else unzipCommand(args, out)
            "serve" -> serveCommand(args, out)
            "unserve" -> unserveCommand(args, out)
            "servers" -> {
                val l = LocalHttpServer.list()
                if (l.isEmpty()) out("no local servers running") else l.forEach { out("http://127.0.0.1:${it.first}  ->  ${it.second.path}") }
                Result(0)
            }
            "open" -> openCommand(args, out)
            "preview" -> previewCommand(args, timeoutMs, out)
            "bg" -> bgCommand(line, confirmed, timeoutMs, out)
            "bglog" -> bglogCommand(timeoutMs, out)
            "export" -> exportCommand(line, out)
            "task" -> {
                val goal = args.joinToString(" ")
                if (goal.isBlank()) {
                    out("usage: task <goal>   (ARKITAK plans and runs the whole thing; 'task stop' cancels)")
                } else if (TerminalAgent.isRunning()) {
                    out("a task is already running: ${TerminalAgent.state.goal}. Type 'task stop' first.")
                } else {
                    TerminalAgent.start(app, goal)
                    out("task started: $goal")
                }
                Result(0)
            }
            "agent-model" -> {
                if (args.isEmpty()) {
                    out("planner model: " + (GeminiText.modelOverride(app) ?: "automatic (newest Gemini flash model of your account)"))
                } else if (args[0] == "auto") {
                    GeminiText.setModelOverride(app, null)
                    out("planner model: automatic")
                } else {
                    GeminiText.setModelOverride(app, args[0])
                    out("planner model set to ${args[0]}")
                }
                Result(0)
            }
            "diagnostics", "errors" -> {
                val text = com.jarvis.assistant.util.ErrorLog.peek(app, 6000)
                text.lines().forEach(out)
                Result(0)
            }
            "bridge", "termux-check" -> bridgeCommand(out)
            "stop" -> if (args.getOrNull(0) == "task" || (t.size == 1 && TerminalAgent.isRunning())) {
                TerminalAgent.requestStop()
                out("stopping the task...")
                Result(0)
            } else {
                null
            }
            "netinfo" -> netinfoCommand(out)
            "lan" -> lanCommand(timeoutMs, out)
            else -> null
        }
    }

    private fun engineCommand(args: List<String>, out: (String) -> Unit): Result {
        when (args.getOrNull(0)?.lowercase()) {
            "auto" -> engine = Engine.AUTO
            "android" -> engine = Engine.ANDROID
            "termux" -> engine = Engine.TERMUX
            null -> {}
            else -> { out("usage: engine [auto|android|termux]"); return Result(1) }
        }
        out("engine mode: ${engine.name.lowercase()}  (running now: ${activeEngine().name.lowercase()})")
        return Result(0)
    }

    private fun statusReport(out: (String) -> Unit) {
        out("engine: ${engine.name.lowercase()} (active: ${activeEngine().name.lowercase()})")
        out("folder: ${cwd()}")
        out("Termux: " + when {
            !TermuxBridge.isInstalled(app) -> "not installed"
            !TermuxBridge.hasPermission(app) -> "installed, RUN_COMMAND permission missing"
            else -> "ready (if commands fail, allow-external-apps may still be off)"
        })
        out("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ABI ${Build.SUPPORTED_ABIS.joinToString()}")
        out("free space in ARKITAK storage: ${androidHome.usableSpace / (1024 * 1024)} MB")
        val servers = LocalHttpServer.list()
        out("local servers: " + if (servers.isEmpty()) "none" else servers.joinToString { ":${it.first}" })
    }

    private suspend fun setupCommand(args: List<String>, out: (String) -> Unit): Result {
        return when (args.getOrNull(0)?.lowercase()) {
            null -> { TerminalSetup.guide(app).forEach(out); Result(0) }
            "tools" -> installInTermux(TerminalSetup.TOOLCHAIN_CMD, out)
            "claude" -> installInTermux(TerminalSetup.CLAUDE_CMD, out)
            else -> { out("usage: setup | setup tools | setup claude"); Result(1) }
        }
    }

    private suspend fun installInTermux(cmd: String, out: (String) -> Unit): Result {
        if (!TermuxBridge.isReady(app)) {
            TerminalSetup.guide(app).forEach(out)
            return Result(1)
        }
        out("Installing inside Termux. This can take several minutes; output appears when it finishes...")
        return Result(runTermux(cmd, 30 * 60_000L, out))
    }

    private suspend fun downloadCommand(args: List<String>, timeoutMs: Long, out: (String) -> Unit): Result {
        val url = args.getOrNull(0)
        if (url == null || !(url.startsWith("https://") || url.startsWith("http://"))) {
            out("usage: download <http(s) url> [file name]")
            return Result(1)
        }
        val name = args.getOrNull(1)
            ?: url.substringBefore('?').substringAfterLast('/').ifBlank { "download.bin" }
        if (activeEngine() == Engine.TERMUX) {
            return Result(runTermux("curl -fL --progress-bar -o ${shQuote(name)} ${shQuote(url)}", timeoutMs, out))
        }
        val dest = resolveAndroid(name)
        return withContext(Dispatchers.IO) {
            try {
                val req = Request.Builder().url(url).header("User-Agent", "ARKITAK-Terminal").build()
                http.newCall(req).execute().use { resp ->
                    val body = resp.body
                    if (!resp.isSuccessful || body == null) {
                        out("download failed: HTTP ${resp.code}")
                        return@use Result(1)
                    }
                    dest.parentFile?.mkdirs()
                    val total = body.contentLength()
                    var done = 0L
                    var nextMark = 10
                    body.byteStream().use { input ->
                        dest.outputStream().use { o ->
                            val buf = ByteArray(32 * 1024)
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                o.write(buf, 0, n)
                                done += n
                                if (done > MAX_DOWNLOAD) throw IllegalStateException("file is larger than 500 MB")
                                if (total > 0 && done * 100 / total >= nextMark) {
                                    out("  ${done * 100 / total}%")
                                    nextMark += 10
                                }
                            }
                        }
                    }
                    out("saved ${dest.path} ($done bytes)")
                    Result(0)
                }
            } catch (e: Exception) {
                out("download failed: ${e.message}")
                Result(1)
            }
        }
    }

    private suspend fun unzipCommand(args: List<String>, out: (String) -> Unit): Result {
        val zipName = args.getOrNull(0)
        if (zipName == null) {
            out("usage: unzip <file.zip> [folder]")
            return Result(1)
        }
        val zip = resolveAndroid(zipName)
        val dest = resolveAndroid(args.getOrNull(1) ?: zip.nameWithoutExtension)
        return withContext(Dispatchers.IO) {
            try {
                dest.mkdirs()
                val root = dest.canonicalPath
                var count = 0
                ZipInputStream(zip.inputStream().buffered()).use { zis ->
                    while (true) {
                        val entry = zis.nextEntry ?: break
                        val f = File(dest, entry.name).canonicalFile
                        if (f.path != root && !f.path.startsWith(root + File.separator)) {
                            out("skipped unsafe path: ${entry.name}")
                        } else if (entry.isDirectory) {
                            f.mkdirs()
                        } else {
                            f.parentFile?.mkdirs()
                            f.outputStream().use { zis.copyTo(it) }
                            count++
                        }
                        zis.closeEntry()
                    }
                }
                out("extracted $count files to ${dest.path}")
                Result(0)
            } catch (e: Exception) {
                out("unzip failed: ${e.message}")
                Result(1)
            }
        }
    }

    private fun serveCommand(args: List<String>, out: (String) -> Unit): Result {
        val dir = resolveAndroid(args.getOrNull(0) ?: ".")
        val port = args.getOrNull(1)?.toIntOrNull() ?: 8080
        return try {
            val p = LocalHttpServer.start(dir, port)
            out("serving ${dir.path} at http://127.0.0.1:$p  (this phone only)")
            out("open it with: open http://127.0.0.1:$p   |   stop with: unserve $p")
            Result(0)
        } catch (e: Exception) {
            out("serve failed: ${e.message}")
            Result(1)
        }
    }

    private fun unserveCommand(args: List<String>, out: (String) -> Unit): Result {
        val a = args.getOrNull(0)
        if (a == null || a == "all") {
            LocalHttpServer.stopAll()
            out("all local servers stopped")
            return Result(0)
        }
        val port = a.toIntOrNull()
        if (port == null || !LocalHttpServer.stop(port)) {
            out("no local server on '$a'")
            return Result(1)
        }
        out("stopped server on port $port")
        return Result(0)
    }

    private fun openUrl(url: String): Boolean {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return ActivityLauncherHelper.startActivitySafely(app, intent)
    }

    private fun openCommand(args: List<String>, out: (String) -> Unit): Result {
        val url = args.getOrNull(0)
        if (url == null || !(url.startsWith("https://") || url.startsWith("http://"))) {
            out("usage: open <http(s) url>")
            return Result(1)
        }
        return if (openUrl(url)) Result(0) else { out("could not open the browser"); Result(1) }
    }

    /** preview [folder] [port]: serve a folder and open it in the browser. */
    private suspend fun previewCommand(args: List<String>, timeoutMs: Long, out: (String) -> Unit): Result {
        val dir = args.getOrNull(0) ?: "."
        if (activeEngine() == Engine.TERMUX) {
            val port = args.getOrNull(1)?.toIntOrNull() ?: 8000
            val script = "command -v python3 >/dev/null || { echo 'python3 is missing: run  setup tools'; exit 1; }\n" +
                "mkdir -p ~/.arkitak\n" +
                "cd ${shQuote(dir)} || exit 1\n" +
                "nohup python3 -m http.server $port --bind 127.0.0.1 > ~/.arkitak/preview-$port.log 2>&1 < /dev/null &\n" +
                "sleep 1\n" +
                "echo \"preview server started on port $port\""
            val code = runTermux(script, timeoutMs, out)
            if (code == 0) {
                val opened = openUrl("http://127.0.0.1:$port")
                out(if (opened) "opened http://127.0.0.1:$port in the browser" else "open http://127.0.0.1:$port in your browser")
            }
            return Result(code)
        }
        val r = serveCommand(listOf(dir) + args.drop(1), out)
        if (r.exitCode == 0) {
            val port = LocalHttpServer.list().lastOrNull()?.first
            if (port != null) openUrl("http://127.0.0.1:$port")
        }
        return r
    }

    /** bg <command>: runs a long command (for example a Node server) detached inside Termux. */
    private suspend fun bgCommand(line: String, confirmed: Boolean, timeoutMs: Long, out: (String) -> Unit): Result {
        val cmd = line.trim().removePrefix("bg").trim()
        if (cmd.isEmpty()) {
            out("usage: bg <command>   (runs it in the background inside Termux; see output with: bglog)")
            return Result(1)
        }
        if (activeEngine() != Engine.TERMUX) {
            out("'bg' needs the Termux engine. Type 'setup'.")
            return Result(127)
        }
        if (!confirmed) {
            val v = CommandRisk.assess(cmd)
            if (v.needsConfirmation) return Result(-2, needsConfirmation = true, reason = v.reason)
        }
        val script = "mkdir -p ~/.arkitak\n" +
            "f=~/.arkitak/bg-\$(date +%s).log\n" +
            "nohup bash -c ${shQuote(cmd)} > \"\$f\" 2>&1 < /dev/null &\n" +
            "echo \"started in background (pid \$!), log: \$f\""
        return Result(runTermux(script, timeoutMs, out))
    }

    private suspend fun bglogCommand(timeoutMs: Long, out: (String) -> Unit): Result {
        if (activeEngine() != Engine.TERMUX) {
            out("'bglog' needs the Termux engine.")
            return Result(127)
        }
        val script = "f=\$(ls -t ~/.arkitak/bg-*.log 2>/dev/null | head -1)\n" +
            "if [ -n \"\$f\" ]; then echo \"== \$f\"; tail -n 60 \"\$f\"; else echo 'no background logs yet'; fi"
        return Result(runTermux(script, timeoutMs, out))
    }

    private suspend fun bridgeCommand(out: (String) -> Unit): Result {
        val d = TermuxBridge.selfTest(app)
        d.lines.forEach(out)
        val hint = TermuxBridge.guidance(d.issue)
        if (hint.isNotEmpty()) out(hint)
        out(if (d.ok) "Bridge status: CONNECTED. ARKITAK can run any Termux command." else "Bridge status: NOT CONNECTED")
        return Result(if (d.ok) 0 else 1)
    }

    private fun netinfoCommand(out: (String) -> Unit): Result {
        val n = NetworkInfoHelper.wifi(app)
        if (n == null) {
            out("Not connected to Wi-Fi (or Android hides the network details).")
            return Result(1)
        }
        out("interface : ${n.iface ?: "?"}")
        out("this phone: ${n.ip}/${n.prefix}")
        out("scan range: ${n.cidr}")
        out("router    : ${n.gateway ?: "unknown"}")
        out("dns       : ${if (n.dns.isEmpty()) "unknown" else n.dns.joinToString()}")
        return Result(0)
    }

    /** lan: list the devices on the Wi-Fi network with nmap (installed in Termux on first use). */
    private suspend fun lanCommand(timeoutMs: Long, out: (String) -> Unit): Result {
        val net = NetworkInfoHelper.wifi(app)
        if (net == null) {
            out("Not connected to Wi-Fi, so there is no local network to scan.")
            return Result(1)
        }
        out("this phone: ${net.ip}   network: ${net.cidr}   router: ${net.gateway ?: "unknown"}")
        if (activeEngine() != Engine.TERMUX) {
            out("'lan' needs the Termux engine (it uses nmap). Type 'setup'.")
            return Result(127)
        }
        val script = "command -v nmap >/dev/null 2>&1 || { echo 'Installing nmap (one time)...'; DEBIAN_FRONTEND=noninteractive pkg install -y nmap 2>&1 | tail -n 2; }\n" +
            "command -v nmap >/dev/null 2>&1 || { echo 'nmap could not be installed'; exit 3; }\n" +
            "nmap -sn ${net.cidr} 2>&1"
        val lines = ArrayList<String>()
        val code = runTermux(script, maxOf(timeoutMs, 300_000L)) { lines.add(it) }
        val devices = NmapParser.parse(lines)
        if (code != 0 && devices.isEmpty()) {
            lines.filter { it.isNotBlank() }.takeLast(6).forEach(out)
            out("scan failed (exit code $code)")
            return Result(code)
        }
        lines.filter { it.startsWith("Installing") || it.startsWith("Nmap done") }.forEach(out)
        out("Devices found on ${net.cidr}: ${devices.size}")
        devices.forEachIndexed { i, d ->
            val tag = when (d.ip) {
                net.ip -> "   <- this phone"
                net.gateway -> "   <- router"
                else -> ""
            }
            out("${(i + 1).toString().padStart(2)}. ${d.ip}${d.name?.let { " ($it)" } ?: ""}$tag")
        }
        out("Note: without root, nmap cannot do an ARP scan, so devices that ignore probes may be missing.")
        return Result(0)
    }

    private fun exportCommand(line: String, out: (String) -> Unit): Result? {
        val m = EXPORT.matchEntire(line.trim()) ?: return null
        val name = m.groupValues[1]
        val value = m.groupValues[2].trim().trim('"', '\'')
        if (value.contains("$(") || value.contains('`') || value.contains(';')) return null
        envVars[name] = value
        out("exported $name")
        return Result(0)
    }

    companion object {
        private const val MARK = "__ARK_CWD__"
        private const val MAX_DOWNLOAD = 500L * 1024 * 1024
        private val EXPORT = Regex("""^export\s+([A-Za-z_][A-Za-z0-9_]*)=(.*)$""")

        /** Programs that exist in Termux but not in Android's own shell. */
        private val TERMUX_ONLY = setOf(
            "git", "node", "npm", "npx", "python", "python3", "pip", "pip3", "pkg", "apt", "apt-get",
            "claude", "ssh", "scp", "rg", "nano", "vim", "make", "gcc", "clang", "go", "cargo", "rustc"
        )

        private const val HELP = """ARKITAK Terminal
Built-in:  help  clear  history  status  engine [auto|android|termux]  export NAME=value
           bridge (check the Termux connection)   netinfo   lan (list devices on the Wi-Fi with nmap)
           agent-model [name|auto]   (model the terminal agent plans with)
           diagnostics   (recent ARKITAK errors, saved automatically whenever something fails)
           task <goal>   (ARKITAK plans and runs the whole thing by itself)   task stop / stop task
           setup [tools|claude]   download <url> [name]   unzip <zip> [dir]
           serve [dir] [port]   unserve [port|all]   servers   open <url>   preview [dir] [port]
           bg <command>   bglog                                (bg/bglog need Termux)
Everything else runs in a shell: Termux (git, node, npm, python, pkg, claude) when connected,
otherwise Android's own shell (ls, cat, cp, mv, grep, ...).
Ctrl+C cancels the running command. Risky commands ask for your confirmation first.
Not supported yet: full-screen programs (vim, top) because there is no PTY in this version."""
    }
}
