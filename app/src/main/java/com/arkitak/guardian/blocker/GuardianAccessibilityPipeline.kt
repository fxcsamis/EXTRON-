/*
 * ARKITAK GUARDIAN — Priority Accessibility Enforcement Pipeline
 * Adapted from AmniShield BlockerService priority ordering (GPL-3.0).
 * Invariant: NEVER calls recycle() on caller-owned rootNode.
 */
package com.arkitak.guardian.blocker

import android.content.Context
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.arkitak.guardian.data.GuardianRepository
import com.arkitak.guardian.keyword.KeywordActionHandler
import com.arkitak.guardian.keyword.KeywordBlocker
import com.arkitak.guardian.reels.ReelActionHandler
import com.arkitak.guardian.reels.ReelBlocker
import com.arkitak.guardian.security.AntiUninstallDetector
import com.arkitak.guardian.website.WebsiteBlockerDetector

object GuardianAccessibilityPipeline {

    @Volatile
    private var lastContentInspectElapsedMs: Long = 0L

    @Volatile
    private var lastInspectedPackage: String = ""

    internal fun resetForTest() {
        lastContentInspectElapsedMs = 0L
        lastInspectedPackage = ""
    }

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

        val isImmediateTrigger = eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED ||
            eventType == AccessibilityEvent.TYPE_VIEW_CLICKED ||
            eventType == AccessibilityEvent.TYPE_VIEW_SELECTED
        val isWindowChange = eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED
        val isContentOrScrollOrText = eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
            eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED ||
            eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED

        if (!isImmediateTrigger && !isContentOrScrollOrText) return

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
        if (AppBlocker.interceptIfBlocked(context, pkg, performHome = performHome, performBack = performBack)) {
            return
        }

        // Throttle deeper UI-tree inspection only for rapid scroll/content events within the SAME package
        val nowElapsed = SystemClock.elapsedRealtime()
        val pkgChanged = pkg != lastInspectedPackage
        if (!isImmediateTrigger && !pkgChanged && (nowElapsed - lastContentInspectElapsedMs) < 180L) {
            return
        }
        lastInspectedPackage = pkg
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
