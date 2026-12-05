/*
 * Adapted from AmniShield ReelActionHandler
 * Copyright (C) Alhaq Studio / AmniShield Contributors — GPL-3.0
 */
package com.arkitak.guardian.reels

import android.content.Context
import android.view.accessibility.AccessibilityNodeInfo
import com.arkitak.guardian.blocker.GuardianOverlayManager
import com.arkitak.guardian.core.GuardianAuditLogger
import com.arkitak.guardian.core.GuardianConstants
import com.arkitak.guardian.data.GuardianRepository

object ReelActionHandler {

    private const val REEL_EXIT_COOLDOWN_MS = 2_400L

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
        if (ReelBlocker.checkAndMarkCooldown(cooldownKey, cooldownMs = REEL_EXIT_COOLDOWN_MS)) return true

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

        // Never show a Paused overlay on Reels/Shorts interception.
        GuardianOverlayManager.dismiss()

        when (snap.reelsResponseMode) {
            GuardianConstants.RESPONSE_HOME_FEED_REDIRECT -> {
                if (detection.platform == "TikTok" || detection.platform == "Browser") {
                    runCatching { performBack() }
                } else {
                    HomeFeedNavigator.navigateToHomeFeed(rootNode, packageName, performBack)
                }
            }
            GuardianConstants.RESPONSE_HARD_BLOCK -> {
                runCatching { performHome() }
            }
            else -> {
                // RESPONSE_BACK (and legacy RESPONSE_PAUSE_MINDFUL): strict 1-step Back to main feed, zero overlay.
                runCatching { performBack() }
            }
        }
        return true
    }
}
