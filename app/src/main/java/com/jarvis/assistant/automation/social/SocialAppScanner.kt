package com.jarvis.assistant.automation.social

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.net.Uri
import android.view.accessibility.AccessibilityNodeInfo
import com.jarvis.assistant.automation.accessibility.AppProfiles
import com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService
import com.jarvis.assistant.ui.home.MainActivity
import com.jarvis.assistant.util.PermissionFix
import com.jarvis.assistant.util.PermissionHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Facebook Story and Messenger unread messages, done through the Accessibility service (the user's own screen,
 * with the permission they granted).
 *
 * Honest limits (none of this could be run on a real phone while writing it):
 *  - Facebook has no documented deep link for "create story". [openStoryScreen] tries several candidate links and
 *    CHECKS the screen afterwards; if none lands on the Create-story screen it falls back to tapping the button.
 *  - Messenger may not expose unread state to Accessibility. When it does not, the result says so instead of guessing.
 *  - Other Messenger accounts' unread counts are not read (account switching is not implemented).
 */
object SocialAppScanner {

    val FACEBOOK_PKGS = listOf("com.facebook.katana", "com.facebook.lite")
    val MESSENGER_PKGS = listOf("com.facebook.orca", "com.facebook.mlite")

    data class Outcome(
        val success: Boolean,
        val message: String,
        val rows: List<String> = emptyList(),
        /** When set, the failure is a missing permission and the popup shows an ENABLE NOW button for it. */
        val fix: PermissionFix.Kind? = null
    )

    fun installedPackage(ctx: Context, candidates: List<String>): String? =
        candidates.firstOrNull { pkg ->
            try { ctx.packageManager.getPackageInfo(pkg, 0); true } catch (_: Exception) { false }
        }

    // ------------------------------------------------------------------ shared helpers & Shizuku bridge

    private enum class UiBackend { ACCESSIBILITY, SHIZUKU_SHELL }

    /**
     * Ensures Accessibility is running, auto-enabling via Shizuku if connected.
     * If AMS still hasn't bound Accessibility and Shizuku is connected, falls back seamlessly to UIAutomator shell driver.
     */
    private suspend fun resolveBackend(ctx: Context): Pair<UiBackend?, Outcome?> {
        if (JarvisAccessibilityService.isRunning()) return UiBackend.ACCESSIBILITY to null
        if (com.jarvis.assistant.shizuku.ShizukuManager.hasPermission()) {
            com.jarvis.assistant.shizuku.ShizukuGrant.ensureAccessibilityConnected(ctx, 2_200L)
            if (JarvisAccessibilityService.isRunning()) return UiBackend.ACCESSIBILITY to null
            return UiBackend.SHIZUKU_SHELL to null
        }
        var st = PermissionHelper.accessibilityState(ctx)
        if (st == PermissionHelper.A11yState.ENABLED_NOT_CONNECTED) {
            repeat(10) {
                if (st == PermissionHelper.A11yState.CONNECTED) return@repeat
                delay(250); st = PermissionHelper.accessibilityState(ctx)
            }
        }
        val err = when (st) {
            PermissionHelper.A11yState.CONNECTED -> null
            PermissionHelper.A11yState.ENABLED_NOT_CONNECTED -> Outcome(
                false,
                "Settings-এ Accessibility ON দেখাচ্ছে, কিন্তু ARKITAK-এর সার্ভিস এখনো connect হয়নি (Android সেটা ঘুম পাড়িয়ে রেখেছে)। Settings-এ গিয়ে ARKITAK একবার OFF করে আবার ON করুন (অথবা Advanced Access থেকে Shizuku কানেক্ট করুন)।",
                fix = PermissionFix.Kind.ACCESSIBILITY
            )
            PermissionHelper.A11yState.OFF -> Outcome(
                false,
                "Accessibility সত্যিই OFF (এবং Shizuku কানেক্টেড নয়), তাই ARKITAK অন্য অ্যাপের স্ক্রিনে ট্যাপ বা পড়তে পারছে না।",
                fix = PermissionFix.Kind.ACCESSIBILITY
            )
        }
        return if (err == null) UiBackend.ACCESSIBILITY to null else null to err
    }

    private fun launch(ctx: Context, pkg: String): Boolean = try {
        val i = ctx.packageManager.getLaunchIntentForPackage(pkg) ?: return false
        ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED))
        true
    } catch (_: Exception) { false }

    /** Brings ARKITAK back to the front (the overlay permission allows this from the background). */
    fun returnToArkitak(ctx: Context) {
        try {
            ctx.startActivity(
                Intent(ctx, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            )
        } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("SocialAppScanner", e) }
    }

    private suspend fun waitForApp(pkg: String, backend: UiBackend, timeoutMs: Long): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (backend == UiBackend.ACCESSIBILITY) {
                val root = JarvisAccessibilityService.instance?.getActiveRootNode()
                if (root != null && root.packageName?.toString() == pkg && root.childCount > 0) return true
            } else {
                val (_, nodes) = com.jarvis.assistant.shizuku.tools.ShizukuScreenDriver.dumpNodes()
                if (nodes.any { it.pkg == pkg }) return true
            }
            delay(200)
        }
        return false
    }

    private fun label(n: AccessibilityNodeInfo): String =
        listOfNotNull(n.text?.toString(), n.contentDescription?.toString()).joinToString(" | ").trim()

    private fun walk(node: AccessibilityNodeInfo?, depth: Int, out: MutableList<AccessibilityNodeInfo>) {
        if (node == null || depth > 40 || out.size > 1500) return
        out.add(node)
        for (i in 0 until node.childCount) walk(node.getChild(i), depth + 1, out)
    }

    private fun allNodes(root: AccessibilityNodeInfo): List<AccessibilityNodeInfo> =
        ArrayList<AccessibilityNodeInfo>().also { list -> walk(root, 0, list) }

    private fun freshRoot(): AccessibilityNodeInfo? = JarvisAccessibilityService.instance?.getActiveRootNode()

    private fun visibleLabels(backend: UiBackend): List<String> {
        return if (backend == UiBackend.ACCESSIBILITY) {
            val root = freshRoot() ?: return emptyList()
            allNodes(root).map { label(it) }.filter { it.isNotBlank() }.distinct()
        } else {
            val (_, nodes) = com.jarvis.assistant.shizuku.tools.ShizukuScreenDriver.dumpNodes()
            nodes.map { listOf(it.text, it.contentDesc).filter { s -> s.isNotBlank() }.joinToString(" | ") }
                .filter { it.isNotBlank() }.distinct()
        }
    }

    // ------------------------------------------------------------------ Facebook Story

    private val CREATE_STORY_BTN_RX = Regex("(create|add)( a| to)?( your)? story|^story$|your story|স্টোরি|গল্প", RegexOption.IGNORE_CASE)
    private val STORY_TILES = listOf("text", "music", "collage")

    /** True when the screen on display is the Create-story screen (it shows the Text / Music / Collage tiles). */
    private fun onCreateStoryScreen(backend: UiBackend): Boolean {
        val labels = visibleLabels(backend).map { it.lowercase() }
        return STORY_TILES.count { t -> labels.any { it == t || it.startsWith("$t |") || it.endsWith("| $t") } } >= 2
    }

    /** Candidate deep links. Not documented by Facebook, so each is verified on screen before it counts. */
    private val STORY_LINKS = listOf(
        "fb://story_camera", "fb://storycamera", "fb://story_composer", "fb://stories/create", "fb://create_story"
    )

    /** Gets to the Create-story screen as directly as possible and says HOW it got there. */
    suspend fun openStoryScreen(ctx: Context): Outcome {
        val app = ctx.applicationContext
        val pkg = installedPackage(app, FACEBOOK_PKGS)
            ?: return Outcome(false, "Facebook বা Facebook Lite কোনোটাই ইনস্টল করা নেই।")
        val (backend, err) = resolveBackend(app)
        if (err != null || backend == null) return err ?: Outcome(false, "UI backend unavailable.")

        val remembered = AppProfiles.rememberedLink(app, pkg, "story")
        val candidates = (listOfNotNull(remembered) + STORY_LINKS.filter { it != remembered })
            .filter { it == remembered || !AppProfiles.shouldSkipLink(app, pkg, "story", it) }
        for (link in candidates) {
            try {
                app.startActivity(
                    Intent(Intent.ACTION_VIEW, Uri.parse(link)).setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (_: ActivityNotFoundException) { AppProfiles.markLinkFailed(app, pkg, "story", link); continue } catch (_: Exception) { continue }
            waitForApp(pkg, backend, 3_000)
            delay(700)
            if (onCreateStoryScreen(backend)) {
                AppProfiles.markLinkWorked(app, pkg, "story", link)
                return Outcome(true, "সরাসরি লিংক ($link) দিয়ে Create story স্ক্রিনে পৌঁছেছি।")
            }
            AppProfiles.markLinkFailed(app, pkg, "story", link)
        }

        // Open Facebook app and tap Create story button
        if (!launch(app, pkg)) return Outcome(false, "$pkg খুলতে পারিনি।")
        val ready = waitForApp(pkg, backend, 6_000)
        if (!ready) {
            return Outcome(false, "$pkg খুলেছে কিন্তু ৬ সেকেন্ডে স্ক্রিন পড়তে পারিনি।")
        }

        var seen = emptyList<String>()
        repeat(6) {
            if (onCreateStoryScreen(backend)) return Outcome(true, "Create story স্ক্রিনে আছি (ফিডের বাটন ট্যাপ করে)।")
            if (backend == UiBackend.ACCESSIBILITY) {
                val a11y = JarvisAccessibilityService.instance
                val root = freshRoot()
                if (a11y != null && root != null) {
                    val nodes = allNodes(root)
                    seen = nodes.map { label(it) }.filter { it.isNotBlank() }.distinct().take(25)
                    val target = nodes.firstOrNull { n ->
                        val l = label(n)
                        l.isNotBlank() && l.length < 40 &&
                            (CREATE_STORY_BTN_RX.containsMatchIn(l) || AppProfiles.aliasesFor(pkg, "story").any { a -> l.contains(a, ignoreCase = true) }) &&
                            (n.isClickable || n.parent?.isClickable == true)
                    }
                    if (target != null) {
                        a11y.clickNodeAndTap(target)
                        delay(900)
                        if (onCreateStoryScreen(backend)) return Outcome(true, "\"${label(target)}\" বাটন ট্যাপ করে Create story স্ক্রিনে পৌঁছেছি।")
                    }
                }
            } else {
                val (_, nodes) = com.jarvis.assistant.shizuku.tools.ShizukuScreenDriver.dumpNodes()
                seen = nodes.map { it.primaryLabel }.filter { it.isNotBlank() }.distinct().take(25)
                val target = nodes.firstOrNull { n ->
                    val l = n.primaryLabel
                    l.isNotBlank() && l.length < 40 && !n.bounds.isEmpty &&
                        (CREATE_STORY_BTN_RX.containsMatchIn(l) || AppProfiles.aliasesFor(pkg, "story").any { a -> l.contains(a, ignoreCase = true) })
                }
                if (target != null) {
                    com.jarvis.assistant.shizuku.tools.ShizukuScreenDriver.tap(x = target.bounds.centerX(), y = target.bounds.centerY())
                    delay(900)
                    if (onCreateStoryScreen(backend)) return Outcome(true, "\"${target.primaryLabel}\" বাটন ট্যাপ করে Create story স্ক্রিনে পৌঁছেছি (via Shizuku)।")
                }
            }
            delay(500)
        }
        return Outcome(false, "কোনো সরাসরি লিংক কাজ করেনি আর 'Create story' বাটনও পাইনি। স্ক্রিনে দেখা লেবেল: ${seen.joinToString("; ")}", seen)
    }

    /** Opens the Create-story screen; optionally writes a text story and, only when [publish] is true, shares it. */
    suspend fun openFacebookStory(ctx: Context, text: String? = null, publish: Boolean = false): Outcome {
        val opened = openStoryScreen(ctx)
        if (!opened.success || text.isNullOrBlank()) return opened

        val a11y = JarvisAccessibilityService.instance
        if (a11y != null) {
            val tile = allNodes(freshRoot() ?: return opened).firstOrNull {
                val l = label(it).lowercase(); (l == "text" || l.startsWith("text |") || l.endsWith("| text")) && (it.isClickable || it.parent?.isClickable == true)
            } ?: return opened.copy(success = false, message = opened.message + " কিন্তু 'Text' টাইল খুঁজে পাইনি।")
            a11y.clickNodeAndTap(tile)
            delay(1_100)

            val typed = withContext(Dispatchers.Default) { a11y.smartTypeText(text) }
            if (!typed) return Outcome(false, "Create story-তে 'Text' খুলেছি, কিন্তু লেখার ঘরে লেখা বসাতে পারিনি। হাতে একবার ঘরটা ট্যাপ করে আবার বলুন।")
            if (!publish) return Outcome(true, "Text story-তে লেখা বসিয়েছি, শেয়ার করিনি। আপনি দেখে নিন, শেয়ার করতে বললে করব।")

            val shareRx = Regex("share to story|^share$|^post$|^next$|^done$|শেয়ার", RegexOption.IGNORE_CASE)
            repeat(3) {
                delay(900)
                val btn = allNodes(freshRoot() ?: return@repeat).firstOrNull {
                    val l = label(it); l.isNotBlank() && l.length < 25 && shareRx.containsMatchIn(l) && (it.isClickable || it.parent?.isClickable == true)
                }
                if (btn != null) {
                    val name = label(btn)
                    a11y.clickNodeAndTap(btn)
                    if (name.contains("share", true) || name.contains("post", true) || name.contains("শেয়ার")) {
                        return Outcome(true, "\"$name\" ট্যাপ করেছি। Facebook-এ সত্যি পোস্ট হয়েছে কিনা স্ক্রিনে নিজে দেখে নিন।")
                    }
                }
            }
            return Outcome(false, "লেখা বসেছে, কিন্তু Share বাটন পাইনি। স্ক্রিন থেকে হাতে Share চাপুন।")
        }

        // Shizuku fallback path for Text tile + typing + Share
        if (!com.jarvis.assistant.shizuku.ShizukuManager.hasPermission()) {
            return opened.copy(success = false, message = opened.message + " কিন্তু লেখার আগেই Accessibility বন্ধ হয়ে গেল।")
        }
        val (_, nodes) = com.jarvis.assistant.shizuku.tools.ShizukuScreenDriver.dumpNodes()
        val textTile = nodes.firstOrNull { n ->
            val l = n.primaryLabel.lowercase()
            (l == "text" || l.startsWith("text |") || l.endsWith("| text")) && !n.bounds.isEmpty
        } ?: return opened.copy(success = false, message = opened.message + " কিন্তু Shizuku দিয়ে 'Text' টাইল পাইনি।")
        com.jarvis.assistant.shizuku.tools.ShizukuScreenDriver.tap(x = textTile.bounds.centerX(), y = textTile.bounds.centerY())
        delay(1_100)

        val typeRes = com.jarvis.assistant.shizuku.tools.ShizukuScreenDriver.typeText(ctx, text = text, submit = false)
        if (!typeRes.optBoolean("success", false)) {
            return Outcome(false, "Shizuku দিয়ে Text story খুলেছি, কিন্তু লেখা বসাতে পারিনি: ${typeRes.optString("message")}")
        }
        if (!publish) return Outcome(true, "Text story-তে লেখা বসিয়েছি (via Shizuku), শেয়ার করিনি। শেয়ার করতে বললে করব।")

        val shareRx = Regex("share to story|^share$|^post$|^next$|^done$|শেয়ার", RegexOption.IGNORE_CASE)
        repeat(3) {
            delay(900)
            val (_, curNodes) = com.jarvis.assistant.shizuku.tools.ShizukuScreenDriver.dumpNodes()
            val btn = curNodes.firstOrNull { n ->
                val l = n.primaryLabel
                l.isNotBlank() && l.length < 25 && shareRx.containsMatchIn(l) && !n.bounds.isEmpty
            }
            if (btn != null) {
                com.jarvis.assistant.shizuku.tools.ShizukuScreenDriver.tap(x = btn.bounds.centerX(), y = btn.bounds.centerY())
                if (btn.primaryLabel.contains("share", true) || btn.primaryLabel.contains("post", true) || btn.primaryLabel.contains("শেয়ার")) {
                    return Outcome(true, "\"${btn.primaryLabel}\" ট্যাপ করেছি (via Shizuku)।")
                }
            }
        }
        return Outcome(false, "লেখা বসেছে, কিন্তু Share বাটন পাইনি। স্ক্রিন থেকে হাতে Share চাপুন।")
    }

    // ------------------------------------------------------------------ Messenger unread

    private val UNREAD_RX = Regex("\\bunread\\b|\\bnew message|অপঠিত|নতুন মেসেজ", RegexOption.IGNORE_CASE)

    private fun chatRows(root: AccessibilityNodeInfo): List<String> {
        val rect = Rect()
        return allNodes(root).filter { it.isClickable && label(it).length >= 12 }
            .sortedBy { it.getBoundsInScreen(rect); rect.top }
            .map { label(it).replace('\n', ' ') }
    }

    private fun scrollList(root: AccessibilityNodeInfo): Boolean {
        val rect = Rect()
        val list = allNodes(root).filter { it.isScrollable }
            .maxByOrNull { it.getBoundsInScreen(rect); rect.height() } ?: return false
        return list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
    }

    /**
     * Opens Messenger, reads the visible chat list plus two moderate scrolls, then brings ARKITAK back to the front.
     */
    suspend fun scanMessengerUnread(ctx: Context): Outcome {
        val app = ctx.applicationContext
        val pkg = installedPackage(app, MESSENGER_PKGS)
            ?: return Outcome(false, "Messenger (বা Messenger Lite) ইনস্টল করা নেই।")
        val (backend, err) = resolveBackend(app)
        if (err != null || backend == null) return err ?: Outcome(false, "UI backend unavailable.")
        if (!launch(app, pkg)) return Outcome(false, "$pkg খুলতে পারিনি।")
        try {
            val ready = waitForApp(pkg, backend, 5_000)
            if (!ready) return Outcome(false, "Messenger খুলেছে কিন্তু ৫ সেকেন্ডে স্ক্রিন পড়তে পারিনি (লগইন/লক স্ক্রিন বা স্ক্রিন ব্লক হতে পারে)।")
            delay(450)
            val rows = LinkedHashSet<String>()
            if (backend == UiBackend.ACCESSIBILITY) {
                var root = freshRoot()
                repeat(3) { page ->
                    root = freshRoot() ?: root
                    if (root != null) {
                        rows.addAll(chatRows(root!!))
                        if (page < 2 && scrollList(root!!)) delay(420)
                    }
                }
            } else {
                repeat(3) { page ->
                    val (_, nodes) = com.jarvis.assistant.shizuku.tools.ShizukuScreenDriver.dumpNodes()
                    nodes.filter { it.clickable && it.primaryLabel.length >= 12 }
                        .sortedBy { it.bounds.top }
                        .forEach { rows.add(it.primaryLabel.replace('\n', ' ')) }
                    if (page < 2) {
                        com.jarvis.assistant.shizuku.tools.ShizukuScreenDriver.scroll(direction = "down", distance = "medium")
                        delay(450)
                    }
                }
            }
            if (rows.isEmpty()) {
                val labels = visibleLabels(backend).take(20)
                return Outcome(false, "Messenger খুলেছে কিন্তু কোনো চ্যাট সারি পড়া যায়নি। স্ক্রিনের লেবেল: ${labels.joinToString("; ")}", labels)
            }
            val all = rows.toList()
            val unread = all.filter { UNREAD_RX.containsMatchIn(it) }
            return if (unread.isNotEmpty()) {
                Outcome(true, "${unread.size}টি unread চ্যাট পেয়েছি (মোট ${all.size}টি সারি পড়েছি; অন্য অ্যাকাউন্ট পড়িনি)।", unread)
            } else {
                Outcome(
                    false,
                    "${all.size}টি চ্যাট সারি পড়েছি, কিন্তু Messenger unread অবস্থা দেখায় না, তাই কোনটা unread বলতে পারছি না।",
                    all.take(15)
                )
            }
        } finally {
            returnToArkitak(app)
        }
    }
}
