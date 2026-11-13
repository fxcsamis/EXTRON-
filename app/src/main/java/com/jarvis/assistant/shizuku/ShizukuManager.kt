package com.jarvis.assistant.shizuku

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.util.Log
import android.content.ComponentName
import android.content.ServiceConnection
import android.os.IBinder
import rikka.shizuku.Shizuku
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Connection to Shizuku: a helper app the user starts once (with Wireless debugging, or root) that lets ARKITAK act with
 * shell-level rights: grant itself every permission without pop-ups, tap/type/swipe, install apps, switch Wi-Fi/data/Bluetooth,
 * take screenshots and more. Without Shizuku everything keeps working through the normal permissions.
 */
object ShizukuManager {
    private const val TAG = "ShizukuManager"
    const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
    private lateinit var appContext: Context
    private val SHIZUKU_HOST_PACKAGE: String get() = if (::appContext.isInitialized) appContext.packageName else "com.arkitak.assistant"
    private const val REQUEST_CODE = 4711
    private const val MAX_OUTPUT = 12_000

    enum class State { NOT_INSTALLED, NOT_RUNNING, NO_PERMISSION, READY, UNSUPPORTED }

    class Result(val ok: Boolean, val code: Int, val out: String)

    // The real, supported way to run shell commands through Shizuku: a tiny helper process it starts
    // for us with shell/root rights. Reflection into the old (removed) Shizuku.newProcess is kept only
    // as a last-resort fallback for very old Shizuku builds.
    @Volatile private var userService: IShizukuUserService? = null
    @Volatile private var binding = false
    private val userServiceLock = Any()
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            userService = IShizukuUserService.Stub.asInterface(binder)
            binding = false
        }
        override fun onServiceDisconnected(name: ComponentName) { userService = null }
    }

    private fun userServiceArgs(): Shizuku.UserServiceArgs =
        Shizuku.UserServiceArgs(ComponentName(SHIZUKU_HOST_PACKAGE, ShizukuUserService::class.java.name))
            .daemon(false).processNameSuffix("cmd").debuggable(false).version(1)

    /** Called on any change (binder arrived/died, permission answered): the permission screen refreshes itself. */
    @Volatile var onChange: (() -> Unit)? = null
    private val readyCallbacks = CopyOnWriteArrayList<() -> Unit>()
    @Volatile private var initialised = false

    fun init(ctx: Context? = null) {
        ctx?.let { appContext = it.applicationContext }
        if (initialised) return
        initialised = true
        try {
            Shizuku.addBinderReceivedListenerSticky(Shizuku.OnBinderReceivedListener { changed(); fireReady() })
            Shizuku.addBinderDeadListener(Shizuku.OnBinderDeadListener { changed() })
            Shizuku.addRequestPermissionResultListener(Shizuku.OnRequestPermissionResultListener { _, _ -> changed(); fireReady() })
        } catch (t: Throwable) {
            Log.w(TAG, "Shizuku listeners not registered: ${t.message}")
        }
        try {
            Shizuku.addBinderDeadListener(Shizuku.OnBinderDeadListener { userService = null })
        } catch (e: Throwable) { com.jarvis.assistant.util.Swallow.log("ShizukuManager", e) }
    }

    /** Connects (once) to the Shizuku user service that actually runs our shell commands. */
    private fun ensureUserService(timeoutMs: Long): IShizukuUserService? {
        userService?.let { return it }
        if (!hasPermission()) return null
        synchronized(userServiceLock) {
            userService?.let { return it }
            if (!binding) {
                binding = true
                try {
                    Shizuku.bindUserService(userServiceArgs(), connection)
                } catch (t: Throwable) {
                    binding = false
                    Log.w(TAG, "bindUserService failed: ${t.message}")
                    return null
                }
            }
        }
        val deadline = System.currentTimeMillis() + timeoutMs
        while (userService == null && System.currentTimeMillis() < deadline) {
            try { Thread.sleep(50) } catch (e: InterruptedException) { com.jarvis.assistant.util.Swallow.log("ShizukuManager", e) }
        }
        return userService
    }

    /** [cb] runs every time Shizuku becomes usable (right away if it already is). */
    fun whenReady(cb: () -> Unit) {
        readyCallbacks.add(cb)
        if (hasPermission()) cb()
    }

    private fun changed() { try { onChange?.invoke() } catch (e: Throwable) { com.jarvis.assistant.util.Swallow.log("ShizukuManager", e) } }
    private fun fireReady() { if (hasPermission()) readyCallbacks.forEach { try { it() } catch (e: Throwable) { com.jarvis.assistant.util.Swallow.log("ShizukuManager", e) } } }

    fun isInstalled(ctx: Context): Boolean {
        if (!::appContext.isInitialized) appContext = ctx.applicationContext
        return try {
            ctx.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0); true
        } catch (_: Throwable) { false }
    }

    fun isRunning(): Boolean = try { Shizuku.pingBinder() } catch (_: Throwable) { false }

    fun hasPermission(): Boolean = try {
        isRunning() && !Shizuku.isPreV11() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (_: Throwable) { false }

    fun state(ctx: Context): State {
        if (!::appContext.isInitialized) appContext = ctx.applicationContext
        return try {
        when {
            isRunning() && Shizuku.isPreV11() -> State.UNSUPPORTED
            isRunning() && hasPermission() -> State.READY
            isRunning() -> State.NO_PERMISSION
            isInstalled(ctx) -> State.NOT_RUNNING
            else -> State.NOT_INSTALLED
        }
        } catch (_: Throwable) { if (isInstalled(ctx)) State.NOT_RUNNING else State.NOT_INSTALLED }
    }

    /** "root" when Shizuku was started with root, otherwise "adb" (shell). */
    fun mode(): String = try { if (Shizuku.getUid() == 0) "root" else "adb (shell)" } catch (_: Throwable) { "unknown" }

    fun statusText(ctx: Context): String = when (state(ctx)) {
        State.NOT_INSTALLED -> "Shizuku is not installed (optional, gives ARKITAK full control)"
        State.NOT_RUNNING -> "Shizuku is installed but not started: open it and start it"
        State.NO_PERMISSION -> "Shizuku is running: tap Grant to let ARKITAK use it"
        State.READY -> "Active ✓ (${mode()} mode): ARKITAK can grant itself every permission"
        State.UNSUPPORTED -> "This Shizuku version is too old: update Shizuku"
    }

    fun buttonText(ctx: Context): String = when (state(ctx)) {
        State.NOT_INSTALLED -> "Install"
        State.NOT_RUNNING -> "Open"
        State.NO_PERMISSION -> "Grant"
        State.READY -> "Grant all"
        State.UNSUPPORTED -> "Update"
    }

    /**
     * Does the next step: opens the Shizuku download page / the Shizuku app, or shows the permission question.
     * Returns the state it found, so callers can tell the user what to do.
     */
    fun request(ctx: Context): State {
        val app = ctx.applicationContext
        val st = state(app)
        try {
            when (st) {
                State.NOT_INSTALLED, State.UNSUPPORTED -> open(app, Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$SHIZUKU_PACKAGE")),
                    Intent(Intent.ACTION_VIEW, Uri.parse("https://shizuku.rikka.app/download/")))
                State.NOT_RUNNING -> app.packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE)?.let { open(app, it) }
                State.NO_PERMISSION -> Shizuku.requestPermission(REQUEST_CODE)
                State.READY -> { }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "request failed: ${t.message}")
        }
        return st
    }

    private fun open(ctx: Context, vararg intents: Intent) {
        for (i in intents) {
            try { ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); return } catch (e: Throwable) { com.jarvis.assistant.util.Swallow.log("ShizukuManager", e) }
        }
    }

    /** What to tell the user for each state (spoken/shown by ARKITAK). */
    fun howTo(st: State): String = when (st) {
        State.NOT_INSTALLED -> "Shizuku is not installed. I opened its download page. Install it, open it, choose 'Start via Wireless debugging' (Developer options > Wireless debugging > on) and follow its steps, then come back and tap Grant."
        State.NOT_RUNNING -> "Shizuku is installed but not running. I opened it: tap 'Start' (Wireless debugging must be on), then come back and tap Grant."
        State.NO_PERMISSION -> "Shizuku is running. I asked it to let ARKITAK in: tap Allow on the Shizuku question."
        State.READY -> "Shizuku is ready."
        State.UNSUPPORTED -> "This Shizuku is too old. Update it from its page, then try again."
    }

    // ------------------------------------------------------------------ running commands

    private fun legacyNewProcess(cmd: Array<String>): Process {
        // Fallback only: on modern Shizuku this method no longer exists and the call below throws,
        // which is fine - exec() then reports a clear error instead of silently doing nothing.
        val m = Shizuku::class.java.getDeclaredMethod("newProcess", Array<String>::class.java, Array<String>::class.java, String::class.java)
        m.isAccessible = true
        return try {
            m.invoke(null, cmd, null, null) as Process
        } catch (e: java.lang.reflect.InvocationTargetException) {
            throw (e.targetException ?: e)
        }
    }

    private fun execLegacy(command: String, timeoutMs: Long): Result {
        var proc: Process? = null
        return try {
            val p = legacyNewProcess(arrayOf("sh", "-c", command))
            proc = p
            val out = StringBuilder()
            val err = StringBuilder()
            fun pump(stream: java.io.InputStream, sb: StringBuilder) = thread(isDaemon = true) {
                try {
                    stream.bufferedReader().use { r ->
                        val buf = CharArray(2048)
                        while (true) {
                            val n = r.read(buf)
                            if (n < 0) break
                            synchronized(sb) { if (sb.length < MAX_OUTPUT) sb.append(buf, 0, n) }
                        }
                    }
                } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("ShizukuManager", e) }
            }
            val t1 = pump(p.inputStream, out)
            val t2 = pump(p.errorStream, err)
            val finished = p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) { try { p.destroy() } catch (_: Throwable) { /* process cleanup */ }; return Result(false, -2, "Timed out after ${timeoutMs / 1000}s.") }
            t1.join(1500); t2.join(1500)
            val code = try { p.exitValue() } catch (_: Throwable) { 0 }
            val text = (synchronized(out) { out.toString() }.trim() + "\n" + synchronized(err) { err.toString() }.trim()).trim()
            Result(code == 0, code, text.take(MAX_OUTPUT))
        } catch (t: Throwable) {
            try { proc?.destroy() } catch (_: Throwable) { /* process cleanup */ }
            Result(false, -3, "Shizuku could not run it: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    /** Runs [command] with shell rights (blocking). Call from a background thread. Never throws. */
    fun exec(command: String, timeoutMs: Long = 20_000L): Result {
        if (!hasPermission()) return Result(false, -1, "Shizuku is not ready (not running, or ARKITAK has no permission yet).")
        val svc = ensureUserService(6_000L)
        if (svc != null) {
            return try {
                val raw = svc.runCommand(command, timeoutMs)
                val nl = raw.indexOf('\n')
                val code = (if (nl > 0) raw.substring(0, nl) else raw).toIntOrNull() ?: -1
                val out = if (nl >= 0) raw.substring(nl + 1) else ""
                Result(code == 0, code, out.take(MAX_OUTPUT))
            } catch (t: Throwable) {
                userService = null // the helper process likely died: drop it and fall back once
                Log.w(TAG, "user service call failed, falling back: ${t.message}")
                execLegacy(command, timeoutMs)
            }
        }
        return execLegacy(command, timeoutMs)
    }
}
