/*
 * ARKOTAK GUARDIAN — Priority Accessibility Enforcement Pipeline
 * Adapted from AmniShield BlockerService priority ordering (GPL-3.0).
 * Invariant: NEVER calls recycle() on caller-owned rootNode.
 */
package com.arkotak.guardian.blocker

import android.content.Context
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.arkotak.guardian.data.GuardianRepository
import com.arkotak.guardian.keyword.KeywordActionHandler
import com.arkotak.guardian.keyword.KeywordBlocker
import com.arkotak.guardian.reels.ReelActionHandler
import com.arkotak.guardian.reels.ReelBlocker
import com.arkotak.guardian.security.AntiUninstallDetector
import com.arkotak.guardian.website.WebsiteBlockerDetector

object GuardianAccessibilityPipeline {

    @Volatile
    private var lastContentInspectElapsedMs: Long = 0L

    fun onAccessibilityEvent(
        context: Context,
        packageName: String,
        className: String,
        eventType: Int,
        rootNode: AccessibilityNodeInfo?,
        isHomeOrSystemCover: Boolean,
        performBack: () -> Unit,
        performHome: () -> Unit
    ) {
        val pkg = packageName.trim()
        if (pkg.isBlank() || pkg == context.packageName) return
        if (isHomeOrSystemCover) return

        val snap = GuardianRepository.getInstance(context).dataStore.getHotSnapshot()
        if (!snap.monitoringEnabled) return

        val isWindowChange = eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED
        val isContentOrScrollOrText = eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
            eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED ||
            eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED

        if (!isWindowChange && !isContentOrScrollOrText) return

        // Priority 1: Anti-Tamper / Anti-Uninstall Protection
        val tamper = AntiUninstallDetector.inspectForTamperAttempt(context, pkg, className, rootNode)
        if (tamper.detected) {
            AntiUninstallDetector.enforceAntiTamper(context, tamper.reason, performBack, performHome)
            return
        }

        // Priority 2: App Blocker (Manual, Schedule, Quota, Launch Limit, Focus Mode, Strike Mode)
        if (isWindowChange) {
            AppBlocker.recordForegroundTransition(context, pkg)
        }
        if (AppBlocker.interceptIfBlocked(context, pkg, performHome)) {
            return
        }

        // Throttle deeper UI-tree inspection (Website, Keyword, Reels) on rapid scroll/content events
        val nowElapsed = SystemClock.elapsedRealtime()
        if (!isWindowChange && (nowElapsed - lastContentInspectElapsedMs) < 350L) {
            return
        }
        lastContentInspectElapsedMs = nowElapsed

        // Priority 3: Website Blocker across 15+ browsers
        if (WebsiteBlockerDetector.inspectAndBlockIfMatched(context, pkg, rootNode, performBack, performHome)) {
            return
        }

        // Priority 4: Keyword Blocker
        val kwMatch = KeywordBlocker.detectBlockedKeyword(context, pkg, rootNode)
        if (kwMatch.matched && KeywordActionHandler.handleMatch(context, pkg, kwMatch, performBack)) {
            return
        }

        // Priority 5: Reels / Shorts / Spotlight Blocker (with IG DM protection)
        val reel = ReelBlocker.detectShortVideoSurface(context, pkg, className, rootNode)
        if (reel.detected) {
            ReelActionHandler.handleDetection(context, pkg, rootNode, reel, performBack, performHome)
        }
    }
}
