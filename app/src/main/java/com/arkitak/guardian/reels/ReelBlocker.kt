/*
 * Adapted from AmniShield ReelBlocker
 * Copyright (C) Alhaq Studio / AmniShield Contributors — GPL-3.0
 */
package com.arkitak.guardian.reels

import android.content.Context
import android.view.accessibility.AccessibilityNodeInfo
import com.arkitak.guardian.blocker.BaseBlocker
import com.arkitak.guardian.data.GuardianRepository
import com.arkitak.guardian.website.WebsiteBlockerDetector
import java.util.Locale

object ReelBlocker : BaseBlocker(defaultCooldownMs = 2_400L) {

    data class ReelDetection(
        val detected: Boolean,
        val platform: String = "",
        val surface: String = ""
    )

    private val IG_REEL_VIEW_IDS = listOf(
        "com.instagram.android:id/clips_video_container",
        "com.instagram.android:id/clips_viewer_view_pager",
        "com.instagram.android:id/clips_viewer_recycler_view",
        "com.instagram.android:id/reel_viewer_root",
        "com.instagram.android:id/clips_viewer_root",
        "com.instagram.android:id/clips_ufi_container",
        "com.instagram.android:id/clips_author_username"
    )

    private val IG_INBOX_PROTECT_IDS = listOf(
        "com.instagram.android:id/reply_bar_container",
        "com.instagram.android:id/direct_thread_composer",
        "com.instagram.android:id/row_thread_composer_edittext",
        "com.instagram.android:id/thread_title",
        "com.instagram.android:id/direct_inbox_null_state",
        "com.instagram.android:id/direct_inbox_recycler_view"
    )

    private val YT_PACKAGES = setOf(
        "com.google.android.youtube",
        "app.revanced.android.youtube",
        "app.rvx.android.youtube",
        "com.vanced.android.youtube"
    )

    private val YT_SHORTS_ID_MARKERS = listOf(
        "reel_recycler",
        "reel_watch_player",
        "reel_player_page_container",
        "reel_player_overlay",
        "reel_watch_fragment_root",
        "reel_watch_container",
        "reel_progress_bar",
        "shorts_player_view_container"
    )

    private val FB_REELS_VIEW_IDS = listOf(
        "com.facebook.katana:id/fb_reels_viewer",
        "com.facebook.katana:id/reels_viewer",
        "com.facebook.katana:id/video_reels_container",
        "com.facebook.katana:id/fb_shorts_viewer",
        "com.facebook.lite:id/reels_viewer"
    )

    private val SNAP_SPOTLIGHT_VIEW_IDS = listOf(
        "com.snapchat.android:id/spotlight_view",
        "com.snapchat.android:id/spotlight_player"
    )

    private val TIKTOK_PACKAGES = setOf(
        "com.zhiliaoapp.musically",
        "com.ss.android.ugc.trill",
        "com.zhiliaoapp.musically.go",
        "com.ss.android.ugc.aweme",
        "com.ss.android.ugc.aweme.lite",
        "com.ss.android.ugc.tiktok",
        "com.ss.android.ugc.tiktok.lite",
        "com.ss.android.ugc.trill.go"
    )

    private val BROWSER_SHORT_URL_REGEX = Regex(
        "(?i)(?:youtube\\.com/shorts/|youtu\\.be/shorts/|instagram\\.com/reels?/|tiktok\\.com/|facebook\\.com/reel/|fb\\.watch/|snapchat\\.com/spotlight)"
    )

    fun isShortVideoUrl(url: String): Boolean = BROWSER_SHORT_URL_REGEX.containsMatchIn(url)

    fun isTikTokPackage(packageName: String): Boolean {
        val pkg = packageName.trim().lowercase(Locale.ROOT)
        return pkg in TIKTOK_PACKAGES ||
            pkg.startsWith("com.zhiliaoapp.musically") ||
            pkg.startsWith("com.ss.android.ugc.trill") ||
            pkg.startsWith("com.ss.android.ugc.aweme") ||
            pkg.startsWith("com.ss.android.ugc.tiktok")
    }

    /**
     * Evaluates active screen for Reels / Shorts / Spotlight without recycling [rootNode].
     */
    fun detectShortVideoSurface(
        context: Context,
        packageName: String,
        className: String,
        rootNode: AccessibilityNodeInfo?,
        nowMs: Long = System.currentTimeMillis()
    ): ReelDetection {
        val repo = GuardianRepository.getInstance(context)
        val snap = repo.dataStore.getHotSnapshot()
        if (!snap.monitoringEnabled || !snap.reelsBlockerEnabled) return ReelDetection(false)

        val schedules = repo.getCachedSchedules()
        val hasCheatWindow = schedules.any { sch ->
            sch.isEnabled &&
                sch.domainType.equals("REELS", ignoreCase = true) &&
                sch.ruleType.equals("CHEAT", ignoreCase = true) &&
                com.arkitak.guardian.core.ScheduleUtils.isRuleActiveNow(sch, nowMs)
        }
        if (hasCheatWindow) return ReelDetection(false)

        val pkg = packageName.trim().lowercase(Locale.ROOT)

        // 1. TikTok (covers global musically/trill/aweme/tiktok + lite variants)
        val rawDetection: ReelDetection = if (isTikTokPackage(pkg) && snap.reelsTiktokEnabled) {
            ReelDetection(true, "TikTok", "short_video_feed")
        } else {
            val root = rootNode ?: return ReelDetection(false)
            when {
                // 2. Instagram Reels (preserving Direct Messages inbox if configured)
                pkg == "com.instagram.android" && snap.reelsInstagramEnabled -> {
                    val scan = scanTreeMarkers(root, maxDepth = 18, maxNodes = 260)
                    val isInbox = snap.reelsAllowIgInbox && (
                        scan.matchesAnyId(IG_INBOX_PROTECT_IDS) ||
                            scan.hasDirectInboxCue()
                        )
                    if (isInbox) {
                        ReelDetection(false)
                    } else if (scan.matchesAnyId(IG_REEL_VIEW_IDS) ||
                        scan.viewIds.any { it.contains("clips_viewer") || it.contains("clips_video") } ||
                        scan.selectedTabEquals("reels")
                    ) {
                        ReelDetection(true, "Instagram", "instagram_reels")
                    } else {
                        ReelDetection(false)
                    }
                }
                // 3. YouTube Shorts (Litho deep trees + selected Shorts tab + Shorts player UI markers)
                (pkg in YT_PACKAGES || pkg.contains("youtube")) && snap.reelsYoutubeEnabled -> {
                    if (className.contains("Shorts", ignoreCase = true) ||
                        className.contains("ReelWatch", ignoreCase = true)
                    ) {
                        ReelDetection(true, "YouTube", "youtube_shorts")
                    } else {
                        val scan = scanTreeMarkers(root, maxDepth = 18, maxNodes = 260)
                        val isExplicitShortsPlayer = scan.matchesAnyIdSubstring(YT_SHORTS_ID_MARKERS) ||
                            scan.selectedTabEquals("shorts")
                        val isYtShorts = if (scan.hasRegularWatchPlayer && !isExplicitShortsPlayer) {
                            false
                        } else {
                            isExplicitShortsPlayer || scan.looksLikeYouTubeShortsPlayer()
                        }
                        if (isYtShorts) {
                            ReelDetection(true, "YouTube", "youtube_shorts")
                        } else {
                            ReelDetection(false)
                        }
                    }
                }
                // 4. Facebook Reels
                (pkg == "com.facebook.katana" || pkg == "com.facebook.lite") && snap.reelsFacebookEnabled -> {
                    if (className.contains("Reels", ignoreCase = true) ||
                        className.contains("FbShorts", ignoreCase = true)
                    ) {
                        ReelDetection(true, "Facebook", "facebook_reels")
                    } else {
                        val scan = scanTreeMarkers(root, maxDepth = 16, maxNodes = 220)
                        if (scan.matchesAnyId(FB_REELS_VIEW_IDS) ||
                            scan.viewIds.any { it.contains("reels_viewer") || it.contains("fb_shorts") } ||
                            scan.selectedTabEquals("reels")
                        ) {
                            ReelDetection(true, "Facebook", "facebook_reels")
                        } else {
                            ReelDetection(false)
                        }
                    }
                }
                // 5. Snapchat Spotlight
                pkg == "com.snapchat.android" && snap.reelsSnapchatEnabled -> {
                    val scan = scanTreeMarkers(root, maxDepth = 14, maxNodes = 200)
                    if (scan.matchesAnyId(SNAP_SPOTLIGHT_VIEW_IDS) ||
                        scan.viewIds.any { it.contains("spotlight_player") || it.contains("spotlight_view") }
                    ) {
                        ReelDetection(true, "Snapchat", "snapchat_spotlight")
                    } else {
                        ReelDetection(false)
                    }
                }
                // 6. Browser short-video URLs across 15+ browsers
                snap.reelsBrowserShortsEnabled && WebsiteBlockerDetector.isSupportedBrowser(pkg) -> {
                    val url = WebsiteBlockerDetector.extractUrlFromBrowser(root, pkg)
                    if (!url.isNullOrBlank() && isShortVideoUrl(url)) {
                        ReelDetection(true, "Browser", "browser_shorts_url")
                    } else {
                        ReelDetection(false)
                    }
                }
                else -> ReelDetection(false)
            }
        }

        if (!rawDetection.detected) return rawDetection

        if (snap.reelsDailyLimit > 0) {
            val usedAllowance = repo.dataStore.getTodayCounter("reels_allowance_used", nowMs)
            if (usedAllowance < snap.reelsDailyLimit) {
                val allowanceKey = "allowance_${rawDetection.platform}_$pkg"
                if (!isInCooldown(allowanceKey, cooldownMs = 15_000L)) {
                    markCooldown(allowanceKey)
                    repo.dataStore.incrementTodayCounter("reels_allowance_used", 1, nowMs)
                }
                return ReelDetection(false)
            }
        }

        return rawDetection
    }

    private class TreeScanResult {
        val viewIds = HashSet<String>(32)
        val selectedLabels = HashSet<String>(8)
        var hasRemixCue = false
        var hasSubscribeCue = false
        var hasSoundOrAudioCue = false
        var hasSaveAndShareCue = false
        var hasRegularWatchPlayer = false
        var hasDirectHeaderOrComposer = false
        private var sawSave = false
        private var sawShare = false

        fun record(node: AccessibilityNodeInfo) {
            val vid = node.viewIdResourceName?.lowercase(Locale.ROOT)?.trim().orEmpty()
            if (vid.isNotEmpty()) {
                viewIds.add(vid)
                if (vid.endsWith(":id/watch_player") ||
                    vid.endsWith(":id/player_fragment_container") ||
                    vid.endsWith(":id/next_gen_watch_layout")
                ) {
                    hasRegularWatchPlayer = true
                }
                if (vid.contains("direct_inbox") || vid.contains("direct_thread") || vid.contains("reply_bar")) {
                    hasDirectHeaderOrComposer = true
                }
            }

            val txt = node.text?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()
            val desc = node.contentDescription?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()

            if (node.isSelected) {
                if (txt.isNotEmpty()) selectedLabels.add(txt)
                if (desc.isNotEmpty()) selectedLabels.add(desc)
            }

            if (desc == "remix" || txt == "remix" || desc.contains("remix this short")) {
                hasRemixCue = true
            }
            if (txt == "subscribe" || desc == "subscribe" || desc.startsWith("subscribe to ")) {
                hasSubscribeCue = true
            }
            if (desc.contains("original sound") || desc.contains("use this sound") || vid.contains("sound_button")) {
                hasSoundOrAudioCue = true
            }
            if (txt == "save" || desc == "save" || desc == "save to playlist") sawSave = true
            if (txt == "share" || desc == "share") sawShare = true
            hasSaveAndShareCue = sawSave && sawShare

            if (txt == "message..." || desc == "direct messages" || desc == "chats") {
                hasDirectHeaderOrComposer = true
            }
        }

        fun matchesAnyId(exactIds: List<String>): Boolean = exactIds.any { it in viewIds }

        fun matchesAnyIdSubstring(markers: List<String>): Boolean =
            viewIds.any { id -> markers.any { marker -> id.contains(marker) } }

        fun selectedTabEquals(label: String): Boolean =
            selectedLabels.any { it == label || it.startsWith("$label,") || it.startsWith("$label tab") }

        fun hasDirectInboxCue(): Boolean = hasDirectHeaderOrComposer

        fun looksLikeYouTubeShortsPlayer(): Boolean {
            if (hasRegularWatchPlayer) return false
            return (hasRemixCue && (hasSubscribeCue || hasSoundOrAudioCue || hasSaveAndShareCue))
        }
    }

    private fun scanTreeMarkers(
        root: AccessibilityNodeInfo,
        maxDepth: Int,
        maxNodes: Int
    ): TreeScanResult {
        val result = TreeScanResult()
        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>(48)
        queue.addLast(root to 0)
        var visited = 0

        while (queue.isNotEmpty() && visited < maxNodes) {
            val (node, depth) = queue.removeFirst()
            visited++
            result.record(node)

            if (depth >= maxDepth) continue
            val count = node.childCount.coerceAtMost(28)
            for (i in 0 until count) {
                val child = try { node.getChild(i) } catch (_: Throwable) { null } ?: continue
                queue.addLast(child to (depth + 1))
            }
        }
        return result
    }
}
