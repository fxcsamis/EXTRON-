/*
 * Adapted from AmniShield WebsiteBlockerDetector & BrowserURLTracker
 * Copyright (C) Alhaq Studio / AmniShield Contributors — GPL-3.0
 */
package com.arkitak.guardian.website

import android.content.Context
import android.view.accessibility.AccessibilityNodeInfo
import com.arkitak.guardian.blocker.AppBlocker
import com.arkitak.guardian.blocker.BaseBlocker
import com.arkitak.guardian.core.GuardianAuditLogger
import com.arkitak.guardian.data.GuardianRepository
import java.util.Locale

object WebsiteBlockerDetector : BaseBlocker(defaultCooldownMs = 1_200L) {

    data class WebsiteMatch(
        val blocked: Boolean,
        val matchedDomain: String = "",
        val url: String = ""
    )

    private val BROWSER_URL_BAR_IDS = mapOf(
        "com.android.chrome" to listOf("com.android.chrome:id/url_bar"),
        "com.chrome.beta" to listOf("com.chrome.beta:id/url_bar"),
        "com.chrome.dev" to listOf("com.chrome.dev:id/url_bar"),
        "com.chrome.canary" to listOf("com.chrome.canary:id/url_bar"),
        "com.sec.android.app.sbrowser" to listOf("com.sec.android.app.sbrowser:id/location_bar_edit_text"),
        "com.microsoft.emmx" to listOf("com.microsoft.emmx:id/url_bar"),
        "com.brave.browser" to listOf("com.brave.browser:id/url_bar"),
        "org.mozilla.firefox" to listOf(
            "org.mozilla.firefox:id/mozac_browser_toolbar_url_view",
            "org.mozilla.firefox:id/url_bar_title"
        ),
        "org.mozilla.focus" to listOf("org.mozilla.focus:id/display_url"),
        "com.opera.browser" to listOf("com.opera.browser:id/url_field"),
        "com.opera.mini.native" to listOf("com.opera.mini.native:id/url_field"),
        "com.duckduckgo.mobile.android" to listOf("com.duckduckgo.mobile.android:id/omnibarTextInput"),
        "com.kiwibrowser.browser" to listOf("com.kiwibrowser.browser:id/url_bar"),
        "com.vivaldi.browser" to listOf("com.vivaldi.browser:id/url_bar"),
        "com.mi.globalbrowser" to listOf("com.mi.globalbrowser:id/url"),
        "com.UCMobile.intl" to listOf("com.UCMobile.intl:id/url_text")
    )

    fun isSupportedBrowser(packageName: String): Boolean {
        val pkg = packageName.trim()
        return pkg in BROWSER_URL_BAR_IDS ||
            pkg.contains("browser", ignoreCase = true) ||
            pkg.contains("chrome", ignoreCase = true) ||
            pkg.contains("firefox", ignoreCase = true)
    }

    /**
     * Extracts active URL from supported browser without recycling [rootNode].
     */
    fun extractUrlFromBrowser(rootNode: AccessibilityNodeInfo?, packageName: String): String? {
        val root = rootNode ?: return null
        val ids = BROWSER_URL_BAR_IDS[packageName].orEmpty()
        for (id in ids) {
            val nodes = runCatching { root.findAccessibilityNodeInfosByViewId(id) }.getOrNull().orEmpty()
            for (n in nodes) {
                val txt = n.text?.toString()?.trim().orEmpty()
                if (txt.contains('.') && !txt.contains(' ')) return txt
            }
        }
        return findUrlLikeNode(root, depth = 0, maxDepth = 6)
    }

    private fun findUrlLikeNode(node: AccessibilityNodeInfo, depth: Int, maxDepth: Int): String? {
        if (depth > maxDepth) return null
        val idName = node.viewIdResourceName?.lowercase(Locale.ROOT).orEmpty()
        val txt = node.text?.toString()?.trim().orEmpty()
        if ((idName.contains("url") || idName.contains("address") || idName.contains("omnibar")) &&
            txt.contains('.') && !txt.contains(' ')
        ) {
            return txt
        }
        val count = node.childCount.coerceAtMost(18)
        for (i in 0 until count) {
            val child = try { node.getChild(i) } catch (_: Throwable) { null } ?: continue
            val found = findUrlLikeNode(child, depth + 1, maxDepth)
            if (found != null) return found
        }
        return null
    }

    fun extractHost(rawUrlOrDomain: String): String {
        var s = rawUrlOrDomain.trim().lowercase(Locale.ROOT)
        if (s.startsWith("http://")) s = s.substring(7)
        else if (s.startsWith("https://")) s = s.substring(8)
        if (s.startsWith("www.")) s = s.substring(4)
        val cut = s.indexOfAny(charArrayOf('/', ':', '?', '#', '\\'))
        if (cut != -1) s = s.substring(0, cut)
        return s.trim().trimEnd('.')
    }

    fun isDomainMatched(host: String, domainSet: Set<String>): String? {
        val cleanHost = extractHost(host)
        if (cleanHost.isBlank() || !cleanHost.contains('.')) return null
        if (cleanHost in domainSet) return cleanHost
        for (ruleDomain in domainSet) {
            if (cleanHost.endsWith(".$ruleDomain")) {
                return ruleDomain
            }
        }
        return null
    }

    fun evaluateUrl(
        context: Context,
        rawUrl: String
    ): WebsiteMatch {
        val repo = GuardianRepository.getInstance(context)
        val snap = repo.dataStore.getHotSnapshot()
        if (!snap.monitoringEnabled || !snap.websiteBlockerEnabled) return WebsiteMatch(false)

        val host = extractHost(rawUrl)
        if (host.isBlank() || !host.contains('.')) return WebsiteMatch(false)

        if (isDomainMatched(host, repo.getCachedAllowlistedDomains()) != null) {
            return WebsiteMatch(false, url = rawUrl)
        }

        val matched = isDomainMatched(host, repo.getCachedBlockedDomains())
            ?: repo.domainBlocklistEngine.findMatchingSuffix(host)
        return if (matched != null) {
            WebsiteMatch(blocked = true, matchedDomain = matched, url = rawUrl)
        } else {
            WebsiteMatch(false, url = rawUrl)
        }
    }

    fun inspectAndBlockIfMatched(
        context: Context,
        packageName: String,
        rootNode: AccessibilityNodeInfo?,
        performBack: () -> Unit,
        performHome: () -> Unit,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        val repo = GuardianRepository.getInstance(context)
        val snap = repo.dataStore.getHotSnapshot()
        if (!snap.monitoringEnabled || !snap.websiteBlockerEnabled) return false
        if (!isSupportedBrowser(packageName)) return false

        val url = extractUrlFromBrowser(rootNode, packageName) ?: return false
        val match = evaluateUrl(context, url)
        if (!match.blocked) return false

        if (checkAndMarkCooldown("web_${match.matchedDomain}")) return true

        repo.dataStore.incrementTodayCounter("blocked_websites_events", 1, nowMs)
        GuardianAuditLogger.logBlockingAsync(
            context = context,
            domainType = "WEBSITE",
            target = match.matchedDomain,
            action = "WEBSITE_BLOCKED",
            source = "ACCESSIBILITY",
            details = "browser=$packageName, url=${match.url.take(120)}"
        )

        runCatching { performBack() }
        runCatching { performHome() }
        AppBlocker.launchBlockScreen(
            context = context,
            targetName = match.matchedDomain,
            packageName = packageName,
            source = "WEBSITE_BLOCKER",
            reason = "Access to '${match.matchedDomain}' is blocked by Arkitak Guardian.",
            strictLocked = snap.strictModeEnabled
        )
        return true
    }
}
