package com.jarvis.assistant.automation.accessibility

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.delay

/**
 * Presses "Allow" for the person on Android's own permission windows, but only while ARKITAK has asked for something
 * and only in Android's system windows (permission controller, Settings, SystemUI). It never presses Deny/Don't allow,
 * never touches other apps' screens, and stops the moment the permission is really granted (checked, not assumed).
 *
 * Accessibility itself can never be switched on this way: Android requires the person to do that one by hand.
 */
object AutoAllow {

    /** Button labels, best first. Matching is exact (ignoring case), so "Don't allow" can never match "allow". */
    private val BUTTONS = listOf(
        "allow all the time", "allow all", "while using the app", "only while using the app", "allow only while using the app",
        "allow", "start now", "activate this device admin app", "activate", "turn on", "permit", "yes", "ok", "accept",
        "অনুমতি দিন", "অনুমতি দিন।", "শুরু করুন", "চালু করুন", "ঠিক আছে"
    )
    private val ENTIRE_SCREEN = listOf("share entire screen", "entire screen", "full screen")
    private val NEVER = listOf("don't allow", "deny", "cancel", "no", "not now", "reject")

    private fun systemWindow(pkg: String?): Boolean {
        val p = pkg?.lowercase() ?: return false
        return p == "android" || p == "com.android.systemui" || p.contains("permissioncontroller") ||
            p.contains("settings") || p.contains("securitycenter") || p.contains("packageinstaller") || p.startsWith("com.google.android.gms")
    }

    private fun collect(node: AccessibilityNodeInfo?, out: MutableList<AccessibilityNodeInfo>, depth: Int = 0) {
        if (node == null || depth > 30 || out.size > 700) return
        out.add(node)
        for (i in 0 until node.childCount) collect(node.getChild(i), out, depth + 1)
    }

    private fun label(n: AccessibilityNodeInfo): String =
        (n.text?.toString() ?: n.contentDescription?.toString() ?: "").trim().lowercase()

    private suspend fun press(svc: JarvisAccessibilityService, node: AccessibilityNodeInfo): Boolean {
        var cur: AccessibilityNodeInfo? = node
        var up = 0
        while (cur != null && up < 5) {
            if (cur.isClickable && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            cur = cur.parent
            up++
        }
        val r = Rect()
        node.getBoundsInScreen(r)
        return !r.isEmpty && svc.clickAt(r.exactCenterX(), r.exactCenterY())
    }

    private fun roots(svc: JarvisAccessibilityService): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        try { svc.rootInActiveWindow?.let { out.add(it) } } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("AutoAllow", e) }
        try { svc.windows.forEach { w -> w.root?.let { r -> out.add(r) } } } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("AutoAllow", e) }
        return out.filter { systemWindow(it.packageName?.toString()) }
    }

    /** The single switch that belongs to the row/page of [nodes]'s app label, or null if it is not clear which one. */
    private fun switchFor(labelNode: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var cur: AccessibilityNodeInfo? = labelNode.parent
        var up = 0
        while (cur != null && up < 5) {
            val all = ArrayList<AccessibilityNodeInfo>()
            collect(cur, all)
            val switches = all.filter { it.isCheckable }
            if (switches.size == 1) return switches[0]
            if (switches.size > 1) return null  // several rows: do not guess which one is ours
            cur = cur.parent
            up++
        }
        return null
    }

    /**
     * Keeps pressing the right buttons until [done] says the permission is really granted or [timeoutMs] passes.
     * [appLabel] is the name of this app as Settings lists it, used to open its row and switch its toggle.
     */
    suspend fun run(svc: JarvisAccessibilityService, appLabel: String, timeoutMs: Long, done: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        val recent = HashMap<String, Long>()
        fun fresh(key: String): Boolean {
            val now = System.currentTimeMillis()
            if (now - (recent[key] ?: 0L) < 2_500L) return false
            recent[key] = now
            return true
        }
        while (System.currentTimeMillis() < end) {
            if (done()) return true
            var acted = false
            for (root in roots(svc)) {
                val all = ArrayList<AccessibilityNodeInfo>()
                collect(root, all)

                // 1) screen-capture dialog on Android 14+: choose "entire screen" first
                all.firstOrNull { n -> ENTIRE_SCREEN.any { label(n) == it } }?.let { n ->
                    if (fresh("entire")) { press(svc, n); delay(500); acted = true }
                }

                // 2) the Allow-type buttons (best label first)
                val button = BUTTONS.firstNotNullOfOrNull { want ->
                    all.firstOrNull { n -> label(n) == want && n.isEnabled && (n.isClickable || n.parent?.isClickable == true) }
                }
                if (button != null && NEVER.none { label(button) == it } && fresh("btn:" + label(button))) {
                    press(svc, button); delay(600); acted = true
                    continue
                }

                // 3) a Settings page that shows this app: open its row, or switch its toggle on
                val mine = all.firstOrNull { n -> label(n) == appLabel.lowercase() }
                if (mine != null) {
                    val sw = switchFor(mine)
                    if (sw != null) {
                        if (!sw.isChecked && fresh("switch")) { press(svc, sw); delay(700); acted = true }
                    } else if (fresh("row")) {
                        press(svc, mine); delay(700); acted = true
                    }
                } else {
                    // a detail page without the app name: one clear switch that is off
                    val titleHasApp = all.any { n -> label(n).contains(appLabel.lowercase()) }
                    val switches = all.filter { it.isCheckable }
                    if (titleHasApp && switches.size == 1 && !switches[0].isChecked && fresh("switch1")) {
                        press(svc, switches[0]); delay(700); acted = true
                    }
                }
            }
            if (!acted) delay(400)
        }
        return done()
    }
}
