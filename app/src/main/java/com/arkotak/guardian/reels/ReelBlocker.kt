/*
 * Adapted from AmniShield ReelBlocker
 * Copyright (C) Alhaq Studio / AmniShield Contributors — GPL-3.0
 */
package com.arkotak.guardian.reels

import android.content.Context
import android.view.accessibility.AccessibilityNodeInfo
import com.arkotak.guardian.blocker.BaseBlocker
import com.arkotak.guardian.data.GuardianRepository
import com.arkotak.guardian.website.WebsiteBlockerDetector

object ReelBlocker : BaseBlocker(defaultCooldownMs = 850L) {

    data class ReelDetection(
        val detected: Boolean,
        val platform: String = "",
        val surface: String = ""
    )

    private val IG_REEL_VIEW_IDS = listOf(
        "com.instagram.android:id/clips_video_container",
        "com.instagram.android:id/clips_viewer_view_pager",
        "com.instagram.android:id/clips_viewer_recycler_view",
        "com.instagram.android:id/reel_viewer_root"
    )

    private val IG_INBOX_PROTECT_IDS = listOf(
        "com.instagram.android:id/reply_bar_container",
        "com.instagram.android:id/direct_thread_composer",
        "com.instagram.android:id/row_thread_composer_edittext",
        "com.instagram.android:id/thread_title"
    )

    private val YT_SHORTS_VIEW_IDS = listOf(
        "com.google.android.youtube:id/reel_recycler",
        "com.google.android.youtube:id/reel_watch_player",
        "com.google.android.youtube:id/reel_player_page_container",
        "app.revanced.android.youtube:id/reel_recycler",
        "app.revanced.android.youtube:id/reel_watch_player"
    )

    private val FB_REELS_VIEW_IDS = listOf(
        "com.facebook.katana:id/fb_reels_viewer",
        "com.facebook.katana:id/reels_viewer",
        "com.facebook.katana:id/video_reels_container"
    )

    private val SNAP_SPOTLIGHT_VIEW_IDS = listOf(
        "com.snapchat.android:id/spotlight_view",
        "com.snapchat.android:id/spotlight_player"
    )

    private val TIKTOK_PACKAGES = setOf(
        "com.zhiliaoapp.musically",
        "com.ss.android.ugc.trill",
        "com.zhiliaoapp.musically.go"
    )

    private val BROWSER_SHORT_URL_REGEX = Regex(
        "(?i)(?:youtube\\.com/shorts/|youtu\\.be/shorts/|instagram\\.com/reels?/|tiktok\\.com/|facebook\\.com/reel/|fb\\.watch/|snapchat\\.com/spotlight)"
    )

    fun isShortVideoUrl(url: String): Boolean = BROWSER_SHORT_URL_REGEX.containsMatchIn(url)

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

        if (snap.reelsDailyLimit > 0) {
            val todayIntercepted = repo.dataStore.getTodayCounter("reels_intercepted", nowMs)
            // If daily allowance exists and hasn't been reached, allow until limit? If dailyLimit > 0, count below limit only warns/allows.
            if (todayIntercepted < 0) return ReelDetection(false)
        }

        // 1. TikTok
        if (packageName in TIKTOK_PACKAGES && snap.reelsTiktokEnabled) {
            return ReelDetection(true, "TikTok", "short_video_feed")
        }

        val root = rootNode ?: return ReelDetection(false)

        // 2. Instagram Reels (preserving Direct Messages inbox if configured)
        if (packageName == "com.instagram.android" && snap.reelsInstagramEnabled) {
            if (snap.reelsAllowIgInbox && hasAnyViewId(root, IG_INBOX_PROTECT_IDS)) {
                return ReelDetection(false)
            }
            if (hasAnyViewId(root, IG_REEL_VIEW_IDS)) {
                return ReelDetection(true, "Instagram", "instagram_reels")
            }
        }

        // 3. YouTube Shorts
        if ((packageName == "com.google.android.youtube" || packageName == "app.revanced.android.youtube") &&
            snap.reelsYoutubeEnabled
        ) {
            if (hasAnyViewId(root, YT_SHORTS_VIEW_IDS) ||
                className.contains("Shorts", ignoreCase = true)
            ) {
                return ReelDetection(true, "YouTube", "youtube_shorts")
            }
        }

        // 4. Facebook Reels
        if ((packageName == "com.facebook.katana" || packageName == "com.facebook.lite") &&
            snap.reelsFacebookEnabled
        ) {
            if (hasAnyViewId(root, FB_REELS_VIEW_IDS) ||
                className.contains("Reels", ignoreCase = true)
            ) {
                return ReelDetection(true, "Facebook", "facebook_reels")
            }
        }

        // 5. Snapchat Spotlight
        if (packageName == "com.snapchat.android" && snap.reelsSnapchatEnabled) {
            if (hasAnyViewId(root, SNAP_SPOTLIGHT_VIEW_IDS)) {
                return ReelDetection(true, "Snapchat", "snapchat_spotlight")
            }
        }

        // 6. Browser short-video URLs across 15+ browsers
        if (snap.reelsBrowserShortsEnabled && WebsiteBlockerDetector.isSupportedBrowser(packageName)) {
            val url = WebsiteBlockerDetector.extractUrlFromBrowser(root, packageName)
            if (!url.isNullOrBlank() && isShortVideoUrl(url)) {
                return ReelDetection(true, "Browser", "browser_shorts_url")
            }
        }

        return ReelDetection(false)
    }

    private fun hasAnyViewId(root: AccessibilityNodeInfo, ids: List<String>): Boolean {
        for (id in ids) {
            val list = runCatching { root.findAccessibilityNodeInfosByViewId(id) }.getOrNull()
            if (!list.isNullOrEmpty()) return true
        }
        val targetSet = ids.toSet()
        return hasAnyViewIdRecursive(root, targetSet, depth = 0, maxDepth = 8)
    }

    private fun hasAnyViewIdRecursive(
        node: AccessibilityNodeInfo,
        targetIds: Set<String>,
        depth: Int,
        maxDepth: Int
    ): Boolean {
        if (depth > maxDepth) return false
        val id = node.viewIdResourceName
        if (!id.isNullOrBlank() && id in targetIds) return true
        val count = node.childCount.coerceAtMost(24)
        for (i in 0 until count) {
            val child = try { node.getChild(i) } catch (_: Throwable) { null } ?: continue
            if (hasAnyViewIdRecursive(child, targetIds, depth + 1, maxDepth)) return true
        }
        return false
    }
}
