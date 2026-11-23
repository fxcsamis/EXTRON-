package com.jarvis.assistant.shizuku.tools

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.util.Base64
import com.jarvis.assistant.shizuku.tools.ShizukuShellSupport.q
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.ByteArrayOutputStream
import java.io.StringReader
import java.util.Locale

/**
 * Shizuku UID-2000 UI & Screen fallback driver.
 *
 * Used whenever Accessibility is unbound or blocked by OEM restrictions so UI inspection, taps, typing
 * (ASCII + Unicode via clipboard paste), scrolling, system keyevents, and screenshots continue seamlessly.
 */
object ShizukuScreenDriver {

    data class DumpNode(
        val id: Int,
        val text: String,
        val contentDesc: String,
        val resourceId: String,
        val className: String,
        val pkg: String,
        val bounds: Rect,
        val clickable: Boolean,
        val scrollable: Boolean,
        val focused: Boolean,
        val checked: Boolean,
        val enabled: Boolean,
        val password: Boolean,
        val checkable: Boolean = false
    ) {
        val primaryLabel: String
            get() = when {
                text.isNotBlank() && contentDesc.isNotBlank() && !text.equals(contentDesc, true) -> "$text | $contentDesc"
                text.isNotBlank() -> text
                contentDesc.isNotBlank() -> contentDesc
                else -> resourceId.substringAfterLast('/').ifBlank { className.substringAfterLast('.') }
            }

        val isEditable: Boolean
            get() = className.contains("EditText", ignoreCase = true) ||
                className.contains("AutoCompleteTextView", ignoreCase = true)
    }

    private val BOUNDS_RX = Regex("""\[(-?\d+),(-?\d+)]\[(-?\d+),(-?\d+)]""")

    private val KEY_MAP = mapOf(
        "home" to 3, "back" to 4, "call" to 5, "endcall" to 6, "power" to 26, "camera" to 27,
        "enter" to 66, "delete" to 67, "backspace" to 67, "menu" to 82, "recents" to 187,
        "app_switch" to 187, "volume_up" to 24, "volume_down" to 25, "mute" to 164,
        "wakeup" to 224, "sleep" to 223, "lock" to 223, "play_pause" to 85, "next" to 87,
        "previous" to 88, "tab" to 61, "space" to 62, "up" to 19, "down" to 20, "left" to 21,
        "right" to 22, "search" to 84, "notifications" to 83, "paste" to 279,
        "brightness_up" to 221, "brightness_down" to 220
    )

    fun parseBounds(raw: String): Rect? {
        val m = BOUNDS_RX.find(raw.trim()) ?: return null
        val l = m.groupValues[1].toIntOrNull() ?: return null
        val t = m.groupValues[2].toIntOrNull() ?: return null
        val r = m.groupValues[3].toIntOrNull() ?: return null
        val b = m.groupValues[4].toIntOrNull() ?: return null
        return Rect(l, t, r, b)
    }

    fun parseUiDumpXml(xml: String): List<DumpNode> {
        val start = xml.indexOf('<')
        if (start < 0) return emptyList()
        val cleaned = xml.substring(start)
        val out = ArrayList<DumpNode>()
        var nextId = 1
        try {
            val factory = XmlPullParserFactory.newInstance()
            val parser = factory.newPullParser()
            parser.setInput(StringReader(cleaned))
            var ev = parser.eventType
            while (ev != XmlPullParser.END_DOCUMENT) {
                if (ev == XmlPullParser.START_TAG && parser.name == "node") {
                    val text = parser.getAttributeValue(null, "text").orEmpty()
                    val desc = parser.getAttributeValue(null, "content-desc").orEmpty()
                    val resId = parser.getAttributeValue(null, "resource-id").orEmpty()
                    val cls = parser.getAttributeValue(null, "class").orEmpty()
                    val pkg = parser.getAttributeValue(null, "package").orEmpty()
                    val boundsStr = parser.getAttributeValue(null, "bounds").orEmpty()
                    val rect = parseBounds(boundsStr) ?: Rect()
                    val clickable = parser.getAttributeValue(null, "clickable") == "true"
                    val scrollable = parser.getAttributeValue(null, "scrollable") == "true"
                    val focused = parser.getAttributeValue(null, "focused") == "true"
                    val checked = parser.getAttributeValue(null, "checked") == "true"
                    val checkable = parser.getAttributeValue(null, "checkable") == "true"
                    val enabled = parser.getAttributeValue(null, "enabled") != "false"
                    val password = parser.getAttributeValue(null, "password") == "true"
                    if (!rect.isEmpty || text.isNotBlank() || desc.isNotBlank() || clickable || scrollable) {
                        out.add(
                            DumpNode(
                                id = nextId++,
                                text = text,
                                contentDesc = desc,
                                resourceId = resId,
                                className = cls,
                                pkg = pkg,
                                bounds = rect,
                                clickable = clickable,
                                scrollable = scrollable,
                                focused = focused,
                                checked = checked,
                                enabled = enabled,
                                password = password,
                                checkable = checkable
                            )
                        )
                    }
                }
                ev = parser.next()
            }
        } catch (_: Throwable) { }
        return out
    }

    fun dumpNodes(env: ShellEnv = LiveShellEnv): Pair<String?, List<DumpNode>> {
        if (!env.isReady()) return "Shizuku not connected" to emptyList()
        val tmpPath = "/data/local/tmp/arkitak_ui_dump.xml"
        var r = env.exec("uiautomator dump --compressed $tmpPath && cat $tmpPath", 10_000L)
        if (!r.ok || !r.out.contains("<node")) {
            val altPath = "/sdcard/arkitak_ui_dump.xml"
            r = env.exec("uiautomator dump $altPath && cat $altPath", 10_000L)
        }
        if (!r.out.contains("<hierarchy") && !r.out.contains("<node")) {
            return (r.out.take(240).ifBlank { "uiautomator dump returned no hierarchy" }) to emptyList()
        }
        val nodes = parseUiDumpXml(r.out)
        env.exec("rm -f $tmpPath /sdcard/arkitak_ui_dump.xml", 3_000L)
        return null to nodes
    }

    fun formatSummary(nodes: List<DumpNode>): String {
        if (nodes.isEmpty()) return "Screen UI hierarchy empty via Shizuku uiautomator."
        val topPkg = nodes.firstOrNull { it.pkg.isNotBlank() }?.pkg ?: "unknown"
        val sb = StringBuilder()
        sb.append("[Source: Shizuku UIAutomator | Foreground Package: ").append(topPkg).append("]\n")
        val meaningful = nodes.filter {
            it.text.isNotBlank() || it.contentDesc.isNotBlank() || it.clickable || it.isEditable
        }.take(60)
        for (n in meaningful) {
            val flags = ArrayList<String>(4)
            if (n.clickable) flags.add("clickable")
            if (n.isEditable) flags.add("editable")
            if (n.scrollable) flags.add("scrollable")
            if (n.checkable) flags.add(if (n.checked) "checked" else "unchecked")
            val lbl = n.primaryLabel.take(90)
            sb.append("#").append(n.id).append(" [").append(lbl).append("] ")
                .append("(").append(flags.joinToString(",")).append(") ")
                .append("@(").append(n.bounds.centerX()).append(",").append(n.bounds.centerY()).append(")\n")
        }
        return sb.toString().trim()
    }

    fun findTarget(nodes: List<DumpNode>, targetName: String, elementId: Int? = null): DumpNode? {
        if (elementId != null) {
            nodes.firstOrNull { it.id == elementId }?.let { return it }
        }
        val needle = targetName.trim().lowercase(Locale.ROOT)
        if (needle.isEmpty()) return null
        val scored = nodes.filter { n ->
            val t = n.text.lowercase(Locale.ROOT)
            val d = n.contentDesc.lowercase(Locale.ROOT)
            val r = n.resourceId.substringAfterLast('/').lowercase(Locale.ROOT)
            t == needle || d == needle || r == needle || t.contains(needle) || d.contains(needle)
        }
        if (scored.isEmpty()) return null
        return scored.sortedWith(
            compareByDescending<DumpNode> {
                it.text.equals(targetName, true) || it.contentDesc.equals(targetName, true)
            }.thenByDescending { it.clickable }.thenByDescending { !it.bounds.isEmpty }
        ).firstOrNull()
    }

    fun inspectScreen(env: ShellEnv = LiveShellEnv): JSONObject {
        val (err, nodes) = dumpNodes(env)
        if (err != null && nodes.isEmpty()) return ShizukuShellSupport.fail("Shizuku UI inspect failed: $err")
        val pkg = nodes.firstOrNull { it.pkg.isNotBlank() }?.pkg ?: "unknown"
        return ShizukuShellSupport.ok("Inspected screen via Shizuku UIAutomator (${nodes.size} nodes).")
            .put("package_name", pkg)
            .put("node_count", nodes.size)
            .put("screen_summary", formatSummary(nodes))
    }

    fun tap(env: ShellEnv = LiveShellEnv, x: Int, y: Int): JSONObject =
        ShizukuShellSupport.guardedExec(env, "input tap $x $y", "Shizuku tap ($x,$y)", timeoutMs = 6_000L)

    fun findAndTap(env: ShellEnv = LiveShellEnv, targetName: String, elementId: Int? = null): JSONObject {
        val (err, nodes) = dumpNodes(env)
        if (nodes.isEmpty()) return ShizukuShellSupport.fail("Cannot locate '$targetName': ${err ?: "empty UI dump"}")
        val target = findTarget(nodes, targetName, elementId)
            ?: return ShizukuShellSupport.fail("Element '$targetName' not found in UIAutomator hierarchy.")
                .put("screen_summary", formatSummary(nodes))
        if (target.bounds.isEmpty) return ShizukuShellSupport.fail("Matched '$targetName' but bounds are empty.")
        val res = tap(env, target.bounds.centerX(), target.bounds.centerY())
        res.put("tapped_label", target.primaryLabel)
        res.put("x", target.bounds.centerX())
        res.put("y", target.bounds.centerY())
        return res
    }

    suspend fun typeText(
        ctx: Context,
        env: ShellEnv = LiveShellEnv,
        text: String,
        targetInputName: String? = null,
        submit: Boolean = false
    ): JSONObject {
        if (!env.isReady()) return ShizukuShellSupport.disconnected("Shizuku text entry")
        if (!targetInputName.isNullOrBlank()) {
            findAndTap(env, targetInputName)
        } else {
            val (_, nodes) = dumpNodes(env)
            val focusedOrEdit = nodes.firstOrNull { it.isEditable && it.focused }
                ?: nodes.firstOrNull { it.isEditable }
            if (focusedOrEdit != null && !focusedOrEdit.bounds.isEmpty && !focusedOrEdit.focused) {
                tap(env, focusedOrEdit.bounds.centerX(), focusedOrEdit.bounds.centerY())
            }
        }
        val asciiOnly = text.all { it.code in 32..126 }
        val r = if (asciiOnly && text.none { it in "\n\r\t" }) {
            val escaped = text.replace(" ", "%s")
            env.exec("input text ${q(escaped)}", 8_000L)
        } else {
            val writeClip = {
                (ctx.applicationContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                    .setPrimaryClip(ClipData.newPlainText("ARKITAK", text))
            }
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                writeClip()
            } else {
                withContext(Dispatchers.Main) { writeClip() }
            }
            env.exec("input keyevent 279", 6_000L)
        }
        if (r.ok && submit) env.exec("input keyevent 66", 5_000L)
        return if (r.ok) {
            ShizukuShellSupport.ok("Entered ${text.length} character(s) via Shizuku.").put("submitted", submit)
        } else {
            ShizukuShellSupport.fail("Shizuku text input failed: ${r.out.take(180)}")
        }
    }

    fun scroll(env: ShellEnv = LiveShellEnv, direction: String, distance: String = "medium", width: Int = 1080, height: Int = 2200): JSONObject {
        val frac = when (distance.lowercase(Locale.ROOT)) {
            "small" -> 0.25f
            "large" -> 0.55f
            else -> 0.40f
        }
        val cx = width / 2
        val cy = height / 2
        val dy = (height * frac).toInt()
        val dx = (width * frac).toInt()
        val (x1, y1, x2, y2) = when (direction.lowercase(Locale.ROOT).trim()) {
            "down" -> listOf(cx, (cy + dy / 2), cx, (cy - dy / 2))
            "up" -> listOf(cx, (cy - dy / 2), cx, (cy + dy / 2))
            "left" -> listOf((cx + dx / 2), cy, (cx - dx / 2), cy)
            "right" -> listOf((cx - dx / 2), cy, (cx + dx / 2), cy)
            else -> return ShizukuShellSupport.fail("Unsupported scroll direction '$direction'.")
        }
        return ShizukuShellSupport.guardedExec(env, "input swipe $x1 $y1 $x2 $y2 320", "Shizuku scroll $direction", timeoutMs = 8_000L)
    }

    fun pressKey(env: ShellEnv = LiveShellEnv, key: String): JSONObject {
        val clean = key.lowercase(Locale.ROOT).trim()
        if (clean == "quick_settings") {
            return ShizukuShellSupport.guardedExec(env, "cmd statusbar expand-settings", "Open Quick Settings", timeoutMs = 6_000L)
        }
        if (clean == "notifications" || clean == "notification_shade") {
            return ShizukuShellSupport.guardedExec(env, "cmd statusbar expand-notifications", "Open Notifications", timeoutMs = 6_000L)
        }
        val code = KEY_MAP[clean] ?: clean.toIntOrNull()
            ?: return ShizukuShellSupport.fail("Unknown key '$key'.")
        return ShizukuShellSupport.guardedExec(env, "input keyevent $code", "Shizuku key '$key'", timeoutMs = 6_000L)
    }

    fun captureScreenJpeg(env: ShellEnv = LiveShellEnv, quality: Int = 80, maxDim: Float = 1280f): ByteArray? {
        if (!env.isReady()) return null
        val r = env.exec("screencap -p | base64 -w 0", 12_000L)
        val rawPng = if (r.ok && r.out.isNotBlank()) {
            runCatching { Base64.decode(r.out.trim(), Base64.DEFAULT) }.getOrNull()
        } else null
        if (rawPng == null || rawPng.isEmpty()) return null
        val bmp = BitmapFactory.decodeByteArray(rawPng, 0, rawPng.size) ?: return null
        return try {
            val scale = (maxDim / maxOf(bmp.width, bmp.height)).coerceAtMost(1.0f)
            val tw = ((bmp.width * scale).toInt() and 1.inv()).coerceAtLeast(2)
            val th = ((bmp.height * scale).toInt() and 1.inv()).coerceAtLeast(2)
            val outBmp = if (scale < 1.0f) Bitmap.createScaledBitmap(bmp, tw, th, true) else bmp
            val stream = ByteArrayOutputStream()
            outBmp.compress(Bitmap.CompressFormat.JPEG, quality, stream)
            if (outBmp !== bmp) outBmp.recycle()
            bmp.recycle()
            stream.toByteArray()
        } catch (_: Throwable) {
            bmp.recycle()
            null
        }
    }
}
