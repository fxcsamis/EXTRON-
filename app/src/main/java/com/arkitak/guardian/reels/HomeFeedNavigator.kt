/*
 * Adapted from AmniShield HomeFeedNavigator
 * Copyright (C) Alhaq Studio / AmniShield Contributors — GPL-3.0
 */
package com.arkitak.guardian.reels

import android.view.accessibility.AccessibilityNodeInfo

object HomeFeedNavigator {

    private val HOME_TAB_IDS = mapOf(
        "com.instagram.android" to listOf(
            "com.instagram.android:id/feed_tab",
            "com.instagram.android:id/tab_bar_home"
        ),
        "com.google.android.youtube" to listOf(
            "com.google.android.youtube:id/tab_home",
            "com.google.android.youtube:id/bottom_bar_home"
        ),
        "app.revanced.android.youtube" to listOf(
            "app.revanced.android.youtube:id/tab_home",
            "app.revanced.android.youtube:id/bottom_bar_home"
        ),
        "app.rvx.android.youtube" to listOf(
            "app.rvx.android.youtube:id/tab_home",
            "app.rvx.android.youtube:id/bottom_bar_home"
        ),
        "com.facebook.katana" to listOf(
            "com.facebook.katana:id/feed_tab",
            "com.facebook.katana:id/tab_bar_home"
        )
    )

    fun navigateToHomeFeed(
        rootNode: AccessibilityNodeInfo?,
        packageName: String,
        performBack: () -> Unit
    ): Boolean {
        if (rootNode != null) {
            val ids = HOME_TAB_IDS[packageName].orEmpty()
            for (id in ids) {
                val nodes = runCatching { rootNode.findAccessibilityNodeInfosByViewId(id) }.getOrNull().orEmpty()
                for (n in nodes) {
                    if (clickSelfOrParent(n)) return true
                }
            }
            val homeNodes = runCatching { rootNode.findAccessibilityNodeInfosByText("Home") }.getOrNull().orEmpty()
            for (n in homeNodes) {
                val desc = n.contentDescription?.toString().orEmpty()
                val text = n.text?.toString().orEmpty()
                if ((desc.equals("Home", ignoreCase = true) || text.equals("Home", ignoreCase = true)) &&
                    !n.isSelected &&
                    clickSelfOrParent(n)
                ) {
                    return true
                }
            }
        }
        runCatching { performBack() }
        return false
    }

    private fun clickSelfOrParent(node: AccessibilityNodeInfo): Boolean {
        if (node.isClickable) {
            return runCatching { node.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)
        }
        var parent = node.parent
        var hops = 0
        while (parent != null && hops < 4) {
            if (parent.isClickable) {
                return runCatching { parent.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)
            }
            parent = parent.parent
            hops++
        }
        return false
    }
}
