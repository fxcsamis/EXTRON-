package com.jarvis.assistant.automation.music

import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.provider.MediaStore
import android.util.Log
import com.jarvis.assistant.util.ActivityLauncherHelper
import com.jarvis.assistant.util.AppLauncher

/**
 * Plays songs through an open-source music app installed on the phone (instead of YouTube).
 * The app is chosen by voice ("use <app name> for music") and remembered; if none is chosen,
 * the first known open-source player found on the phone is used.
 *
 * Direct play uses Android's standard MEDIA_PLAY_FROM_SEARCH intent. Not every app supports it,
 * so the result always says whether direct play was requested or the app was only opened.
 */
object MusicAppController {

    private const val TAG = "MusicApp"
    private const val PREFS = "music_prefs"
    private const val KEY_PACKAGE = "music_package"

    /** Best-effort list of well-known open-source players (package names may differ per build). */
    private val KNOWN_PACKAGES = listOf(
        "com.metrolist.music",
        "com.zionhuang.music",
        "com.dd3boh.outertune",
        "it.vfsfitvnm.vimusic",
        "dev.brahmkshatriya.echo",
        "com.msob7y.namida",
        "org.schabi.newpipe",
        "org.oxycblt.auxio",
        "code.name.monkey.retromusic",
        "io.github.zyrouge.symphony"
    )

    data class Result(val success: Boolean, val directPlay: Boolean, val message: String)

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun isInstalled(c: Context, pkg: String): Boolean =
        try { c.packageManager.getLaunchIntentForPackage(pkg) != null } catch (_: Exception) { false }

    fun currentPackage(c: Context): String? {
        val saved = prefs(c).getString(KEY_PACKAGE, null)
        if (!saved.isNullOrBlank() && isInstalled(c, saved)) return saved
        return KNOWN_PACKAGES.firstOrNull { isInstalled(c, it) }
    }

    /** Saves the music app by its spoken name. Returns the app label, or null if not found. */
    fun setApp(c: Context, spokenName: String): String? {
        val match = AppLauncher.findMatchingApps(c, spokenName).firstOrNull() ?: return null
        prefs(c).edit().putString(KEY_PACKAGE, match.packageName).apply()
        Log.i(TAG, "Music app set to ${match.label} (${match.packageName})")
        return match.label
    }

    fun play(c: Context, query: String): Result {
        val q = query.trim()
        if (q.isEmpty()) return Result(false, false, "No song name was given.")
        val pkg = currentPackage(c)
            ?: return Result(false, false, "No music app is set. Ask the user which installed app to use for music, then call set_music_app(app_name).")
        val pm = c.packageManager

        val playIntent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
            setPackage(pkg)
            putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
            putExtra(SearchManager.QUERY, q)
        }
        if (playIntent.resolveActivity(pm) != null && ActivityLauncherHelper.startActivitySafely(c, playIntent)) {
            return Result(true, true, "Asked $pkg to play \"$q\" directly. This is not yet verified; call inspect_screen to confirm it is playing.")
        }

        val searchIntent = Intent(Intent.ACTION_SEARCH).apply {
            setPackage(pkg)
            putExtra(SearchManager.QUERY, q)
        }
        if (searchIntent.resolveActivity(pm) != null && ActivityLauncherHelper.startActivitySafely(c, searchIntent)) {
            return Result(true, false, "Opened $pkg with a search for \"$q\". It did not accept direct play; inspect_screen and click the first matching song.")
        }

        val launch = pm.getLaunchIntentForPackage(pkg)
        if (launch != null && ActivityLauncherHelper.startActivitySafely(c, launch)) {
            return Result(true, false, "Opened $pkg, but it has no direct play-from-search support. Use inspect_screen, click_ui_element and type_text to search \"$q\" inside the app.")
        }
        return Result(false, false, "Could not open the music app ($pkg).")
    }
}
