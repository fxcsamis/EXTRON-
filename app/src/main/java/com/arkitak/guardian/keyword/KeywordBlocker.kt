/*
 * Adapted from AmniShield KeywordBlocker & KeywordActionHandler
 * Copyright (C) Alhaq Studio / AmniShield Contributors — GPL-3.0
 */
package com.arkitak.guardian.keyword

import android.content.Context
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import com.arkitak.guardian.blocker.AppBlocker
import com.arkitak.guardian.blocker.BaseBlocker
import com.arkitak.guardian.core.GuardianAuditLogger
import com.arkitak.guardian.data.GuardianRepository
import com.arkitak.guardian.website.WebsiteBlockerDetector
import java.util.Locale

object KeywordBlocker : BaseBlocker(defaultCooldownMs = 1_200L) {

    data class KeywordMatchResult(
        val matched: Boolean,
        val keyword: String = "",
        val inputNode: AccessibilityNodeInfo? = null
    )

    private val SEARCH_PACKAGES = setOf(
        "com.google.android.youtube",
        "app.revanced.android.youtube",
        "com.google.android.googlequicksearchbox"
    )

    fun isInspectableSearchApp(packageName: String): Boolean =
        WebsiteBlockerDetector.isSupportedBrowser(packageName) || packageName in SEARCH_PACKAGES

    fun matchKeyword(text: String, blockedKeywords: Set<String>): String? {
        if (text.isBlank() || blockedKeywords.isEmpty()) return null
        val lower = text.lowercase(Locale.ROOT)
        for (kw in blockedKeywords) {
            if (kw.length < 2) continue
            if (kw.contains(' ')) {
                if (lower.contains(kw)) return kw
            } else {
                val regex = Regex("\\b${Regex.escape(kw)}\\b", RegexOption.IGNORE_CASE)
                if (regex.containsMatchIn(lower)) return kw
            }
        }
        return null
    }

    /**
     * Inspects editable search/URL nodes without recycling caller [rootNode].
     */
    fun detectBlockedKeyword(
        context: Context,
        packageName: String,
        rootNode: AccessibilityNodeInfo?
    ): KeywordMatchResult {
        val repo = GuardianRepository.getInstance(context)
        val snap = repo.dataStore.getHotSnapshot()
        if (!snap.monitoringEnabled || !snap.keywordFilterEnabled) return KeywordMatchResult(false)
        if (!isInspectableSearchApp(packageName)) return KeywordMatchResult(false)
        val root = rootNode ?: return KeywordMatchResult(false)

        val keywords = repo.getCachedBlockedKeywords()
        if (keywords.isEmpty()) return KeywordMatchResult(false)

        val candidates = ArrayList<AccessibilityNodeInfo>(8)
        collectEditableNodes(root, candidates, depth = 0, maxDepth = 10)
        for (node in candidates) {
            val txt = node.text?.toString().orEmpty()
            if (txt.isBlank()) continue
            val matchedKw = matchKeyword(txt, keywords)
            if (matchedKw != null) {
                return KeywordMatchResult(matched = true, keyword = matchedKw, inputNode = node)
            }
        }
        return KeywordMatchResult(false)
    }

    private fun collectEditableNodes(
        node: AccessibilityNodeInfo,
        out: MutableList<AccessibilityNodeInfo>,
        depth: Int,
        maxDepth: Int
    ) {
        if (depth > maxDepth || out.size >= 12) return
        val cls = node.className?.toString().orEmpty()
        if (!node.isPassword && (node.isEditable || cls.contains("EditText", ignoreCase = true))) {
            out.add(node)
        }
        val count = node.childCount.coerceAtMost(20)
        for (i in 0 until count) {
            val child = try { node.getChild(i) } catch (_: Throwable) { null } ?: continue
            collectEditableNodes(child, out, depth + 1, maxDepth)
        }
    }
}

object KeywordActionHandler {

    fun handleMatch(
        context: Context,
        packageName: String,
        match: KeywordBlocker.KeywordMatchResult,
        performBack: () -> Unit,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (!match.matched) return false
        val key = "kw_${packageName}_${match.keyword}"
        if (KeywordBlockerIsInCooldown(key)) return true
        MarkKeywordCooldown(key)

        // Clear offending text
        match.inputNode?.let { node ->
            runCatching {
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
                }
                node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            }
        }
        runCatching { performBack() }

        val repo = GuardianRepository.getInstance(context)
        repo.dataStore.incrementTodayCounter("blocked_keywords_events", 1, nowMs)
        GuardianAuditLogger.logBlockingAsync(
            context = context,
            domainType = "KEYWORD",
            target = match.keyword,
            action = "KEYWORD_BLOCKED",
            source = "ACCESSIBILITY",
            details = "package=$packageName"
        )

        AppBlocker.launchBlockScreen(
            context = context,
            targetName = "Keyword Filter",
            packageName = packageName,
            source = "KEYWORD_FILTER",
            reason = "Blocked search/keyword rule triggered by Arkitak Guardian.",
            strictLocked = repo.dataStore.getHotSnapshot().strictModeEnabled
        )
        return true
    }

    private val cooldowns = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private fun KeywordBlockerIsInCooldown(key: String): Boolean {
        val last = cooldowns[key] ?: return false
        return android.os.SystemClock.elapsedRealtime() - last < 1_200L
    }

    private fun MarkKeywordCooldown(key: String) {
        cooldowns[key] = android.os.SystemClock.elapsedRealtime()
    }
}
