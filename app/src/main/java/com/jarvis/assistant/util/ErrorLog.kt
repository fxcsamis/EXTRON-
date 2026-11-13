package com.jarvis.assistant.util

import android.app.Application
import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Keeps a small error file on the phone so the real reason of a freeze or crash can be seen:
 * uncaught crashes are written here and shown (red) in the next start-up scan log and in Test Mode.
 */
object ErrorLog {

    private const val FILE = "error_log.txt"
    private const val PENDING = "pending_crash.txt"
    private val lock = Any()

    private fun file(c: Context) = File(c.applicationContext.filesDir, FILE)
    private fun stamp() = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date())

    fun install(app: Application) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            val trace = Log.getStackTraceString(error)
            try {
                append(app, "CRASH in ${thread.name}: ${trace.take(1500)}")
            } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("ErrorLog", e) }
            try {
                // The process is about to die, so a popup shown now would vanish with it. Save the crash and
                // show it as a popup the next time ARKITAK starts (see showPendingCrash).
                File(app.filesDir, PENDING).writeText("CRASH in ${thread.name} [${stamp()}]\n" + trace.take(4000))
            } catch (e: Throwable) { com.jarvis.assistant.util.Swallow.log("ErrorLog", e) }
            previous?.uncaughtException(thread, error)
        }
    }

    /** Call once at start-up: if the previous run crashed, show that crash as a popup now (then forget it). */
    fun showPendingCrash(app: Application) {
        try {
            val f = File(app.filesDir, PENDING)
            if (!f.exists()) return
            val text = f.readText()
            f.delete()
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                try {
                    val title = text.lineSequence().firstOrNull().orEmpty()
                    com.jarvis.assistant.ui.popup.DiagnosticsPopup.show(app, "Last run crashed: $title", text)
                } catch (e: Throwable) { com.jarvis.assistant.util.Swallow.log("ErrorLog", e) }
            }, 2500L)
        } catch (e: Throwable) { com.jarvis.assistant.util.Swallow.log("ErrorLog", e) }
    }

    /** Records a caught error and, unless [silent], shows it immediately as a popup (or a notification if the popup cannot be shown). */
    fun record(c: Context, tag: String, message: String, throwable: Throwable? = null, silent: Boolean = false) {
        DebugLog.add("error", "$tag: $message", ok = false)
        val full = if (throwable != null) "$message\n${Log.getStackTraceString(throwable)}" else message
        try {
            append(c, "$tag: ${full.take(1500)}")
        } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("ErrorLog", e) }
        if (!silent) {
            try {
                com.jarvis.assistant.ui.popup.DiagnosticsPopup.show(c, tag, full.take(4000))
            } catch (e: Throwable) { com.jarvis.assistant.util.Swallow.log("ErrorLog", e) }
        }
    }

    /** Non-destructive read of the saved log (unlike takeSaved, does not clear it; Test Mode still uses takeSaved). */
    fun peek(c: Context, maxChars: Int = 4000): String = synchronized(lock) {
        try {
            val f = file(c)
            if (!f.exists()) "(no errors logged yet)" else f.readText().takeLast(maxChars)
        } catch (e: Exception) {
            "(could not read the error log: ${e.message})"
        }
    }

    private fun append(c: Context, text: String) {
        synchronized(lock) {
            val f = file(c)
            if (f.exists() && f.length() > 40_000L) f.delete()
            f.appendText("[${stamp()}] $text\n")
        }
    }

    /** Returns the lines saved since the last call and clears the file. */
    fun takeSaved(c: Context): List<String> {
        synchronized(lock) {
            return try {
                val f = file(c)
                if (!f.exists()) emptyList()
                else {
                    val lines = f.readLines().filter { it.isNotBlank() }
                    f.delete()
                    lines
                }
            } catch (_: Exception) {
                emptyList()
            }
        }
    }
}
