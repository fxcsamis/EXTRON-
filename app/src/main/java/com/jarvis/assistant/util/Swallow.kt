package com.jarvis.assistant.util

import android.util.Log

/**
 * Replaces the old empty `catch (_: Exception) {}` blocks. The error is still ignored (same behaviour as before), but
 * it is no longer invisible: it shows up in logcat as "Swallowed". Log.d lines are removed from release builds by
 * the ProGuard rules, so this costs nothing in the installed APK.
 */
object Swallow {
    fun log(where: String, e: Throwable) {
        Log.d("Swallowed", "$where: ${e.javaClass.simpleName}: ${e.message}")
    }
}
