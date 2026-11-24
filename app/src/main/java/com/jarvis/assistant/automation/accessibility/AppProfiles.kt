package com.jarvis.assistant.automation.accessibility

import android.content.Context
import android.util.Log
import androidx.core.content.pm.PackageInfoCompat

/**
 * Per-app shortcuts.
 *
 * 1) Label aliases: the same button is named differently in every app and language ("Create story", "Add to story",
 *    "স্টোরি তৈরি"). When a spoken target finds nothing, UiGroundingEngine retries with these names for the app on screen,
 *    so ARKITAK finds the button on the first try instead of scrolling and guessing.
 * 2) Remembered deep links: which link actually opened a screen in this app version, and which links failed, so the
 *    slow trial-and-error is only ever done once per app version.
 *
 * Everything here is learned from, or checked against, the real screen. No label is ever pretended to be on screen.
 */
object AppProfiles {
    private const val TAG = "AppProfiles"
    private const val PREFS = "arkitak_app_profiles"
    private const val FAIL_LIMIT = 2

    data class Profile(val name: String, val packages: Set<String>, val aliases: Map<String, List<String>>)

    private val PROFILES = listOf(
        Profile(
            "Facebook", setOf("com.facebook.katana", "com.facebook.lite"),
            mapOf(
                "story" to listOf("create story", "add to story", "add story", "your story", "স্টোরি তৈরি", "স্টোরি"),
                "post" to listOf("what's on your mind", "create a post", "post", "পোস্ট"),
                "search" to listOf("search facebook", "search", "খুঁজুন", "সার্চ"),
                "notifications" to listOf("notifications", "নোটিফিকেশন"),
                "menu" to listOf("menu", "মেনু"),
                "home" to listOf("home", "হোম"),
                "reels" to listOf("reels", "video", "রিলস")
            )
        ),
        Profile(
            "Messenger", setOf("com.facebook.orca", "com.facebook.mlite"),
            mapOf(
                "search" to listOf("search", "খুঁজুন"),
                "new message" to listOf("new message", "compose", "নতুন মেসেজ"),
                "chats" to listOf("chats", "চ্যাট"),
                "send" to listOf("send", "পাঠান"),
                "call" to listOf("voice call", "audio call", "call", "কল"),
                "video call" to listOf("video call", "ভিডিও কল")
            )
        ),
        Profile(
            "WhatsApp", setOf("com.whatsapp", "com.whatsapp.w4b"),
            mapOf(
                "search" to listOf("search", "খুঁজুন"),
                "new chat" to listOf("new chat", "নতুন চ্যাট"),
                "send" to listOf("send", "পাঠান"),
                "call" to listOf("voice call", "call", "কল"),
                "video call" to listOf("video call", "ভিডিও কল"),
                "attach" to listOf("attach", "সংযুক্ত")
            )
        ),
        Profile(
            "YouTube", setOf("com.google.android.youtube", "app.revanced.android.youtube"),
            mapOf(
                "search" to listOf("search", "সার্চ"),
                "subscribe" to listOf("subscribe", "সাবস্ক্রাইব"),
                "like" to listOf("like this video", "like", "লাইক"),
                "skip ad" to listOf("skip ad", "skip ads", "skip"),
                "fullscreen" to listOf("enter fullscreen", "fullscreen", "full screen")
            )
        ),
        Profile(
            "Instagram", setOf("com.instagram.android"),
            mapOf(
                "story" to listOf("your story", "add to story", "create story"),
                "reels" to listOf("reels"),
                "search" to listOf("search and explore", "search"),
                "home" to listOf("home"),
                "new post" to listOf("create", "new post"),
                "messages" to listOf("messages", "direct", "message")
            )
        ),
        Profile(
            "Telegram", setOf("org.telegram.messenger", "org.telegram.messenger.web", "org.thunderdog.challegram"),
            mapOf(
                "search" to listOf("search"),
                "new message" to listOf("new message", "compose"),
                "send" to listOf("send"),
                "menu" to listOf("open navigation menu", "menu")
            )
        ),
        Profile(
            "Chrome", setOf("com.android.chrome", "com.chrome.beta", "com.brave.browser"),
            mapOf(
                "address bar" to listOf("search or type web address", "search or type url", "url bar"),
                "menu" to listOf("more options", "customize and control google chrome"),
                "tabs" to listOf("switch or close tabs", "tabs"),
                "new tab" to listOf("new tab")
            )
        ),
        Profile(
            "Settings", setOf("com.android.settings"),
            mapOf("search" to listOf("search settings", "search"))
        ),
        Profile(
            "Gmail", setOf("com.google.android.gm"),
            mapOf(
                "compose" to listOf("compose", "write"),
                "search" to listOf("search in mail", "search"),
                "send" to listOf("send", "পাঠান")
            )
        ),
        Profile(
            "Spotify", setOf("com.spotify.music"),
            mapOf(
                "search" to listOf("search"),
                "play" to listOf("play", "shuffle play"),
                "next" to listOf("next", "skip next")
            )
        ),
        Profile(
            "ChatGPT", setOf("com.openai.chatgpt"),
            mapOf(
                "search" to listOf("search", "search the web"),
                "prompt" to listOf("ask anything", "message chatgpt", "message", "reply to chatgpt"),
                "message" to listOf("ask anything", "message chatgpt", "message"),
                "ask" to listOf("ask anything", "message chatgpt", "message"),
                "send" to listOf("send prompt", "send message", "send", "stop streaming")
            )
        ),
        Profile(
            "TikTok", setOf("com.zhiliaoapp.musically", "com.ss.android.ugc.trill", "com.ss.android.ugc.aweme"),
            mapOf(
                "search" to listOf("search", "find related content", "search bar", "search tiktok"),
                "search bar" to listOf("search", "find related content", "search tiktok"),
                "send" to listOf("search", "send", "post"),
                "comment" to listOf("add comment...", "comment")
            )
        )
    )

    fun forPackage(pkg: String?): Profile? {
        val p = pkg?.lowercase().orEmpty()
        if (p.isEmpty()) return null
        return PROFILES.firstOrNull { p in it.packages }
    }

    /** Extra names to try for [target] in the app [pkg]; empty when the app has no profile or no alias for it. */
    fun aliasesFor(pkg: String?, target: String): List<String> {
        val profile = forPackage(pkg) ?: return emptyList()
        val t = target.trim().lowercase()
        if (t.isEmpty()) return emptyList()
        val out = LinkedHashSet<String>()
        for ((key, names) in profile.aliases) {
            if (t == key || t.contains(key) || key.contains(t)) out.addAll(names)
        }
        out.remove(t)
        return out.toList()
    }

    // ------------------------------------------------------------ remembered deep links

    private fun versionOf(ctx: Context, pkg: String): Long = try {
        PackageInfoCompat.getLongVersionCode(ctx.packageManager.getPackageInfo(pkg, 0))
    } catch (_: Exception) {
        0L
    }

    private fun key(ctx: Context, pkg: String, what: String, link: String? = null) =
        "$what|$pkg|${versionOf(ctx, pkg)}" + (if (link != null) "|$link" else "")

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** The link that last really opened the wanted screen in this version of the app, if any. */
    fun rememberedLink(ctx: Context, pkg: String, purpose: String): String? =
        prefs(ctx).getString(key(ctx, pkg, "ok-$purpose"), null)

    fun markLinkWorked(ctx: Context, pkg: String, purpose: String, link: String) {
        prefs(ctx).edit()
            .putString(key(ctx, pkg, "ok-$purpose"), link)
            .remove(key(ctx, pkg, "fail-$purpose", link))
            .apply()
        Log.i(TAG, "link worked for $purpose in $pkg: $link")
    }

    /** A link is only skipped after it has failed [FAIL_LIMIT] times, so one slow load cannot blacklist a good link. */
    fun markLinkFailed(ctx: Context, pkg: String, purpose: String, link: String) {
        val k = key(ctx, pkg, "fail-$purpose", link)
        val p = prefs(ctx)
        p.edit().putInt(k, p.getInt(k, 0) + 1).apply()
    }

    fun shouldSkipLink(ctx: Context, pkg: String, purpose: String, link: String): Boolean =
        prefs(ctx).getInt(key(ctx, pkg, "fail-$purpose", link), 0) >= FAIL_LIMIT
}
