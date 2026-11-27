package com.jarvis.assistant.shizuku

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * The "shizuku" tool of ARKITAK: full integration with ShizukuCoordinator, ShizukuPermissionManager,
 * and SystemAccessService covering status, server start, pairing guidance, pending/authorized app
 * inspection, diagnostics, capability audits, and all guarded shell/system actions.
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
        return if (r.ok) ok("$label: done.").put("output", out)
        else fail("$label failed (code ${r.code}): ${out.take(300)}").put("output", out)
    }

    private fun fromOp(r: SystemOpResult): JSONObject = JSONObject().apply {
        put("success", r.success)
        put("message", r.message)
        if (r.output.isNotBlank()) put("output", r.output.take(3000))
        if (r.requiresConfirmation) put("requires_confirmation", true)
        if (r.unsupportedByUid) put("unsupported_by_uid", true)
    }

    private fun on(s: String) = s.lowercase(Locale.ROOT).trim() in setOf("on", "true", "1", "enable", "enabled", "yes")

    suspend fun handle(ctx: Context, args: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        val app = ctx.applicationContext
        val sys = SystemAccessService.getInstance()
        val action = args.optString("action", "status").lowercase(Locale.ROOT).trim()

        // Actions that work cleanly even before server connection is active
        when (action) {
            "request" -> return@withContext requestAccess(app)
            "status" -> {
                ShizukuCoordinator.refreshState(app)
                val snap = ShizukuCoordinator.snapshot.value
                val st = ShizukuManager.state(app)
                val pending = ShizukuPermissionManager.getPendingRequests(app)
                val granted = ShizukuPermissionManager.getGrantedApps(app)
                return@withContext JSONObject()
                    .put("success", true)
                    .put("connection_state", snap.state.label)
                    .put("state", st.name)
                    .put("connected", snap.state == ShizukuConnectionState.CONNECTED)
                    .put("paired", snap.hasPairedBefore)
                    .put("wireless_debugging", snap.wirelessDebugging.wirelessDebuggingEnabled)
                    .put("uid", snap.serverUid)
                    .put("mode", snap.serverMode)
                    .put("pending_requests", pending.size)
                    .put("authorized_apps", granted.size)
                    .put("message", "${snap.state.label}: ${snap.statusDetail}")
            }
            "start_server", "reconnect" -> {
                val host = args.optString("host").trim().takeIf { it.isNotEmpty() }
                val port = args.optInt("port", -1).takeIf { it in 1..65535 }
                val outcome = ShizukuCoordinator.startServer(app, host, port)
                return@withContext JSONObject()
                    .put("success", outcome.success)
                    .put("connection_state", outcome.state.label)
                    .put("message", outcome.message)
            }
            "pairing_instructions", "how_to_pair" -> {
                val ep = ShizukuCoordinator.snapshot.value.pairingEndpoint
                val epHint = ep?.let { " Detected pairing port on device: ${it.host}:${it.port}." } ?: ""
                return@withContext ok(
                    "To pair Advanced Access, open Developer options -> Wireless debugging -> 'Pair device with pairing code', " +
                        "then enter the IP/port and 6-digit pairing code in ARKITAK's Advanced Access screen.$epHint " +
                        "After pairing shows 'Paired', tap 'Start / Initialize Server' to connect."
                )
            }
            "list_pending" -> {
                val pending = ShizukuPermissionManager.getPendingRequests(app)
                val arr = JSONArray(pending.map { JSONObject().put("app_name", it.appLabel).put("package_name", it.packageName).put("uid", it.uid) })
                val msg = if (pending.isEmpty()) "No apps have pending Shizuku access requests right now."
                else "Pending Shizuku requests (${pending.size}): ${pending.joinToString { it.appLabel }}."
                return@withContext ok(msg).put("pending_apps", arr)
            }
            "list_authorized" -> {
                val granted = ShizukuPermissionManager.getGrantedApps(app)
                val arr = JSONArray(granted.map { JSONObject().put("app_name", it.appLabel).put("package_name", it.packageName).put("uid", it.uid) })
                val msg = if (granted.isEmpty()) "No third-party apps currently have granted Shizuku access."
                else "Authorized Shizuku apps (${granted.size}): ${granted.joinToString { it.appLabel }}."
                return@withContext ok(msg).put("authorized_apps", arr)
            }
            "diagnostics" -> {
                return@withContext ok(ShizukuCoordinator.buildDiagnosticsReport(app))
            }
            "capabilities" -> {
                return@withContext sys.auditCapabilitiesJson(app)
            }
        }

        if (!ShizukuManager.hasPermission()) return@withContext requestAccess(app)

        val pkgName = app.packageName
        try {
            when (action) {
                "grant_all" -> ok("Done: ${ShizukuGrant.grantAll(app).summary()}")
                "grant" -> {
                    val which = args.optString("which", "all").trim().lowercase(Locale.ROOT)
                    val rep = ShizukuGrant.grantNamed(app, which)
                    val good = ShizukuGrant.verified(app, which)
                    if (good) ok("'$which' is granted now. ${rep.summary()}")
                    else fail("I tried to grant '$which' through Shizuku but Android still says no. ${rep.summary()}")
                }
                "shell", "run" -> fromOp(
                    sys.runShell(
                        command = args.optString("command"),
                        confirmed = args.optBoolean("confirmed", false),
                        timeoutMs = args.optInt("timeout_seconds", 20).coerceIn(3, 120) * 1000L
                    )
                )
                "tap" -> fromOp(sys.inputTap(args.optInt("x"), args.optInt("y")))
                "swipe" -> fromOp(sys.inputSwipe(args.optInt("x"), args.optInt("y"), args.optInt("x2"), args.optInt("y2"), args.optInt("duration", 300)))
                "long_press" -> fromOp(sys.inputSwipe(args.optInt("x"), args.optInt("y"), args.optInt("x"), args.optInt("y"), args.optInt("duration", 900).coerceIn(300, 5000)))
                "text", "type" -> fromOp(sys.inputAsciiText(args.optString("text")))
                "key" -> {
                    val k = args.optString("key").trim().lowercase(Locale.ROOT)
                    val code = KEYS[k] ?: k.toIntOrNull()
                    if (code == null) fail("Unknown key '$k'. Known: ${KEYS.keys.joinToString()}.") else fromOp(sys.inputKeyEvent(code))
                }
                "open_app" -> {
                    val (pkg, err) = resolvePackage(app, args.optString("package").ifBlank { args.optString("name") })
                    if (pkg == null) fail(err ?: "Unknown app.") else result("Open $pkg", ShizukuManager.exec("monkey -p $pkg -c android.intent.category.LAUNCHER 1"))
                }
                "force_stop" -> {
                    val (pkg, err) = resolvePackage(app, args.optString("package").ifBlank { args.optString("name") })
                    if (pkg == null) fail(err ?: "Unknown app.") else fromOp(sys.forceStopApp(pkg, pkgName))
                }
                "screenshot" -> {
                    val path = args.optString("path").ifBlank { "/sdcard/Pictures/ARKITAK_${System.currentTimeMillis() / 1000}.png" }
                    fromOp(sys.captureScreenshot(path)).put("path", path)
                }
                "toggle" -> fromOp(sys.toggleSystemFeature(args.optString("what"), on(args.optString("state", "on"))))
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
                "install_apk" -> fromOp(sys.installApk(args.optString("path")))
                "install_split_apks" -> {
                    val pathsList = mutableListOf<String>()
                    val arr = args.optJSONArray("paths")
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            arr.optString(i).trim().takeIf { it.isNotEmpty() }?.let(pathsList::add)
                        }
                    }
                    if (pathsList.isEmpty()) {
                        args.optString("path").split(',', ';', '\n').map { it.trim() }.filter { it.isNotEmpty() }.forEach(pathsList::add)
                    }
                    fromOp(sys.installSplitApks(pathsList))
                }
                "uninstall" -> {
                    val (pkg, err) = resolvePackage(app, args.optString("package").ifBlank { args.optString("name") })
                    if (pkg == null) fail(err ?: "Unknown app.") else fromOp(sys.uninstallPackage(pkg, pkgName, args.optBoolean("confirmed", false)))
                }
                "suspend_app", "unsuspend_app" -> {
                    val (pkg, err) = resolvePackage(app, args.optString("package").ifBlank { args.optString("name") })
                    val doSuspend = action == "suspend_app"
                    if (pkg == null) fail(err ?: "Unknown app.")
                    else fromOp(sys.suspendPackage(pkg, doSuspend, pkgName, args.optBoolean("confirmed", false)))
                }
                "hide_app", "unhide_app" -> {
                    val (pkg, err) = resolvePackage(app, args.optString("package").ifBlank { args.optString("name") })
                    val doHide = action == "hide_app"
                    if (pkg == null) fail(err ?: "Unknown app.")
                    else fromOp(sys.hidePackage(pkg, doHide, pkgName, args.optBoolean("confirmed", false)))
                }
                "roles" -> {
                    val op = args.optString("operation", "list")
                    val role = args.optString("role").ifBlank { args.optString("what") }
                    val rawPkg = args.optString("package").ifBlank { args.optString("name") }
                    val resolvedPkg = if (rawPkg.isNotBlank()) resolvePackage(app, rawPkg).first ?: rawPkg else ""
                    fromOp(sys.manageRole(op, role, resolvedPkg, args.optBoolean("confirmed", false)))
                }
                "overlays" -> {
                    val op = args.optString("operation", "list")
                    val pkg = args.optString("package").ifBlank { args.optString("name") }
                    fromOp(sys.manageOverlays(op, pkg, args.optBoolean("confirmed", false)))
                }
                "shortcuts" -> {
                    val rawPkg = args.optString("package").ifBlank { args.optString("name") }
                    val pkg = if (rawPkg.isNotBlank()) resolvePackage(app, rawPkg).first ?: rawPkg else ""
                    fromOp(sys.inspectShortcuts(pkg))
                }
                "content_query" -> fromOp(
                    sys.contentQuery(
                        uri = args.optString("uri"),
                        projection = args.optString("projection"),
                        where = args.optString("where")
                    )
                )
                "statusbar" -> fromOp(sys.statusBarAction(args.optString("operation", "expand_notifications")))
                "reset_appops" -> {
                    val (pkg, err) = resolvePackage(app, args.optString("package").ifBlank { pkgName })
                    if (pkg == null) fail(err ?: "Unknown app.")
                    else fromOp(sys.resetAppOps(pkg, pkgName, args.optBoolean("confirmed", false)))
                }
                "clear_data" -> {
                    val (pkg, err) = resolvePackage(app, args.optString("package").ifBlank { args.optString("name") })
                    if (pkg == null) fail(err ?: "Unknown app.") else fromOp(sys.clearAppData(pkg, pkgName, args.optBoolean("confirmed", false)))
                }
                "grant_permission" -> {
                    val (pkg, err) = resolvePackage(app, args.optString("package").ifBlank { pkgName })
                    val perm = args.optString("permission").trim()
                    if (pkg == null) fail(err ?: "Unknown app.") else fromOp(sys.grantRuntimePermission(pkg, perm, pkgName, args.optBoolean("confirmed", false)))
                }
                "list_apps" -> fromOp(sys.listPackages(thirdPartyOnly = true, filter = args.optString("filter")))
                "app_info" -> {
                    val (pkg, err) = resolvePackage(app, args.optString("package").ifBlank { args.optString("name") })
                    if (pkg == null) fail(err ?: "Unknown app.") else fromOp(sys.getAppInfo(pkg))
                }
                "processes" -> fromOp(sys.listRunningProcesses())
                "appops" -> {
                    val (pkg, err) = resolvePackage(app, args.optString("package").ifBlank { pkgName })
                    if (pkg == null) fail(err ?: "Unknown app.")
                    else {
                        val op = args.optString("op").trim()
                        val mode = args.optString("mode").trim()
                        if (op.isNotEmpty() && mode.isNotEmpty()) {
                            fromOp(sys.setAppOp(pkg, op, mode, args.optBoolean("confirmed", false)))
                        } else {
                            fromOp(sys.getAppOps(pkg))
                        }
                    }
                }
                "current_app" -> fromOp(sys.getCurrentTopApp())
                "battery" -> fromOp(sys.dumpsysSection("battery", 25))
                "info" -> fromOp(sys.getDeviceInfo())
                "reboot" -> fromOp(sys.runShell("svc power reboot", confirmed = args.optBoolean("confirmed", false)))
                else -> fail("Unknown action '$action'.")
            }
        } catch (e: Exception) {
            fail("Shizuku action failed: ${e.message?.take(100)}")
        }
    }

    fun declaration(): JSONObject {
        val p = JSONObject()
        fun s(n: String, d: String) = p.put(n, JSONObject().put("type", "STRING").put("description", d))
        fun i(n: String, d: String) = p.put(n, JSONObject().put("type", "INTEGER").put("description", d))
        s(
            "action",
            "status, start_server, reconnect, pairing_instructions, list_pending, list_authorized, diagnostics, capabilities, " +
                "request, grant_all, grant, shell, tap, swipe, long_press, text, key, open_app, force_stop, screenshot, toggle, set, " +
                "install_apk, install_split_apks, uninstall, suspend_app, unsuspend_app, hide_app, unhide_app, roles, overlays, " +
                "shortcuts, content_query, statusbar, reset_appops, clear_data, grant_permission, list_apps, app_info, processes, appops, current_app, battery, info, reboot"
        )
        s("which", "For grant: permission name (microphone, camera, contacts, sms, calls, calendar, location, location_always, storage, all_files, write_settings, overlay, usage_access, notification_access, dnd_access, accessibility, battery, exact_alarm, device_admin, secure_settings, dump or all)")
        s("command", "For shell: the command line")
        p.put("confirmed", JSONObject().put("type", "BOOLEAN").put("description", "true only after the user clearly said yes to this exact risky action"))
        s("host", "Optional ADB host IP for start_server")
        i("port", "Optional ADB connect port for start_server")
        i("x", "Screen x for tap/swipe/long_press"); i("y", "Screen y"); i("x2", "Swipe end x"); i("y2", "Swipe end y"); i("duration", "Milliseconds for swipe/long_press")
        s("text", "Text to type (English letters only)")
        s("key", "Key name (home, back, recents, power, enter, volume_up, volume_down, wakeup, sleep, ...) or a number")
        s("package", "App package name or the app's name for open_app/force_stop/uninstall/suspend_app/hide_app/clear_data/grant_permission/app_info/appops/reset_appops")
        s("op", "AppOp name when setting or updating AppOps (e.g. SYSTEM_ALERT_WINDOW)")
        s("mode", "AppOp mode: allow, ignore, deny, default")
        s("operation", "Operation for roles (list/add/remove), overlays (list/enable/disable), or statusbar (expand_notifications/expand_settings/collapse)")
        s("role", "Android Role name for roles (e.g. android.app.role.ASSISTANT)")
        s("uri", "content:// URI for content_query")
        s("projection", "Optional column projection for content_query")
        s("where", "Optional SQL filter for content_query")
        s("path", "File path for install_apk, screenshot, or comma-separated paths for install_split_apks")
        p.put("paths", JSONObject().put("type", "ARRAY").put("items", JSONObject().put("type", "STRING")).put("description", "Array of APK paths for install_split_apks"))
        s("what", "For toggle: wifi, data, bluetooth, airplane, battery_saver, rotation, location, dnd, nfc, stay_awake. For set: brightness, volume, screen_timeout")
        s("state", "on or off (for toggle)")
        i("value", "Number for set")
        s("permission", "Permission for grant_permission")
        s("filter", "Optional text filter for list_apps")
        return JSONObject().put("name", "shizuku").put(
            "description",
            "Built-in Advanced System Access & Shizuku control: check Wireless ADB & Shizuku status (action=status), start/reconnect the server (start_server/reconnect), " +
                "give pairing instructions (pairing_instructions), list pending or authorized apps (list_pending/list_authorized), inspect diagnostics or capability audit (diagnostics/capabilities), " +
                "grant ARKITAK permissions silently (grant_all/grant), install single/split APKs, suspend/hide/force-stop packages, control Roles/Overlays/StatusBar/Shortcuts/ContentProviders, " +
                "inspect processes/apps/AppOps, control toggles/settings, or run a guarded shell command. " +
                "To grant or deny a pending app's Shizuku permission by voice, use grant_shizuku_access or deny_shizuku_access."
        ).put("parameters", JSONObject().put("type", "OBJECT").put("properties", p))
    }

    fun grantAccessDeclaration(): JSONObject {
        val props = JSONObject().put(
            "app_name",
            JSONObject()
                .put("type", "STRING")
                .put("description", "Spoken app name or package name from the currently pending Shizuku access requests (e.g. 'Termux', 'MT Manager').")
        )
        return JSONObject()
            .put("name", "grant_shizuku_access")
            .put("description", "Grant a pending Shizuku access request for an app by spoken name (strict owner-only; searches pending requests only).")
            .put(
                "parameters",
                JSONObject()
                    .put("type", "OBJECT")
                    .put("properties", props)
                    .put("required", JSONArray().put("app_name"))
            )
    }

    fun denyAccessDeclaration(): JSONObject {
        val props = JSONObject().put(
            "app_name",
            JSONObject()
                .put("type", "STRING")
                .put("description", "Spoken app name or package name from the currently pending Shizuku access requests to deny.")
        )
        return JSONObject()
            .put("name", "deny_shizuku_access")
            .put("description", "Deny a pending Shizuku access request for an app by spoken name (strict owner-only; searches pending requests only).")
            .put(
                "parameters",
                JSONObject()
                    .put("type", "OBJECT")
                    .put("properties", props)
                    .put("required", JSONArray().put("app_name"))
            )
    }
}
