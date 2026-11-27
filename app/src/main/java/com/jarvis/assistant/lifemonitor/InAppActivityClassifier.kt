package com.jarvis.assistant.lifemonitor

import android.view.accessibility.AccessibilityNodeInfo
import java.util.Locale

/**
 * Classifies the active in-app screen surface inside popular social, video, and messaging apps
 * (e.g. Instagram Reels vs Feed vs DMs vs Stories, YouTube Shorts vs Video vs Study) using
 * real accessibility node metadata (package, class name, view IDs, and visible labels).
 */
object InAppActivityClassifier {

    const val SUB_REELS = "REELS"
    const val SUB_STORIES = "STORIES"
    const val SUB_SHORTS = "SHORTS"
    const val SUB_FEED = "FEED"
    const val SUB_EXPLORE = "EXPLORE"
    const val SUB_MESSAGING = "MESSAGING"
    const val SUB_CALLS = "CALLS"
    const val SUB_VIDEO_WATCH = "VIDEO_WATCH"
    const val SUB_GAMEPLAY = "GAMEPLAY"
    const val SUB_STUDY = "STUDY"
    const val SUB_GENERAL = "GENERAL"
    const val SUB_ALL = "ALL"

    val TARGETABLE_SUB_ACTIVITIES: Set<String> = setOf(
        SUB_REELS, SUB_STORIES, SUB_SHORTS, SUB_EXPLORE, SUB_VIDEO_WATCH
    )

    data class UiSignalSnapshot(
        val packageName: String,
        val className: String = "",
        val viewIds: List<String> = emptyList(),
        val textsAndDescs: List<String> = emptyList()
    )

    fun extractSignals(
        root: AccessibilityNodeInfo?,
        packageName: String,
        className: String
    ): UiSignalSnapshot {
        if (root == null) return UiSignalSnapshot(packageName = packageName, className = className)
        val viewIds = ArrayList<String>(24)
        val labels = ArrayList<String>(24)
        val stack = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        stack.addLast(root to 0)
        var visited = 0
        while (stack.isNotEmpty() && visited < 80) {
            val (node, depth) = stack.removeLast()
            visited++
            val vid = runCatching { node.viewIdResourceName }.getOrNull().orEmpty().trim()
            if (vid.isNotEmpty() && viewIds.size < 40) {
                viewIds += vid
            }
            val txt = runCatching { node.text?.toString() }.getOrNull().orEmpty().trim()
            if (txt.isNotEmpty() && txt.length <= 64 && labels.size < 40) {
                labels += txt
            }
            val desc = runCatching { node.contentDescription?.toString() }.getOrNull().orEmpty().trim()
            if (desc.isNotEmpty() && desc.length <= 64 && labels.size < 40) {
                labels += desc
            }
            if (depth < 12) {
                val count = runCatching { node.childCount }.getOrDefault(0).coerceAtMost(24)
                for (i in count - 1 downTo 0) {
                    val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
                    stack.addLast(child to (depth + 1))
                }
            }
        }
        return UiSignalSnapshot(
            packageName = packageName,
            className = className,
            viewIds = viewIds,
            textsAndDescs = labels
        )
    }

    fun isFocusedDistractionSubActivity(subActivity: String): Boolean =
        subActivity.uppercase(Locale.US) in TARGETABLE_SUB_ACTIVITIES

    fun classify(snapshot: UiSignalSnapshot): String {
        val pkg = snapshot.packageName.lowercase(Locale.US)
        val cls = snapshot.className.lowercase(Locale.US)
        val ids = snapshot.viewIds.joinToString(" ") { it.lowercase(Locale.US) }
        val textBlob = snapshot.textsAndDescs.joinToString(" ") { it.lowercase(Locale.US) }
        val combined = "$cls $ids $textBlob"

        return when {
            pkg == "com.instagram.android" -> classifyInstagram(ids, cls, textBlob)
            pkg == "com.facebook.katana" || pkg == "com.facebook.lite" -> classifyFacebook(ids, cls, textBlob)
            pkg == "com.google.android.youtube" || pkg == "app.revanced.android.youtube" -> classifyYouTube(ids, cls, textBlob)
            pkg == "com.zhiliaoapp.musically" || pkg == "com.ss.android.ugc.trill" || pkg == "video.like" || pkg == "com.kwai.video" -> {
                when {
                    "inbox" in combined || "direct_message" in combined || "chat_list" in combined -> SUB_MESSAGING
                    else -> SUB_REELS
                }
            }
            pkg == "com.facebook.orca" || pkg == "com.facebook.mlite" -> {
                when {
                    "call" in combined || "rtc" in combined || "video_chat" in combined -> SUB_CALLS
                    "story" in combined || "stories_tray" in ids -> SUB_STORIES
                    else -> SUB_MESSAGING
                }
            }
            pkg == "com.whatsapp" || pkg == "com.whatsapp.w4b" || pkg.startsWith("org.telegram") -> {
                when {
                    "voip" in combined || "incall" in combined || "voice_call" in combined || "video_call" in combined -> SUB_CALLS
                    "status_playback" in ids || "statuses" in ids || "story_viewer" in ids -> SUB_STORIES
                    else -> SUB_MESSAGING
                }
            }
            pkg == "com.snapchat.android" -> {
                when {
                    "spotlight" in combined || "discover" in combined || "opera_viewer" in ids || "story" in ids -> SUB_STORIES
                    else -> SUB_MESSAGING
                }
            }
            ActivityMonitoringEngine.classifyPackage(pkg) == ActivityMonitoringEngine.CAT_GAMING -> SUB_GAMEPLAY
            ActivityMonitoringEngine.classifyPackage(pkg) == ActivityMonitoringEngine.CAT_STUDY -> SUB_STUDY
            else -> SUB_GENERAL
        }
    }

    private fun classifyInstagram(ids: String, cls: String, textBlob: String): String {
        val all = "$cls $ids"
        // Messaging (DMs) check first so replying in DMs to a shared reel link stays distinct when clearly in thread
        if ("direct_thread" in all || "direct_inbox" in all || "thread_fragment" in all ||
            ("message" in ids && "reel" !in ids) || "write a message" in textBlob || "message..." in textBlob
        ) {
            return SUB_MESSAGING
        }
        // Reels viewer / clips tab
        if ("clips_viewer" in all || "clips_tab" in ids || "reels_viewer" in all ||
            "reel_viewer_video" in ids || "clips_media" in ids ||
            ("reels" in textBlob && ("original audio" in textBlob || "remix" in textBlob || "follow" in textBlob) && "story" !in ids) ||
            ("reels_player" in all)
        ) {
            return SUB_REELS
        }
        // Stories viewer / tray
        if ("reel_viewer" in all || "story_viewer" in all || "stories_ring" in ids ||
            "reel_viewer_image" in ids || "story_countdown" in ids || "send message" in textBlob && "reel_viewer" in all
        ) {
            return SUB_STORIES
        }
        // Explore grid / Search
        if ("explore_" in ids || "search_grid" in ids || "top_search_bar" in ids) {
            return SUB_EXPLORE
        }
        // Home feed
        if ("feed_" in ids || "main_feed" in all || "row_feed_" in ids || "like_button" in ids) {
            return SUB_FEED
        }
        return SUB_GENERAL
    }

    private fun classifyFacebook(ids: String, cls: String, textBlob: String): String {
        val all = "$cls $ids"
        if ("fb_shorts" in all || "reels_viewer" in all || "reels_player" in all ||
            ("reels" in textBlob && ("add comment" in textBlob || "remix" in textBlob || "follow" in textBlob))
        ) {
            return SUB_REELS
        }
        if ("story_viewer" in all || "stories_viewer" in all || "story_bucket" in ids || "reply to story" in textBlob) {
            return SUB_STORIES
        }
        if ("watch_feed" in all || "video_player" in ids || "warion" in ids) {
            return SUB_VIDEO_WATCH
        }
        if ("news_feed" in all || "feed_story" in ids || "composer" in ids) {
            return SUB_FEED
        }
        return SUB_GENERAL
    }

    private fun classifyYouTube(ids: String, cls: String, textBlob: String): String {
        val all = "$cls $ids"
        if ("reel_watch" in all || "shorts_player" in all || "reel_recycler" in ids ||
            "shorts_pivot" in ids || "reel_player_page" in ids ||
            ("shorts" in textBlob && ("remix" in textBlob || "subscribe" in textBlob) && "watch_player" !in ids)
        ) {
            return SUB_SHORTS
        }
        if ("lecture" in textBlob || "tutorial" in textBlob || "course" in textBlob ||
            "programming" in textBlob || "mathematics" in textBlob || "english" in textBlob
        ) {
            return SUB_STUDY
        }
        if ("watch_player" in ids || "player_view" in ids || "next_gen_watch" in ids) {
            return SUB_VIDEO_WATCH
        }
        if ("browse" in ids || "results" in ids) {
            return SUB_FEED
        }
        return SUB_GENERAL
    }
}
