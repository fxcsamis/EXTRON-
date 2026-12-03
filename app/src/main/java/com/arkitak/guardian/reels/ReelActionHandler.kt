/*
 * Adapted from AmniShield ReelActionHandler
 * Copyright (C) Alhaq Studio / AmniShield Contributors — GPL-3.0
 */
package com.arkitak.guardian.reels

import android.content.Context
import android.view.accessibility.AccessibilityNodeInfo
import com.arkitak.guardian.blocker.AppBlocker
import com.arkitak.guardian.core.GuardianAuditLogger
import com.arkitak.guardian.core.GuardianConstants
import com.arkitak.guardian.data.GuardianRepository

object ReelActionHandler {

    fun handleDetection(
        context: Context,
        packageName: String,
        rootNode: AccessibilityNodeInfo?,
        detection: ReelBlocker.ReelDetection,
        performBack: () -> Unit,
        performHome: () -> Unit,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (!detection.detected) return false
        val cooldownKey = "reel_${detection.platform}_$packageName"
        if (ReelBlocker.checkAndMarkCooldown(cooldownKey)) return true

        val repo = GuardianRepository.getInstance(context)
        val snap = repo.dataStore.getHotSnapshot()
        repo.dataStore.incrementTodayCounter("reels_intercepted", 1, nowMs)

        GuardianAuditLogger.logBlockingAsync(
            context = context,
            domainType = "REELS",
            target = "${detection.platform}:${detection.surface}",
            action = "INTERCEPTED_MODE_${snap.reelsResponseMode}",
            source = "ACCESSIBILITY",
            details = "package=$packageName"
        )

        when (snap.reelsResponseMode) {
            GuardianConstants.RESPONSE_HOME_FEED_REDIRECT -> {
                if (detection.platform == "TikTok" || detection.platform == "Browser") {
                    runCatching { performBack() }
                    if (detection.platform == "TikTok") {
                        runCatching { performHome() }
                    }
                    AppBlocker.launchBlockScreen(
                        context = context,
                        targetName = "${detection.platform} Short Video",
                        packageName = packageName,
                        source = "REELS_REDIRECT_BLOCK",
                        reason = "${detection.platform} short-form video feed is blocked by Arkitak Guardian.",
                        strictLocked = snap.strictModeEnabled
                    )
                } else {
                    val redirected = HomeFeedNavigator.navigateToHomeFeed(rootNode, packageName, performBack)
                    if (!redirected) {
                        AppBlocker.launchBlockScreen(
                            context = context,
                            targetName = "${detection.platform} Reels/Shorts",
                            packageName = packageName,
                            source = "REELS_REDIRECT_BLOCK",
                            reason = "${detection.platform} short-video feed paused by Arkitak Guardian.",
                            strictLocked = snap.strictModeEnabled
                        )
                    }
                }
            }
            GuardianConstants.RESPONSE_BACK -> {
                runCatching { performBack() }
                if (detection.platform == "TikTok") {
                    runCatching { performHome() }
                    AppBlocker.launchBlockScreen(
                        context = context,
                        targetName = "TikTok Feed",
                        packageName = packageName,
                        source = "REELS_BACK_BLOCK",
                        reason = "TikTok short-video feed blocked by Arkitak Guardian.",
                        strictLocked = snap.strictModeEnabled
                    )
                }
            }
            GuardianConstants.RESPONSE_PAUSE_MINDFUL -> {
                runCatching { performBack() }
                AppBlocker.launchBlockScreen(
                    context = context,
                    targetName = "${detection.platform} Reels/Shorts",
                    packageName = packageName,
                    source = "REELS_MINDFUL_PAUSE",
                    reason = "Short-form video feed paused by Arkitak Guardian.",
                    strictLocked = snap.strictModeEnabled
                )
            }
            else -> { // RESPONSE_HARD_BLOCK
                runCatching { performHome() }
                AppBlocker.launchBlockScreen(
                    context = context,
                    targetName = "${detection.platform} Reels/Shorts",
                    packageName = packageName,
                    source = "REELS_HARD_BLOCK",
                    reason = "${detection.platform} short-video feed blocked by Arkitak Guardian.",
                    strictLocked = snap.strictModeEnabled
                )
            }
        }
        return true
    }
}
