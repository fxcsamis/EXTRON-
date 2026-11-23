package com.jarvis.assistant.automation.accessibility

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.accessibilityservice.GestureDescription
import android.view.accessibility.AccessibilityNodeInfo
import com.jarvis.assistant.security.SecretVault
import com.jarvis.assistant.ui.settings.VaultActivity
import com.jarvis.assistant.util.AppLauncher
import com.jarvis.assistant.util.ScreenPowerController
import com.jarvis.assistant.vision.UiGroundingEngine
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject

/**
 * Clears the lock screen and app lockers with the passwords saved in [SecretVault], the way a person would: wake the
 * screen, swipe up, tap the PIN digits (or fill the password box).
 *
 * Safety rules built in:
 *  - The AI never sees a password; these functions return only "done" or an honest reason.
 *  - Success is claimed only when the phone/app is really unlocked afterwards (checked, not assumed).
 *  - After 2 failed attempts it stops for 10 minutes so it can never trigger a wrong-PIN lock-out by looping.
 *  - Alphanumeric password boxes are filled through Accessibility only, never through the clipboard.
 *  - Pattern and fingerprint/face-only locks cannot be driven this way; it says so instead of pretending.
 */
object UnlockEngine {

    val TOOL_NAMES = setOf("unlock_phone", "unlock_app", "vault_list", "open_vault")

    data class Result(val ok: Boolean, val message: String)

    private const val MAX_FAILURES = 2
    private const val BLOCK_MS = 10 * 60_000L
    private val failures = HashMap<String, Int>()
    private val blockedUntil = HashMap<String, Long>()

    private enum class Entry { PIN_PAD, PASSWORD_BOX }

    // ------------------------------------------------------------------ finding the entry UI

    private fun roots(svc: JarvisAccessibilityService): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        try { svc.rootInActiveWindow?.let { out.add(it) } } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("UnlockEngine", e) }
        try { svc.windows.forEach { w -> w.root?.let { r -> out.add(r) } } } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("UnlockEngine", e) }
        return out
    }

    private fun digitOf(el: com.jarvis.assistant.vision.UiElementInfo): Char? {
        for (s in listOf(el.text.trim(), el.contentDescription.trim())) {
            if (s.length == 1 && s[0] in '0'..'9') return s[0]
        }
        return null
    }

    private fun findPasswordBox(node: AccessibilityNodeInfo?, depth: Int = 0): AccessibilityNodeInfo? {
        if (node == null || depth > 25) return null
        if (node.isEditable && node.isPassword) return node
        for (i in 0 until node.childCount) {
            findPasswordBox(node.getChild(i), depth + 1)?.let { return it }
        }
        return null
    }

    private fun collect(node: AccessibilityNodeInfo?, out: MutableList<AccessibilityNodeInfo>, depth: Int = 0) {
        if (node == null || depth > 30 || out.size > 600) return
        out.add(node)
        for (i in 0 until node.childCount) collect(node.getChild(i), out, depth + 1)
    }

    /** True if [n] is the key for digit [d]: by its text, its description ("1", "1 ABC") or its view id (key1, digit_1). */
    private fun isDigitKey(n: AccessibilityNodeInfo, d: Char): Boolean {
        val t = n.text?.toString()?.trim().orEmpty()
        val c = n.contentDescription?.toString()?.trim().orEmpty()
        if (t == d.toString() || c == d.toString()) return true
        // keys labelled like "1 ABC" (digit then its letters)
        if (c.length > 1 && c[0] == d && c[1] == ' ' && c.substring(2).all { it.isUpperCase() || it == ' ' }) return true
        val id = n.viewIdResourceName.orEmpty().lowercase()
        return id.endsWith("/key$d") || id.endsWith("/digit$d") || id.endsWith("_key$d") || id.endsWith("/key_$d") || id.endsWith("/digit_$d")
    }

    private fun digitsOnScreen(root: AccessibilityNodeInfo): Set<Char> {
        val all = ArrayList<AccessibilityNodeInfo>()
        collect(root, all)
        val found = HashSet<Char>()
        for (d in '0'..'9') if (all.any { isDigitKey(it, d) }) found.add(d)
        return found
    }

    private fun detect(svc: JarvisAccessibilityService): Entry? {
        for (r in roots(svc)) {
            val digits = HashSet<Char>(digitsOnScreen(r))
            UiGroundingEngine().scanScreen(r).mapNotNullTo(digits) { digitOf(it) }
            if (digits.size >= 9) return Entry.PIN_PAD
            if (findPasswordBox(r) != null) return Entry.PASSWORD_BOX
        }
        return null
    }

    // ------------------------------------------------------------------ typing

    /** Clicks [node], or the nearest clickable parent; falls back to tapping its centre on the screen. */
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
        if (r.isEmpty) return false
        return svc.clickAt(r.exactCenterX(), r.exactCenterY())
    }

    private suspend fun tapDigit(svc: JarvisAccessibilityService, d: Char): Boolean {
        for (root in roots(svc)) {
            val all = ArrayList<AccessibilityNodeInfo>()
            collect(root, all)
            val keys = all.filter { isDigitKey(it, d) }.sortedByDescending { it.isClickable || it.viewIdResourceName.orEmpty().contains("key") }
            for (k in keys.take(3)) {
                if (press(svc, k)) { delay(170); return true }
            }
        }
        // last resort: the scanner's view of the screen, tapped by coordinates
        for (r in roots(svc)) {
            val el = UiGroundingEngine().scanScreen(r).filter { digitOf(it) == d }.firstOrNull() ?: continue
            val c = el.center
            if (svc.clickAt(c.x, c.y)) { delay(170); return true }
        }
        return false
    }

    private suspend fun pressEnterIfShown(svc: JarvisAccessibilityService) {
        delay(250)
        for (root in roots(svc)) {
            val all = ArrayList<AccessibilityNodeInfo>()
            collect(root, all)
            val enter = all.firstOrNull {
                val id = it.viewIdResourceName.orEmpty().lowercase()
                val c = it.contentDescription?.toString().orEmpty()
                id.endsWith("key_enter") || id.endsWith("/enter") || c.equals("enter", true) || c.equals("done", true) || c.equals("ok", true)
            } ?: continue
            press(svc, enter)
            return
        }
    }

    /** Types [secret] into whatever entry UI is showing. Returns null on success, or the reason it could not. */
    private suspend fun enterSecret(svc: JarvisAccessibilityService, entry: Entry, secret: CharArray): String? {
        if (entry == Entry.PIN_PAD) {
            if (secret.any { it !in '0'..'9' }) {
                return "The saved password has letters or symbols, but this lock screen is a digit-only PIN pad. Ask the user to save the digits-only PIN in the Vault."
            }
            for (ch in secret) {
                if (!tapDigit(svc, ch)) return "I could not press a digit key on the PIN pad (this phone may not let Accessibility press its lock-screen keys)."
            }
            pressEnterIfShown(svc)
            return null
        }
        for (r in roots(svc)) {
            val box = findPasswordBox(r) ?: continue
            box.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, String(secret))
            }
            if (!box.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                return "The password box did not accept text from Accessibility."
            }
            delay(250)
            var submitted = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                submitted = box.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            }
            if (!submitted) pressEnterIfShown(svc)
            return null
        }
        return "The password box disappeared before I could type."
    }

    private suspend fun swipeUp(svc: JarvisAccessibilityService) {
        try {
            val m = svc.resources.displayMetrics
            val x = m.widthPixels / 2f
            val path = Path().apply { moveTo(x, m.heightPixels * 0.85f); lineTo(x, m.heightPixels * 0.25f) }
            svc.dispatchGesture(
                GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, 280)).build(), null, null
            )
        } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("UnlockEngine", e) }
        delay(500)
    }

    // ------------------------------------------------------------------ rate limit

    private fun blockMessage(key: String): String? {
        val until = blockedUntil[key] ?: return null
        val left = until - System.currentTimeMillis()
        if (left <= 0) { blockedUntil.remove(key); failures.remove(key); return null }
        return "Unlocking is paused for ${left / 60_000 + 1} more minute(s) after $MAX_FAILURES failed tries, so the phone is not locked out. Ask the user to check the saved password in the Vault, or unlock by hand."
    }

    private fun noteFailure(key: String) {
        val n = (failures[key] ?: 0) + 1
        failures[key] = n
        if (n >= MAX_FAILURES) blockedUntil[key] = System.currentTimeMillis() + BLOCK_MS
    }

    private fun noteSuccess(key: String) { failures.remove(key); blockedUntil.remove(key) }

    private suspend fun shizukuSwipeUp() {
        val m = com.jarvis.assistant.JarvisApp.instance.resources.displayMetrics
        val x = m.widthPixels / 2
        val y1 = (m.heightPixels * 0.85f).toInt()
        val y2 = (m.heightPixels * 0.25f).toInt()
        com.jarvis.assistant.shizuku.ShizukuManager.exec("input swipe $x $y1 $x $y2 280", 6_000L)
        delay(500)
    }

    private fun shizukuFindDigit(nodes: List<com.jarvis.assistant.shizuku.tools.ShizukuScreenDriver.DumpNode>, d: Char): com.jarvis.assistant.shizuku.tools.ShizukuScreenDriver.DumpNode? {
        return nodes.firstOrNull { n ->
            val t = n.text.trim()
            val c = n.contentDesc.trim()
            val id = n.resourceId.lowercase()
            t == d.toString() || c == d.toString() ||
                (c.length > 1 && c[0] == d && c[1] == ' ' && c.substring(2).all { it.isUpperCase() || it == ' ' }) ||
                id.endsWith("/key$d") || id.endsWith("/digit$d") || id.endsWith("/key_$d") || id.endsWith("/digit_$d")
        }
    }

    private suspend fun enterPinViaShizuku(secret: CharArray): String? {
        if (secret.any { it !in '0'..'9' }) {
            return "Lock-screen PIN pad via Shizuku supports numeric PINs only."
        }
        val (_, nodes) = com.jarvis.assistant.shizuku.tools.ShizukuScreenDriver.dumpNodes()
        if (nodes.isEmpty()) return "Could not read lock-screen UI hierarchy via Shizuku."
        val digitsPresent = ('0'..'9').count { d -> shizukuFindDigit(nodes, d) != null }
        if (digitsPresent < 9) {
            return "No numeric PIN pad was detected via Shizuku UIAutomator (found $digitsPresent/10 keys)."
        }
        for (ch in secret) {
            val k = shizukuFindDigit(nodes, ch) ?: return "Could not locate key '$ch' on PIN pad."
            if (k.bounds.isEmpty) return "Key '$ch' has empty screen bounds."
            com.jarvis.assistant.shizuku.tools.ShizukuScreenDriver.tap(x = k.bounds.centerX(), y = k.bounds.centerY())
            delay(160)
        }
        val enterNode = nodes.firstOrNull { n ->
            val id = n.resourceId.lowercase()
            val c = n.contentDesc.lowercase()
            id.endsWith("key_enter") || id.endsWith("/enter") || c == "enter" || c == "done" || c == "ok"
        }
        if (enterNode != null && !enterNode.bounds.isEmpty) {
            delay(180)
            com.jarvis.assistant.shizuku.tools.ShizukuScreenDriver.tap(x = enterNode.bounds.centerX(), y = enterNode.bounds.centerY())
        }
        return null
    }

    // ------------------------------------------------------------------ public actions

    suspend fun unlockPhone(ctx: Context): Result {
        val app = ctx.applicationContext
        if (!SecretVault.hasPhone(app)) {
            return Result(false, "No phone password is saved yet. Call open_vault so the user can type it on the Vault screen (it must not be spoken).")
        }
        var svc = JarvisAccessibilityService.instance
        if (svc == null && com.jarvis.assistant.shizuku.ShizukuManager.hasPermission()) {
            com.jarvis.assistant.shizuku.ShizukuGrant.ensureAccessibilityConnected(app, 2_000L)
            svc = JarvisAccessibilityService.instance
        }
        val km = app.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        if (!km.isKeyguardLocked) return Result(true, "The phone is already unlocked.")
        blockMessage("phone")?.let { return Result(false, it) }

        if (svc == null) {
            if (!com.jarvis.assistant.shizuku.ShizukuManager.hasPermission()) {
                return Result(false, "Accessibility is off (and Shizuku is not connected), so the lock screen cannot be operated.")
            }
            ScreenPowerController.wakeScreen(app)
            delay(400)
            shizukuSwipeUp()
            delay(500)
            val secret = SecretVault.phoneChars(app)
            val problem = if (secret == null) "No phone password is saved." else try { enterPinViaShizuku(secret) } finally { secret.fill('\u0000') }
            if (problem != null) return Result(false, "$problem Nothing was submitted.")
            for (i in 0 until 10) {
                delay(300)
                if (!km.isKeyguardLocked) {
                    delay(300)
                    noteSuccess("phone")
                    return Result(true, "The phone is unlocked via Shizuku.")
                }
            }
            noteFailure("phone")
            return Result(false, "Entered the saved PIN via Shizuku but the phone is still locked. Check the saved PIN in the Vault.")
        }

        ScreenPowerController.wakeScreen(app)
        val pm = app.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
        for (i in 0 until 15) {
            if (pm?.isInteractive == true) break
            delay(100)
        }
        delay(350)
        swipeUp(svc)
        var entry: Entry? = null
        for (i in 0 until 12) {
            entry = detect(svc)
            if (entry != null) break
            if (i == 4) swipeUp(svc)
            delay(350)
        }
        val found = entry
        if (found == null) {
            return Result(false, "I could not find a PIN pad or password box on the lock screen. It may be a pattern or fingerprint/face-only lock, or this phone hides its lock screen from Accessibility. Nothing was typed.")
        }
        val secret = SecretVault.phoneChars(app)
        val problem = if (secret == null) "No phone password is saved." else try { enterSecret(svc, found, secret) } finally { secret.fill('\u0000') }
        if (problem != null) return Result(false, "$problem Nothing was submitted.")
        for (i in 0 until 12) {
            delay(300)
            if (!km.isKeyguardLocked) {
                delay(350)
                noteSuccess("phone")
                return Result(true, "The phone is unlocked.")
            }
        }
        noteFailure("phone")
        return Result(false, "I typed the saved password but the phone is still locked. The saved password may be wrong. Ask the user to check it in the Vault.")
    }

    suspend fun unlockApp(ctx: Context, spokenName: String): Result {
        val app = ctx.applicationContext
        val label = SecretVault.findAppLabel(app, spokenName)
            ?: return Result(false, "No saved app-lock password matches '$spokenName'. Saved: ${SecretVault.appLabels(app).joinToString().ifBlank { "none" }}. Call open_vault to add one.")
        var svc = JarvisAccessibilityService.instance
        if (svc == null && com.jarvis.assistant.shizuku.ShizukuManager.hasPermission()) {
            com.jarvis.assistant.shizuku.ShizukuGrant.ensureAccessibilityConnected(app, 2_000L)
            svc = JarvisAccessibilityService.instance
        }
        val key = "app:${label.lowercase()}"
        blockMessage(key)?.let { return Result(false, it) }

        if (svc == null) {
            if (!com.jarvis.assistant.shizuku.ShizukuManager.hasPermission()) {
                return Result(false, "Accessibility is off (and Shizuku is not connected), so the app lock cannot be operated.")
            }
            AppLauncher.openApp(app, spokenName)
            delay(1_000)
            val secret = SecretVault.appChars(app, label)
            val problem = if (secret == null) "No password is saved for '$label'." else try { enterPinViaShizuku(secret) } finally { secret.fill('\u0000') }
            if (problem != null) return Result(false, "$problem Nothing was submitted.")
            noteSuccess(key)
            return Result(true, "Submitted app-lock PIN for '$label' via Shizuku.")
        }

        var entry = detect(svc)
        if (entry == null) {
            AppLauncher.openApp(app, spokenName)
            for (i in 0 until 20) {
                delay(400)
                entry = detect(svc)
                if (entry != null) break
            }
        }
        val foundApp = entry
        if (foundApp == null) {
            return Result(false, "No PIN pad or password box appeared for '$label'. The app may already be open, or its lock is a pattern/fingerprint. Nothing was typed.")
        }
        val secret = SecretVault.appChars(app, label)
        val problem = if (secret == null) "No password is saved for '$label'." else try { enterSecret(svc, foundApp, secret) } finally { secret.fill('\u0000') }
        if (problem != null) return Result(false, "$problem Nothing was submitted.")
        for (i in 0 until 10) {
            delay(300)
            if (detect(svc) == null) { noteSuccess(key); return Result(true, "'$label' is unlocked.") }
        }
        noteFailure(key)
        return Result(false, "I typed the saved password but the lock for '$label' is still showing. The saved password may be wrong.")
    }

    fun openVault(ctx: Context): Result = try {
        ctx.applicationContext.startActivity(Intent(ctx.applicationContext, VaultActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        Result(true, "The Vault screen is open. Tell the user to type the password there themselves; do not ask them to say it out loud.")
    } catch (e: Exception) {
        Result(false, "Could not open the Vault: ${e.message}")
    }

    fun vaultList(ctx: Context): JSONObject {
        val app = ctx.applicationContext
        return JSONObject().put("success", true)
            .put("message", "Names only. Passwords are never shown.")
            .put("vault_available", SecretVault.isAvailable(app))
            .put("phone_password_saved", SecretVault.hasPhone(app))
            .put("app_passwords_saved_for", JSONArray(SecretVault.appLabels(app)))
    }

    // ------------------------------------------------------------------ Gemini declarations

    fun declarations(): List<JSONObject> = listOf(
        JSONObject().put("name", "unlock_phone").put(
            "description",
            "Unlocks the phone's lock screen (use for 'phone unlock koro', 'unlock my phone'). ARKITAK itself wakes the screen, swipes up and types the password saved in the Vault; you never see or handle the password. Call open_vault if it says none is saved. It reports success only if the phone really unlocked."
        ).put("parameters", JSONObject().put("type", "OBJECT").put("properties", JSONObject())),
        JSONObject().put("name", "unlock_app").put(
            "description",
            "Opens an app that is protected by an app locker and enters its saved lock password (use for 'unlock WhatsApp', 'gallery unlock koro'). You never see the password. Works with PIN pads and password boxes; not with pattern or fingerprint locks."
        ).put(
            "parameters",
            JSONObject().put("type", "OBJECT").put(
                "properties",
                JSONObject().put("app_name", JSONObject().put("type", "STRING").put("description", "The app's name as the user says it, e.g. WhatsApp"))
            ).put("required", JSONArray().put("app_name"))
        ),
        JSONObject().put("name", "vault_list").put(
            "description", "Says whether a phone password and which app-lock passwords are saved in the Vault (names only, never the passwords)."
        ).put("parameters", JSONObject().put("type", "OBJECT").put("properties", JSONObject())),
        JSONObject().put("name", "open_vault").put(
            "description",
            "Opens ARKITAK's Vault screen where the user types and saves the phone password and app-lock passwords themselves. Use it whenever the user wants to save, change or delete a password. Never ask the user to speak a password."
        ).put("parameters", JSONObject().put("type", "OBJECT").put("properties", JSONObject()))
    )
}
