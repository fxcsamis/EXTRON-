package com.jarvis.assistant.shizuku

import android.content.Context
import android.content.pm.PackageManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * The "shizuku" tool of the voice model: everything that needs shell-level rights, in easy named actions
 * (tap, swipe, type, key, open_app, force_stop, screenshot, toggle, set, install_apk, grant ...) plus a guarded raw shell.
 */
object ShizukuTool {

    private fun ok(m: String) = JSONObject().put("success", true).put("message", m)
    private fun fail(m: String) = JSONObject().put("success", false).put("message", m)

    private fun q(s: String) = "'" + s.replace("'", "'\\''") + "'"

    private val KEYS = mapOf(
        "home" to 3, "back" to 4, "call" to 5, "endcall" to 6, "power" to 26, "camera" to 27, "enter" to 66, "delete" to 67, "menu" to 82,
        "recents" to 187, "app_switch" to 187, "volume_up" to 24, "volume_down" to 25, "mute" to 164, "wakeup" to 224, "sleep" to 223,
        "play_pause" to 85, "next" to 87, "previous" to 88, "tab" to 61, "space" to 62, "up" to 19, "down" to 20, "left" to 21, "right" to 22,
        "search" to 84, "notifications" to 83, "brightness_up" to 221, "brightness_down" to 220
    )

    /** Starts the "get Shizuku ready" steps and tells the user what to do next. */
    fun requestAccess(ctx: Context): JSONObject {
        val st = ShizukuManager.request(ctx)
        val msg = ShizukuManager.howTo(st)
        return if (st == ShizukuManager.State.READY) ok(msg) else JSONObject().put("success", false).put("needs_user", true).put("state", st.name).put("message", msg)
    }

    private fun resolvePackage(ctx: Context, nameOrPkg: String): Pair<String?, String?> {
        val n = nameOrPkg.trim()
        if (n.isEmpty()) return null to "Which app?"
        if (n.contains('.') && !n.contains(' ')) return n to null
        val pm = ctx.packageManager
        val apps = try { pm.getInstalledApplications(0) } catch (_: Exception) { emptyList() }
        val hits = apps.filter { pm.getLaunchIntentForPackage(it.packageName) != null && pm.getApplicationLabel(it).toString().contains(n, true) }
        return when {
            hits.isEmpty() -> null to "No installed app is called '$n'."
            hits.size > 1 -> {
                val exact = hits.firstOrNull { pm.getApplicationLabel(it).toString().equals(n, true) }
                if (exact != null) exact.packageName to null
                else null to "More than one app matches '$n': ${hits.take(5).joinToString { pm.getApplicationLabel(it).toString() }}. Ask which one."
            }
            else -> hits[0].packageName to null
        }
    }

    private fun result(label: String, r: ShizukuManager.Result): JSONObject {
        val out = r.out.take(3000)
        return if (r.ok) ok(if (out.isBlank()) "$label: done." else "$label: done.").put("output", out)
        else fail("$label failed (code ${r.code}): ${out.take(300)}").put("output", out)
    }

    private fun on(s: String) = s.lowercase(Locale.ROOT).trim() in setOf("on", "true", "1", "enable", "enabled", "yes")

    suspend fun handle(ctx: Context, args: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        val app = ctx.applicationContext
        val action = args.optString("action", "status").lowercase(Locale.ROOT).trim()

        if (action == "request") return@withContext requestAccess(app)
        if (action == "status") {
            val st = ShizukuManager.state(app)
            val j = ok(
                when (st) {
                    ShizukuManager.State.READY -> "Shizuku is ACTIVE (${ShizukuManager.mode()}). I can grant myself every permission and do shell-level actions."
                    else -> ShizukuManager.howTo(st)
                }
            ).put("state", st.name).put("installed", ShizukuManager.isInstalled(app)).put("running", ShizukuManager.isRunning())
            return@withContext j
        }
        if (!ShizukuManager.hasPermission()) return@withContext requestAccess(app)

        val pkgName = app.packageName
        try {
            when (action) {
                "grant_all" -> {
                    val rep = ShizukuGrant.grantAll(app)
                    ok("Done: ${rep.summary()}")
                }
                "grant" -> {
                    val which = args.optString("which", "all").trim().lowercase(Locale.ROOT)
                    val rep = ShizukuGrant.grantNamed(app, which)
                    val good = ShizukuGrant.verified(app, which)
                    if (good) ok("'$which' is granted now. ${rep.summary()}") else fail("I tried to grant '$which' through Shizuku but Android still says no. ${rep.summary()}")
                }
                "shell", "run" -> {
                    val cmd = args.optString("command").trim()
                    val v = ShizukuGuard.classify(cmd)
                    when {
                        v.risk == ShizukuGuard.Risk.DENY -> fail("I will not run that: ${v.why}.")
                        v.risk == ShizukuGuard.Risk.CONFIRM && !args.optBoolean("confirmed", false) ->
                            JSONObject().put("success", false).put("requires_confirmation", true)
                                .put("message", "Not run yet: ${v.why}. Tell the user exactly what it will do and ask for a clear yes, then call again with confirmed=true.")
                        else -> result("Command", ShizukuManager.exec(cmd, (args.optInt("timeout_seconds", 20).coerceIn(3, 120) * 1000L)))
                    }
                }
                "tap" -> result("Tap", ShizukuManager.exec("input tap ${args.optInt("x")} ${args.optInt("y")}"))
                "swipe" -> {
                    val d = args.optInt("duration", 300).coerceIn(50, 5000)
                    result("Swipe", ShizukuManager.exec("input swipe ${args.optInt("x")} ${args.optInt("y")} ${args.optInt("x2")} ${args.optInt("y2")} $d"))
                }
                "long_press" -> result("Long press", ShizukuManager.exec("input swipe ${args.optInt("x")} ${args.optInt("y")} ${args.optInt("x")} ${args.optInt("y")} ${args.optInt("duration", 900).coerceIn(300, 5000)}"))
                "text", "type" -> {
                    val t = args.optString("text")
                    if (t.isEmpty()) fail("What should I type?")
                    else if (t.any { it.code > 127 }) fail("Typing non-English letters (like Bangla) through input is not possible. Use the screen/accessibility typing instead.")
                    else result("Typing", ShizukuManager.exec("input text ${q(t.replace(" ", "%s"))}"))
                }
                "key" -> {
                    val k = args.optString("key").trim().lowercase(Locale.ROOT)
                    val code = KEYS[k] ?: k.toIntOrNull()
                    if (code == null) fail("Unknown key '$k'. Known: ${KEYS.keys.joinToString()}.") else result("Key $k", ShizukuManager.exec("input keyevent $code"))
                }
                "open_app" -> {
                    val (pkg, err) = resolvePackage(app, args.optString("package").ifBlank { args.optString("name") })
                    if (pkg == null) fail(err ?: "Unknown app.") else result("Open $pkg", ShizukuManager.exec("monkey -p $pkg -c android.intent.category.LAUNCHER 1"))
                }
                "force_stop" -> {
                    val (pkg, err) = resolvePackage(app, args.optString("package").ifBlank { args.optString("name") })
                    if (pkg == null) fail(err ?: "Unknown app.")
                    else if (pkg == pkgName) fail("I will not stop myself.")
                    else result("Stop $pkg", ShizukuManager.exec("am force-stop $pkg"))
                }
                "screenshot" -> {
                    val path = args.optString("path").ifBlank { "/sdcard/Pictures/ARKITAK_${System.currentTimeMillis() / 1000}.png" }
                    File(path).parentFile?.mkdirs()
                    val r = ShizukuManager.exec("screencap -p ${q(path)}")
                    if (r.ok) ok("Screenshot saved to $path").put("path", path) else result("Screenshot", r)
                }
                "toggle" -> {
                    val what = args.optString("what").lowercase(Locale.ROOT).trim()
                    val state = on(args.optString("state", "on"))
                    val cmd = when (what) {
                        "wifi" -> "svc wifi ${if (state) "enable" else "disable"}"
                        "data", "mobile_data" -> "svc data ${if (state) "enable" else "disable"}"
                        "bluetooth" -> "svc bluetooth ${if (state) "enable" else "disable"} || cmd bluetooth_manager ${if (state) "enable" else "disable"}"
                        "airplane" -> "cmd connectivity airplane-mode ${if (state) "enable" else "disable"} || (settings put global airplane_mode_on ${if (state) 1 else 0}; am broadcast -a android.intent.action.AIRPLANE_MODE --ez state $state)"
                        "battery_saver" -> "settings put global low_power ${if (state) 1 else 0}"
                        "rotation" -> "settings put system accelerometer_rotation ${if (state) 1 else 0}"
                        "location" -> "cmd location set-location-enabled $state"
                        "dnd" -> "cmd notification set_dnd ${if (state) "priority" else "off"}"
                        "nfc" -> "svc nfc ${if (state) "enable" else "disable"}"
                        "stay_awake" -> "svc power stayon ${if (state) "true" else "false"}"
                        else -> null
                    }
                    if (cmd == null) fail("I can toggle: wifi, data, bluetooth, airplane, battery_saver, rotation, location, dnd, nfc, stay_awake.")
                    else result("$what ${if (state) "on" else "off"}", ShizukuManager.exec(cmd))
                }
                "set" -> {
                    val what = args.optString("what").lowercase(Locale.ROOT).trim()
                    val v = args.optInt("value", -1)
                    when (what) {
                        "brightness" -> if (v !in 0..255) fail("Brightness must be 0-255.")
                        else result("Brightness $v", ShizukuManager.exec("settings put system screen_brightness_mode 0; settings put system screen_brightness $v"))
                        "volume" -> if (v !in 0..30) fail("Volume must be 0-30.")
                        else result("Volume $v", ShizukuManager.exec("cmd media_session volume --stream 3 --set $v || media volume --stream 3 --set $v"))
                        "screen_timeout" -> if (v < 5) fail("Give the seconds (5 or more).")
                        else result("Screen timeout", ShizukuManager.exec("settings put system screen_off_timeout ${v * 1000}"))
                        else -> fail("I can set: brightness (0-255), volume (0-30), screen_timeout (seconds).")
                    }
                }
                "install_apk" -> {
                    val path = args.optString("path").trim()
                    if (path.isEmpty() || !File(path).exists()) fail("I cannot find that APK file.")
                    else result("Install", ShizukuManager.exec("pm install -r -d ${q(path)}", 120_000L))
                }
                "uninstall", "clear_data" -> {
                    val (pkg, err) = resolvePackage(app, args.optString("package").ifBlank { args.optString("name") })
                    if (pkg == null) fail(err ?: "Unknown app.")
                    else if (pkg == pkgName) fail("I will not do that to myself.")
                    else if (!args.optBoolean("confirmed", false))
                        JSONObject().put("success", false).put("requires_confirmation", true)
                            .put("message", "Not done yet. Ask the user clearly: ${if (action == "uninstall") "uninstall" else "erase all data of"} $pkg? Only after a yes call again with confirmed=true.")
                    else result(action, ShizukuManager.exec(if (action == "uninstall") "pm uninstall $pkg" else "pm clear $pkg"))
                }
                "grant_permission" -> {
                    val (pkg, err) = resolvePackage(app, args.optString("package").ifBlank { pkgName })
                    val perm = args.optString("permission").trim()
                    if (pkg == null) fail(err ?: "Unknown app.")
                    else if (perm.isEmpty()) fail("Which permission?")
                    else if (pkg != pkgName && !args.optBoolean("confirmed", false))
                        JSONObject().put("success", false).put("requires_confirmation", true)
                            .put("message", "Ask the user: allow $perm for $pkg? Only after a yes call again with confirmed=true.")
                    else result("Grant", ShizukuManager.exec("pm grant $pkg ${if (perm.contains('.')) perm else "android.permission.$perm"}"))
                }
                "list_apps" -> {
                    val f = args.optString("filter").trim().lowercase(Locale.ROOT)
                    val r = ShizukuManager.exec("pm list packages -3")
                    val names = r.out.lineSequence().map { it.removePrefix("package:").trim() }.filter { it.isNotEmpty() && (f.isEmpty() || it.lowercase(Locale.ROOT).contains(f)) }.take(80).toList()
                    ok("${names.size} app(s): ${names.joinToString(", ")}").put("apps", JSONArray(names))
                }
                "current_app" -> result("Current app", ShizukuManager.exec("dumpsys activity activities | grep -E 'topResumedActivity|mResumedActivity' | head -3"))
                "battery" -> result("Battery", ShizukuManager.exec("dumpsys battery | head -20"))
                "info" -> result("Device", ShizukuManager.exec("getprop ro.product.model; getprop ro.build.version.release; getprop ro.build.version.sdk; getprop ro.product.manufacturer"))
                "reboot" -> {
                    if (!args.optBoolean("confirmed", false))
                        JSONObject().put("success", false).put("requires_confirmation", true).put("message", "Ask the user clearly: restart the phone now? Only after a yes call again with confirmed=true.")
                    else result("Reboot", ShizukuManager.exec("svc power reboot"))
                }
                else -> fail("Unknown action '$action'. Use status, request, grant_all, grant, shell, tap, swipe, long_press, text, key, open_app, force_stop, screenshot, toggle, set, install_apk, uninstall, clear_data, grant_permission, list_apps, current_app, battery, info or reboot.")
            }
        } catch (e: Exception) {
            fail("Shizuku action failed: ${e.message?.take(100)}")
        }
    }

    fun declaration(): JSONObject {
        val p = JSONObject()
        fun s(n: String, d: String) = p.put(n, JSONObject().put("type", "STRING").put("description", d))
        fun i(n: String, d: String) = p.put(n, JSONObject().put("type", "INTEGER").put("description", d))
        s("action", "status, request, grant_all, grant, shell, tap, swipe, long_press, text, key, open_app, force_stop, screenshot, toggle, set, install_apk, uninstall, clear_data, grant_permission, list_apps, current_app, battery, info, reboot")
        s("which", "For grant: the permission name (microphone, camera, contacts, sms, calls, calendar, location, location_always, storage, all_files, write_settings, overlay, usage_access, notification_access, dnd_access, accessibility, battery, exact_alarm, device_admin, secure_settings, dump or all)")
        s("command", "For shell: the command line")
        p.put("confirmed", JSONObject().put("type", "BOOLEAN").put("description", "true only after the user clearly said yes to this exact risky action"))
        i("x", "Screen x for tap/swipe/long_press"); i("y", "Screen y"); i("x2", "Swipe end x"); i("y2", "Swipe end y"); i("duration", "Milliseconds for swipe/long_press")
        s("text", "Text to type (English letters only)")
        s("key", "Key name (home, back, recents, power, enter, volume_up, volume_down, wakeup, sleep, ...) or a number")
        s("package", "App package name or the app's name for open_app/force_stop/uninstall/clear_data/grant_permission")
        s("path", "File path for install_apk or screenshot")
        s("what", "For toggle: wifi, data, bluetooth, airplane, battery_saver, rotation, location, dnd, nfc, stay_awake. For set: brightness, volume, screen_timeout")
        s("state", "on or off (for toggle)")
        i("value", "Number for set")
        s("permission", "Permission for grant_permission")
        s("filter", "Optional text filter for list_apps")
        return JSONObject().put("name", "shizuku").put(
            "description",
            "Advanced control of the phone through Shizuku (shell-level rights). Use it for what no simpler tool does: grant yourself ANY missing permission without pop-ups (action=grant_all or grant), tap/swipe/type/press keys, open or force-stop apps, take screenshots, switch Wi-Fi/mobile data/Bluetooth/airplane/battery saver/rotation/location/DND, set brightness or volume, install an APK, list apps, read the current app or battery, or run a shell command. " +
                "If Shizuku is not ready the tool says what the user must do (install it, start it, tap Allow): tell them in simple words. Risky actions (uninstall, clear data, reboot, rm, settings put ...) come back with requires_confirmation: read exactly what will happen to the user and only after a clear yes call again with confirmed=true. Never claim success unless the result says success."
        ).put("parameters", JSONObject().put("type", "OBJECT").put("properties", p))
    }
}
