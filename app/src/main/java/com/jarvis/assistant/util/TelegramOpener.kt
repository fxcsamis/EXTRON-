package com.jarvis.assistant.util

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log

/**
 * Opens a Telegram chat / bot directly (deep link), without driving the Telegram UI step by step.
 * Works with the official Telegram app and common forks; falls back to https://t.me/<name>.
 */
object TelegramOpener {

    private const val TAG = "TelegramOpener"

    private val TELEGRAM_PACKAGES = listOf(
        "org.telegram.messenger",
        "org.telegram.messenger.web",
        "org.telegram.plus",
        "org.thunderdog.challegram",
        "nekox.messenger",
        "tw.nekomimi.nekogram"
    )

    data class Result(val success: Boolean, val message: String)

    /** Accepts "@name", "name", "t.me/name" or "https://t.me/name"; returns null if not a valid username. */
    fun normalizeUsername(raw: String): String? {
        var s = raw.trim().removePrefix("@")
        s = s.removePrefix("https://").removePrefix("http://").removePrefix("t.me/").removePrefix("telegram.me/")
        s = s.substringBefore('/').substringBefore('?').replace(" ", "")
        return if (Regex("^[A-Za-z][A-Za-z0-9_]{3,31}$").matches(s)) s else null
    }

    fun open(context: Context, rawUsername: String, startParam: String? = null): Result {
        val username = normalizeUsername(rawUsername)
            ?: return Result(false, "'$rawUsername' is not a valid Telegram username (5-32 letters, digits or underscore).")

        val deepLink = buildString {
            append("tg://resolve?domain=").append(username)
            if (!startParam.isNullOrBlank()) append("&start=").append(Uri.encode(startParam))
        }
        val pm = context.packageManager

        // 1. Installed Telegram app(s) via tg:// deep link
        for (pkg in TELEGRAM_PACKAGES) {
            val installed = try { pm.getLaunchIntentForPackage(pkg) != null } catch (_: Exception) { false }
            if (!installed) continue
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(deepLink)).setPackage(pkg)
            if (ActivityLauncherHelper.startActivitySafely(context, intent)) {
                Log.i(TAG, "Opened @$username in $pkg")
                return Result(true, "Opened the Telegram chat with @$username. This only opens the chat; to read the bot's reply, call inspect_screen.")
            }
        }

        // 2. Any app that handles tg:// or the https link
        for (link in listOf(deepLink, "https://t.me/$username" + if (!startParam.isNullOrBlank()) "?start=${Uri.encode(startParam)}" else "")) {
            if (ActivityLauncherHelper.startActivitySafely(context, Intent(Intent.ACTION_VIEW, Uri.parse(link)))) {
                return Result(true, "Opened @$username via link. If Telegram is not installed this opened in the browser.")
            }
        }
        return Result(false, "Could not open Telegram for @$username.")
    }
}
