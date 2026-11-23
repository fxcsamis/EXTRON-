package com.jarvis.assistant.util

import android.Manifest
import android.app.AlarmManager
import android.app.AppOpsManager
import android.app.usage.UsageStatsManager
import android.content.ContentProviderOperation
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.Process
import android.provider.CalendarContract
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings
import android.provider.Telephony
import android.telecom.TelecomManager
import android.telephony.SmsManager
import android.webkit.MimeTypeMap
import androidx.core.app.NotificationManagerCompat
import com.jarvis.assistant.admin.ArkitakDeviceAdminReceiver
import com.jarvis.assistant.chat.ChatLlm
import com.jarvis.assistant.remote.TelegramBridge
import com.jarvis.assistant.remote.TelegramRemote
import com.jarvis.assistant.ui.permission.PermissionRequestActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * The phone's own powers, one tool each: SMS, call log, contacts, call control, files, calendar, app usage, installed
 * apps, and a permission centre that shows what is granted and asks for what is missing.
 *
 * Rules that apply to every tool here:
 *  - Everything returned is real data read from the phone, or an honest reason it could not be done.
 *  - Anything that reaches other people or destroys data (sending an SMS, deleting or overwriting a file) is only done
 *    when the call carries confirmed=true, which the assistant may set only after the user has clearly said yes.
 *  - A missing permission is reported with the exact fix (permission_center) instead of failing silently.
 */
object PhoneAccess {

    val TOOL_NAMES = setOf(
        "permission_center", "send_sms", "read_sms", "read_call_log", "add_contact", "call_control",
        "file_manager", "send_file_to_telegram", "calendar_event", "app_usage", "list_installed_apps"
    )

    @Volatile internal var storageRootProvider: () -> File = { Environment.getExternalStorageDirectory().canonicalFile }
    @Volatile internal var allFilesGrantOverride: ((Context) -> Boolean)? = null

    // ------------------------------------------------------------------ helpers

    private fun ok(msg: String) = JSONObject().put("success", true).put("message", msg)
    private fun fail(msg: String) = JSONObject().put("success", false).put("message", msg)

    private fun has(ctx: Context, perm: String) =
        ctx.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED

    private fun needs(group: String, what: String): JSONObject {
        if (com.jarvis.assistant.shizuku.ShizukuManager.hasPermission()) {
            return fail("$what needs '$group'. Shizuku is connected, so call permission_center(action=\"request\", which=\"$group\") to grant it silently (never ask the user to tap Allow).")
        }
        return fail("$what needs the '$group' permission, which is not granted. Call permission_center(action=\"request\", which=\"$group\") and ask the user to tap Allow.")
    }

    private fun fmt(ms: Long): String = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(ms))

    private fun launch(ctx: Context, intent: Intent) {
        try {
            ActivityLauncherHelper.startActivitySafely(ctx, intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
            ctx.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    // ------------------------------------------------------------------ permission centre

    private fun runtimeGroups(ctx: Context): LinkedHashMap<String, List<String>> {
        val g = LinkedHashMap<String, List<String>>()
        g["microphone"] = listOf(Manifest.permission.RECORD_AUDIO)
        g["camera"] = listOf(Manifest.permission.CAMERA)
        g["contacts"] = listOf(Manifest.permission.READ_CONTACTS, Manifest.permission.WRITE_CONTACTS)
        g["sms"] = listOf(Manifest.permission.SEND_SMS, Manifest.permission.RECEIVE_SMS, Manifest.permission.READ_SMS)
        g["calls"] = listOf(
            Manifest.permission.CALL_PHONE, Manifest.permission.ANSWER_PHONE_CALLS,
            Manifest.permission.READ_PHONE_STATE, Manifest.permission.READ_CALL_LOG
        )
        g["calendar"] = listOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
        g["location"] = listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        g["storage"] = if (Build.VERSION.SDK_INT >= 33)
            listOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.READ_MEDIA_AUDIO)
        else listOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        if (Build.VERSION.SDK_INT >= 33) g["notifications"] = listOf(Manifest.permission.POST_NOTIFICATIONS)
        val termux = try { ctx.packageManager.getPackageInfo("com.termux", 0); true } catch (_: Exception) { false }
        if (termux) g["termux"] = listOf("com.termux.permission.RUN_COMMAND")
        if (Build.VERSION.SDK_INT >= 31) g["nearby"] = listOf(Manifest.permission.BLUETOOTH_CONNECT)
        return g
    }

    private val UNLOCKS = mapOf(
        "microphone" to "voice assistant, hearing you",
        "termux" to "running terminal commands in Termux",
        "camera" to "camera and torch features",
        "contacts" to "find contacts by name for calls/SMS, add contacts",
        "sms" to "send_sms, read_sms, SMS commands",
        "calls" to "call_contact, answer/end calls, read_call_log",
        "calendar" to "calendar_event (list and add)",
        "location" to "get_current_location, weather, nearby",
        "storage" to "reading photos, videos and music",
        "notifications" to "ARKITAK's own notifications",
        "nearby" to "Bluetooth devices",
        "location_always" to "location while the screen is off",
        "all_files" to "file_manager over all of shared storage",
        "write_settings" to "brightness, volume and system settings",
        "overlay" to "popups over other apps",
        "usage_access" to "app_usage (which apps you used and for how long)",
        "notification_access" to "reading incoming notifications and unread messages",
        "dnd_access" to "ringer_mode silent and do_not_disturb",
        "accessibility" to "seeing and tapping other apps' screens",
        "device_admin" to "lock_screen",
        "battery" to "staying alive in the background",
        "exact_alarm" to "exact reminders and alarms",
        "secure_settings" to "silent battery saver and system toggles (needs a one-time adb grant)",
        "dump" to "reading heat sources (needs a one-time adb grant)",
        "shizuku" to "granting every permission silently (no pop-ups, even after a reinstall) and shell-level control: tap, type, install apps, toggles, screenshots"
    )

    @Suppress("DEPRECATION")
    private fun usageGranted(ctx: Context): Boolean = try {
        val ops = ctx.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.packageName) == AppOpsManager.MODE_ALLOWED
    } catch (_: Exception) {
        false
    }

    internal fun allFilesGranted(ctx: Context): Boolean = allFilesGrantOverride?.invoke(ctx) ?: (
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) try {
            Environment.isExternalStorageManager()
        } catch (_: Throwable) {
            false
        }
        else has(ctx, Manifest.permission.READ_EXTERNAL_STORAGE) && has(ctx, Manifest.permission.WRITE_EXTERNAL_STORAGE)
        )

    /** Name -> granted, for every runtime group and every special access ARKITAK can use. */
    fun statusMap(ctx: Context): LinkedHashMap<String, Boolean> {
        val m = LinkedHashMap<String, Boolean>()
        for ((name, perms) in runtimeGroups(ctx)) m[name] = perms.all { has(ctx, it) }
        if (Build.VERSION.SDK_INT >= 29) m["location_always"] = has(ctx, Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        m["all_files"] = allFilesGranted(ctx)
        m["write_settings"] = Settings.System.canWrite(ctx)
        m["overlay"] = Settings.canDrawOverlays(ctx)
        m["usage_access"] = usageGranted(ctx)
        m["notification_access"] = NotificationManagerCompat.getEnabledListenerPackages(ctx).contains(ctx.packageName)
        m["dnd_access"] = (ctx.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager).isNotificationPolicyAccessGranted
        m["accessibility"] = PermissionHelper.isAccessibilityServiceEnabled(ctx)
        m["device_admin"] = ArkitakDeviceAdminReceiver.isActive(ctx)
        m["battery"] = (ctx.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(ctx.packageName)
        if (Build.VERSION.SDK_INT >= 31) {
            m["exact_alarm"] = (ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager).canScheduleExactAlarms()
        }
        m["secure_settings"] = has(ctx, Manifest.permission.WRITE_SECURE_SETTINGS)
        m["dump"] = has(ctx, Manifest.permission.DUMP)
        m["shizuku"] = com.jarvis.assistant.shizuku.ShizukuManager.hasPermission()
        return m
    }

    private fun permissionCenter(ctx: Context, args: JSONObject): JSONObject {
        val action = args.optString("action", "status").lowercase()
        val which = args.optString("which", "all").trim().lowercase()
        val status = statusMap(ctx)

        if (action != "request") {
            val granted = JSONArray(); val missing = JSONArray()
            for ((k, v) in status) {
                if (v) granted.put(k) else missing.put(JSONObject().put("name", k).put("unlocks", UNLOCKS[k] ?: ""))
            }
            return ok("${granted.length()} granted, ${missing.length()} missing.")
                .put("granted", granted).put("missing", missing)
        }

        // Shizuku: set it up, or (when it is active) grant silently with no screens and no pop-ups.
        if (which == "shizuku") return com.jarvis.assistant.shizuku.ShizukuTool.requestAccess(ctx)
        if (com.jarvis.assistant.shizuku.ShizukuManager.hasPermission()) {
            val rep = try { com.jarvis.assistant.shizuku.ShizukuGrant.grantNamed(ctx, which) } catch (_: Throwable) { null }
            val verified = try { com.jarvis.assistant.shizuku.ShizukuGrant.verified(ctx, which) } catch (_: Throwable) { false }
            if (rep != null && verified) {
                return ok("Granted silently through Shizuku (no pop-up needed): ${rep.summary()}")
            }
            if (rep != null && rep.okCount > 0) {
                return ok("Applied via Shizuku (no user tap required): ${rep.summary()}")
            }
            if (rep != null) {
                return fail("Shizuku is active and attempted '$which', so do not ask the user to tap Allow manually. Result: ${rep.summary()}")
            }
        }

        val groups = runtimeGroups(ctx)
        val toAsk = ArrayList<String>()
        val opened = ArrayList<String>()

        fun addRuntime(group: String) {
            groups[group]?.forEach { if (!has(ctx, it)) toAsk.add(it) }
        }

        when {
            which == "all" -> groups.keys.forEach { addRuntime(it) }
            groups.containsKey(which) -> addRuntime(which)
            which == "location_always" -> {
                if (!has(ctx, Manifest.permission.ACCESS_FINE_LOCATION)) addRuntime("location")
                else if (Build.VERSION.SDK_INT >= 29 && !has(ctx, Manifest.permission.ACCESS_BACKGROUND_LOCATION)) {
                    toAsk.add(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                }
            }
            which == "all_files" -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    launch(ctx, Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${ctx.packageName}")))
                    opened.add("all_files")
                } else addRuntime("storage")
            }
            which == "write_settings" -> { PermissionHelper.requestWriteSettings(ctx); opened.add(which) }
            which == "overlay" -> { PermissionHelper.requestOverlayPermission(ctx); opened.add(which) }
            which == "usage_access" -> { launch(ctx, Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)); opened.add(which) }
            which == "notification_access" -> { PermissionFix.open(ctx, PermissionFix.Kind.NOTIFICATION_ACCESS); opened.add(which) }
            which == "dnd_access" -> { launch(ctx, Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)); opened.add(which) }
            which == "accessibility" -> { PermissionHelper.openAccessibilitySettings(ctx); opened.add(which) }
            which == "battery" -> { PermissionFix.open(ctx, PermissionFix.Kind.BATTERY); opened.add(which) }
            which == "exact_alarm" -> { PermissionFix.open(ctx, PermissionFix.Kind.EXACT_ALARM); opened.add(which) }
            which == "device_admin" -> {
                launch(ctx, Intent(ctx, PermissionRequestActivity::class.java).putExtra(PermissionRequestActivity.EXTRA_DEVICE_ADMIN, true))
                opened.add(which)
            }
            which == "secure_settings" || which == "dump" -> {
                return fail(
                    "Android only lets this be granted from a computer or wireless adb, once: " +
                        "adb shell pm grant ${ctx.packageName} android.permission.${if (which == "dump") "DUMP" else "WRITE_SECURE_SETTINGS"}"
                )
            }
            else -> return fail("Unknown permission '$which'. Valid: all, ${groups.keys.joinToString()}, location_always, all_files, write_settings, overlay, usage_access, notification_access, accessibility, battery, exact_alarm, device_admin.")
        }

        if (toAsk.isNotEmpty()) {
            launch(
                ctx,
                Intent(ctx, PermissionRequestActivity::class.java)
                    .putExtra(PermissionRequestActivity.EXTRA_PERMISSIONS, toAsk.toTypedArray())
            )
            opened.add("${toAsk.size} runtime permission(s)")
        }
        if (opened.isEmpty()) return ok("Nothing to request: '$which' is already granted.")
        val specialLeft = status.filter { (k, v) -> !v && k !in groups.keys && k != which }.keys
        return ok("Opened: ${opened.joinToString()}. Ask the user to tap Allow on the screen that appeared, then check again with permission_center(action=\"status\").")
            .put("special_access_still_missing", JSONArray(specialLeft.toList()))
    }

    // ------------------------------------------------------------------ contacts / numbers

    private fun hasDigitsOnly(s: String) = s.any { it.isDigit() } && s.none { it.isLetter() }

    /** (number, display name) or an error JSON. */
    private fun resolveNumber(ctx: Context, who: String): Pair<Pair<String, String>?, JSONObject?> {
        val raw = who.trim()
        if (raw.isEmpty()) return null to fail("No recipient given.")
        if (hasDigitsOnly(raw)) return (raw.filter { it.isDigit() || it == '+' } to raw) to null
        if (!has(ctx, Manifest.permission.READ_CONTACTS)) {
            if (!com.jarvis.assistant.shizuku.ShizukuGrant.ensurePermissionIfShizuku(ctx, "contacts") &&
                !has(ctx, Manifest.permission.READ_CONTACTS)
            ) {
                return null to needs("contacts", "Finding '$raw' in contacts")
            }
        }
        val found = LinkedHashMap<String, String>()
        ctx.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER, ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME),
            "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?", arrayOf("%$raw%"),
            "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC"
        )?.use { c ->
            while (c.moveToNext() && found.size < 6) {
                val name = c.getString(1) ?: continue
                if (!found.containsKey(name)) found[name] = c.getString(0) ?: continue
            }
        }
        if (found.isEmpty()) return null to fail("No contact matches '$raw'.")
        if (found.size > 1) return null to fail("More than one contact matches '$raw': ${found.keys.joinToString()}. Ask the user which one.")
        val e = found.entries.first()
        return (e.value to e.key) to null
    }

    @Suppress("DEPRECATION")
    private fun smsManager(ctx: Context): SmsManager =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) ctx.getSystemService(SmsManager::class.java) else SmsManager.getDefault()

    private fun sendSms(ctx: Context, args: JSONObject): JSONObject {
        if (!ChatLlm.isConfigured(ctx)) return fail(ChatLlm.UNCONFIGURED_MESSAGE)
        if (!has(ctx, Manifest.permission.SEND_SMS)) {
            if (!com.jarvis.assistant.shizuku.ShizukuGrant.ensurePermissionIfShizuku(ctx, "sms") &&
                !has(ctx, Manifest.permission.SEND_SMS)
            ) {
                return needs("sms", "Sending an SMS")
            }
        }
        val text = args.optString("message").trim()
        if (text.isEmpty()) return fail("The message is empty.")
        val (target, err) = resolveNumber(ctx, args.optString("to"))
        if (err != null) return err
        val (number, name) = target!!
        if (!args.optBoolean("confirmed", false)) {
            return fail("Not sent yet. Read this back to the user and ask for a clear yes: SMS to $name ($number): \"$text\". After a yes, call send_sms again with confirmed=true.")
                .put("requires_confirmation", true)
        }
        val sm: SmsManager = smsManager(ctx)
        sm.sendMultipartTextMessage(number, null, sm.divideMessage(text), null, null)
        return ok("SMS handed to Android for $name ($number). Android does not report delivery here, so say it was sent, not delivered.")
    }

    private fun readSms(ctx: Context, args: JSONObject): JSONObject {
        if (!ChatLlm.isConfigured(ctx)) return fail(ChatLlm.UNCONFIGURED_MESSAGE)
        if (!has(ctx, Manifest.permission.READ_SMS)) {
            if (!com.jarvis.assistant.shizuku.ShizukuGrant.ensurePermissionIfShizuku(ctx, "sms") &&
                !has(ctx, Manifest.permission.READ_SMS)
            ) {
                return needs("sms", "Reading SMS")
            }
        }
        val n = args.optInt("count", 5).coerceIn(1, 20)
        val from = args.optString("from").trim()
        var sel: String? = null
        var selArgs: Array<String>? = null
        if (from.isNotEmpty()) {
            val (target, err) = if (hasDigitsOnly(from)) (from to from) to null else resolveNumber(ctx, from)
            if (err != null) return err
            val tail = target!!.first.filter { it.isDigit() }.takeLast(8)
            sel = "${Telephony.Sms.ADDRESS} LIKE ?"; selArgs = arrayOf("%$tail")
        }
        val arr = JSONArray()
        ctx.contentResolver.query(
            Telephony.Sms.CONTENT_URI, arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE, Telephony.Sms.TYPE),
            sel, selArgs, "${Telephony.Sms.DATE} DESC"
        )?.use { c ->
            while (c.moveToNext() && arr.length() < n) {
                arr.put(
                    JSONObject()
                        .put("from_or_to", c.getString(0) ?: "")
                        .put("direction", if (c.getInt(3) == Telephony.Sms.MESSAGE_TYPE_SENT) "sent" else "received")
                        .put("time", fmt(c.getLong(2)))
                        .put("text", (c.getString(1) ?: "").take(400))
                )
            }
        }
        return ok("${arr.length()} message(s).").put("messages", arr)
    }

    private fun readCallLog(ctx: Context, args: JSONObject): JSONObject {
        if (!has(ctx, Manifest.permission.READ_CALL_LOG)) {
            if (!com.jarvis.assistant.shizuku.ShizukuGrant.ensurePermissionIfShizuku(ctx, "calls") &&
                !has(ctx, Manifest.permission.READ_CALL_LOG)
            ) {
                return needs("calls", "Reading the call log")
            }
        }
        val n = args.optInt("count", 10).coerceIn(1, 30)
        val arr = JSONArray()
        ctx.contentResolver.query(
            CallLog.Calls.CONTENT_URI,
            arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.CACHED_NAME, CallLog.Calls.TYPE, CallLog.Calls.DATE, CallLog.Calls.DURATION),
            null, null, "${CallLog.Calls.DATE} DESC"
        )?.use { c ->
            while (c.moveToNext() && arr.length() < n) {
                val kind = when (c.getInt(2)) {
                    CallLog.Calls.INCOMING_TYPE -> "incoming"
                    CallLog.Calls.OUTGOING_TYPE -> "outgoing"
                    CallLog.Calls.MISSED_TYPE -> "missed"
                    CallLog.Calls.REJECTED_TYPE -> "rejected"
                    CallLog.Calls.VOICEMAIL_TYPE -> "voicemail"
                    else -> "other"
                }
                arr.put(
                    JSONObject().put("who", c.getString(1)?.takeIf { it.isNotBlank() } ?: c.getString(0) ?: "unknown")
                        .put("number", c.getString(0) ?: "").put("type", kind)
                        .put("time", fmt(c.getLong(3))).put("seconds", c.getLong(4))
                )
            }
        }
        return ok("${arr.length()} call(s).").put("calls", arr)
    }

    private fun addContact(ctx: Context, args: JSONObject): JSONObject {
        if (!has(ctx, Manifest.permission.WRITE_CONTACTS)) {
            if (!com.jarvis.assistant.shizuku.ShizukuGrant.ensurePermissionIfShizuku(ctx, "contacts") &&
                !has(ctx, Manifest.permission.WRITE_CONTACTS)
            ) {
                return needs("contacts", "Adding a contact")
            }
        }
        val name = args.optString("name").trim()
        val number = args.optString("number").trim()
        if (name.isEmpty() || number.isEmpty()) return fail("Both a name and a number are needed.")
        val ops = ArrayList<ContentProviderOperation>()
        ops.add(
            ContentProviderOperation.newInsert(ContactsContract.RawContacts.CONTENT_URI)
                .withValue(ContactsContract.RawContacts.ACCOUNT_TYPE, null)
                .withValue(ContactsContract.RawContacts.ACCOUNT_NAME, null).build()
        )
        ops.add(
            ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE)
                .withValue(ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME, name).build()
        )
        ops.add(
            ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE)
                .withValue(ContactsContract.CommonDataKinds.Phone.NUMBER, number)
                .withValue(ContactsContract.CommonDataKinds.Phone.TYPE, ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE).build()
        )
        ctx.contentResolver.applyBatch(ContactsContract.AUTHORITY, ops)
        return ok("Contact '$name' ($number) saved.")
    }

    // ------------------------------------------------------------------ call control

    private fun callControl(ctx: Context, args: JSONObject): JSONObject {
        if (!has(ctx, Manifest.permission.ANSWER_PHONE_CALLS)) {
            if (!com.jarvis.assistant.shizuku.ShizukuGrant.ensurePermissionIfShizuku(ctx, "calls") &&
                !has(ctx, Manifest.permission.ANSWER_PHONE_CALLS)
            ) {
                return needs("calls", "Answering or ending a call")
            }
        }
        val tm = ctx.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
        return when (args.optString("action").lowercase()) {
            "answer" -> { tm.acceptRingingCall(); ok("Asked Android to answer the ringing call.") }
            "end" -> {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) fail("Ending a call needs Android 9 or newer.")
                else if (tm.endCall()) ok("The call was ended.") else fail("There was no active call to end.")
            }
            else -> fail("action must be \"answer\" or \"end\".")
        }
    }

    // ------------------------------------------------------------------ files

    private fun root(): File = storageRootProvider().canonicalFile

    private fun resolvePath(path: String): File {
        val p = path.trim()
        val r = root()
        val f = when {
            p.isEmpty() || p == "~" || p == "/" -> r
            p.startsWith("~/") -> File(r, p.removePrefix("~/"))
            p.startsWith("/") -> File(p)
            else -> File(r, p)
        }
        return f.canonicalFile
    }

    private fun inside(ctx: Context, f: File): Boolean {
        val r = root().path
        val own = ctx.filesDir.parentFile?.canonicalPath ?: "\u0000"
        return f.path == r || f.path.startsWith("$r/") || f.path.startsWith(own)
    }

    private fun protectedPath(f: File): Boolean = f == root() || f.parentFile == root()

    private fun describe(f: File) = JSONObject().put("name", f.name).put("type", if (f.isDirectory) "folder" else "file")
        .put("bytes", if (f.isFile) f.length() else JSONObject.NULL).put("modified", fmt(f.lastModified()))

    private fun guessMimeType(fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (ext.isNotEmpty()) {
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.let { return it }
        }
        return when (ext) {
            "html", "htm" -> "text/html"
            "txt", "log", "md", "csv" -> "text/plain"
            "json" -> "application/json"
            "pdf" -> "application/pdf"
            "zip" -> "application/zip"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            else -> "application/octet-stream"
        }
    }

    private fun searchStorageFiles(baseDir: File, query: String, limit: Int = 50): List<File> {
        if (!baseDir.exists()) return emptyList()
        val exact = ArrayList<File>()
        val partial = ArrayList<File>()
        val relaxed = ArrayList<File>()
        val seenPaths = HashSet<String>()
        val qLower = query.lowercase(Locale.ROOT)
        val qStem = qLower.substringBeforeLast('.', qLower)
        val qNorm = qLower.replace(Regex("[^a-z0-9]"), "")
        val qStemNorm = qStem.replace(Regex("[^a-z0-9]"), "")

        fun visit(dir: File) {
            if (!dir.exists() || !dir.canRead()) return
            dir.walkTopDown().maxDepth(10).onEnter { child ->
                val p = child.path.lowercase(Locale.ROOT)
                !(child.name == "data" && child.parentFile?.name == "Android") &&
                    !p.endsWith("/android/obb") &&
                    !child.name.startsWith(".trash", ignoreCase = true)
            }.forEach { f ->
                if (!f.isFile) return@forEach
                val cPath = f.canonicalPath
                if (!seenPaths.add(cPath)) return@forEach
                val nLower = f.name.lowercase(Locale.ROOT)
                val nNorm = nLower.replace(Regex("[^a-z0-9]"), "")
                when {
                    nLower == qLower -> exact.add(f)
                    nLower.contains(qLower) || (qStem.length >= 2 && nLower.contains(qStem)) -> {
                        if (partial.size < limit) partial.add(f)
                    }
                    qNorm.length >= 3 && (nNorm == qNorm || nNorm.contains(qNorm) || (qStemNorm.length >= 3 && nNorm.contains(qStemNorm))) -> {
                        if (relaxed.size < limit) relaxed.add(f)
                    }
                }
            }
        }

        val rootDir = root()
        if (baseDir == rootDir) {
            val priorityNames = listOf("Download", "Documents", "Desktop", "ARKITAK", "ARKITAK-Memory", "WhatsApp", "Telegram", "Pictures", "DCIM")
            for (name in priorityNames) {
                val sub = File(rootDir, name)
                if (sub.exists() && sub.isDirectory) visit(sub)
            }
        }
        visit(baseDir)

        exact.sortByDescending { it.lastModified() }
        partial.sortByDescending { it.lastModified() }
        relaxed.sortByDescending { it.lastModified() }
        return (exact + partial + relaxed).distinctBy { it.canonicalPath }.take(limit)
    }

    private data class MediaMatch(val uri: Uri, val displayName: String, val size: Long, val mimeType: String, val pathHint: String)

    private fun searchMediaStore(ctx: Context, query: String): List<MediaMatch> {
        val uris = ArrayList<Uri>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            uris.add(MediaStore.Downloads.EXTERNAL_CONTENT_URI)
        }
        uris.add(MediaStore.Files.getContentUri("external"))
        val out = ArrayList<MediaMatch>()
        val qTrim = query.trim()
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.RELATIVE_PATH
        )
        for (collection in uris) {
            try {
                ctx.contentResolver.query(
                    collection,
                    projection,
                    "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?",
                    arrayOf("%$qTrim%"),
                    "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
                )?.use { c ->
                    val idIdx = c.getColumnIndex(MediaStore.MediaColumns._ID)
                    val nameIdx = c.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                    val sizeIdx = c.getColumnIndex(MediaStore.MediaColumns.SIZE)
                    val mimeIdx = c.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE)
                    val relIdx = c.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
                    while (c.moveToNext() && out.size < 20) {
                        val id = if (idIdx >= 0) c.getLong(idIdx) else continue
                        val name = if (nameIdx >= 0) c.getString(nameIdx).orEmpty() else continue
                        val size = if (sizeIdx >= 0) c.getLong(sizeIdx) else 0L
                        val mime = if (mimeIdx >= 0) c.getString(mimeIdx).orEmpty() else ""
                        val rel = if (relIdx >= 0) c.getString(relIdx).orEmpty() else ""
                        if (name.isBlank()) continue
                        out.add(
                            MediaMatch(
                                uri = android.content.ContentUris.withAppendedId(collection, id),
                                displayName = name,
                                size = size,
                                mimeType = mime.ifBlank { guessMimeType(name) },
                                pathHint = if (rel.isNotBlank()) "$rel$name" else name
                            )
                        )
                    }
                }
            } catch (_: Exception) {
            }
        }
        return out.sortedByDescending { it.displayName.equals(qTrim, ignoreCase = true) }
    }

    private suspend fun sendFileToTelegram(ctx: Context, args: JSONObject): JSONObject {
        val token = TelegramRemote.token(ctx)
        val ownerChatId = TelegramRemote.chatId(ctx).trim()
        if (token.isBlank() || ownerChatId.isBlank() || !TelegramRemote.isEnabled(ctx)) {
            return fail("Telegram remote is not linked or enabled on this device.")
        }

        val rawPath = args.optString("path").trim()
        val rawQuery = args.optString("query").trim()
        val caption = args.optString("caption").trim()
        val targetChat = args.optString("target_chat").trim()
        val delaySeconds = args.optInt("delay_seconds", 0).coerceIn(0, 120)
        val allFiles = allFilesGranted(ctx)

        if (rawPath.isEmpty() && rawQuery.isEmpty()) {
            return fail("Provide 'query' (file name like FRS.html) or 'path' to send.")
        }

        // Locate candidate file in background storage BEFORE applying any send delay.
        var directFile: File? = null
        if (rawPath.isNotEmpty()) {
            val f = resolvePath(rawPath)
            if (!inside(ctx, f)) {
                return fail("Only shared storage (${root().path}) and ARKITAK's own folder are reachable. '${f.path}' is outside.")
            }
            if (f.exists() && f.isFile && f.canRead()) {
                directFile = f
            }
        }

        val searchQuery = rawQuery.ifEmpty { File(rawPath).name }
        if (directFile == null) {
            val fsMatches = ArrayList<File>()
            if (allFiles) {
                fsMatches.addAll(searchStorageFiles(root(), searchQuery, limit = 25))
            }
            fsMatches.addAll(searchStorageFiles(ctx.filesDir, searchQuery, limit = 10))

            val distinctFs = fsMatches.distinctBy { it.canonicalPath }
            val exactFs = distinctFs.filter { it.name.equals(searchQuery, ignoreCase = true) }
            val chosenFs = when {
                exactFs.isNotEmpty() -> exactFs.first()
                distinctFs.size == 1 -> distinctFs.first()
                distinctFs.isNotEmpty() -> {
                    val stem = searchQuery.substringBeforeLast('.', searchQuery)
                    val stemExact = distinctFs.filter { it.nameWithoutExtension.equals(stem, ignoreCase = true) }
                    if (stemExact.size == 1) stemExact.first() else distinctFs.first()
                }
                else -> null
            }
            if (chosenFs != null && chosenFs.isFile && chosenFs.canRead()) {
                directFile = chosenFs
            }
        }

        var mediaFileName = ""
        var mediaPathHint = ""
        var mediaMime = "application/octet-stream"
        var mediaBytes: ByteArray? = null
        if (directFile == null) {
            val mediaMatches = searchMediaStore(ctx, searchQuery)
            for (m in mediaMatches) {
                val bytes = try {
                    ctx.contentResolver.openInputStream(m.uri)?.use { it.readBytes() }
                } catch (_: Exception) {
                    null
                } ?: continue
                if (bytes.isEmpty()) continue
                mediaFileName = m.displayName
                mediaPathHint = m.pathHint
                mediaMime = m.mimeType
                mediaBytes = bytes
                break
            }
        }

        if (directFile == null && mediaBytes == null) {
            return if (!allFiles) {
                fail("Could not find '$searchQuery' via MediaStore in the background, and 'All files access' is not granted. You can call unlock_phone() and inspect files/apps on screen, or request permission_center(action=\"request\", which=\"all_files\").")
                    .put("all_files_granted", false)
                    .put("not_found_in_background", true)
            } else {
                fail("No file matching '$searchQuery' was found in phone shared storage (${root().path}) or MediaStore in the background. If it is stored inside a specific app or cloud app, call unlock_phone() and open that app on screen.")
                    .put("all_files_granted", true)
                    .put("not_found_in_background", true)
            }
        }

        val fileName = directFile?.name ?: mediaFileName
        val filePath = directFile?.path ?: mediaPathHint
        val sizeBytes = directFile?.length() ?: (mediaBytes?.size?.toLong() ?: 0L)
        val mime = directFile?.let { guessMimeType(it.name) } ?: mediaMime
        val finalCaption = caption.ifBlank { fileName }

        suspend fun uploadTo(destChatId: String): TelegramBridge.SendResult =
            if (directFile != null) {
                TelegramBridge.sendDocument(token, destChatId, directFile, finalCaption, mime)
            } else {
                TelegramBridge.sendDocumentBytes(token, destChatId, fileName, mediaBytes!!, finalCaption, mime)
            }

        if (delaySeconds > 0) {
            TelegramBridge.updateThinkingPhase(TelegramBridge.ThinkingPhase.SENDING, "in ${delaySeconds}s")
            kotlinx.coroutines.delay(delaySeconds * 1000L)
        }
        TelegramBridge.updateThinkingPhase(TelegramBridge.ThinkingPhase.SENDING, fileName)

        if (targetChat.isBlank()) {
            val res = uploadTo(ownerChatId)
            return if (res.ok) {
                ok("Sent '$fileName' ($sizeBytes bytes) from $filePath to Telegram.")
                    .put("file_name", fileName)
                    .put("file_path", filePath)
                    .put("size_bytes", sizeBytes)
                    .put("background_without_unlock", true)
                    .put("delay_applied_seconds", delaySeconds)
            } else {
                fail("Found '$fileName' at $filePath, but Telegram upload failed: ${res.error}")
            }
        }

        val resolvedDest = TelegramBridge.resolveChatIdForUsername(ctx, targetChat) ?: targetChat
        val directRes = uploadTo(resolvedDest)
        if (directRes.ok) {
            return ok("Sent '$fileName' ($sizeBytes bytes) from $filePath to $targetChat on Telegram.")
                .put("file_name", fileName)
                .put("file_path", filePath)
                .put("size_bytes", sizeBytes)
                .put("delivered_to", targetChat)
                .put("target_reachable_by_bot", true)
                .put("background_without_unlock", true)
                .put("delay_applied_seconds", delaySeconds)
        }

        if (resolvedDest != ownerChatId) {
            val fallbackRes = uploadTo(ownerChatId)
            if (fallbackRes.ok) {
                return ok(
                    "Telegram bots cannot message $targetChat directly unless $targetChat has opened the bot and pressed /start (${directRes.error ?: "chat not found"}). " +
                        "I delivered '$fileName' ($sizeBytes bytes) to your linked owner chat instead so you can forward it."
                )
                    .put("file_name", fileName)
                    .put("file_path", filePath)
                    .put("size_bytes", sizeBytes)
                    .put("requested_target", targetChat)
                    .put("sent_to_owner_fallback", true)
                    .put("target_reachable_by_bot", false)
                    .put("background_without_unlock", true)
                    .put("delay_applied_seconds", delaySeconds)
            }
        }

        return fail("Found '$fileName' at $filePath, but Telegram upload to $targetChat failed: ${directRes.error}")
    }

    private fun fileManager(ctx: Context, args: JSONObject): JSONObject {
        if (!allFilesGranted(ctx)) return needs("all_files", "File access")
        val action = args.optString("action").lowercase()
        val f = resolvePath(args.optString("path"))
        if (!inside(ctx, f)) return fail("Only shared storage (${root().path}) and ARKITAK's own folder are reachable. '${f.path}' is outside.")
        val confirmed = args.optBoolean("confirmed", false)

        fun needConfirm(what: String) = fail("Not done yet. Ask the user for a clear yes to: $what. After a yes, call file_manager again with confirmed=true.")
            .put("requires_confirmation", true)

        return when (action) {
            "list" -> {
                if (!f.isDirectory) return fail("'${f.path}' is not a folder.")
                val items = (f.listFiles() ?: emptyArray()).sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() }))
                val arr = JSONArray(); items.take(100).forEach { arr.put(describe(it)) }
                ok("${items.size} item(s) in ${f.path}${if (items.size > 100) " (showing 100)" else ""}.").put("items", arr)
            }
            "info" -> if (!f.exists()) fail("'${f.path}' does not exist.") else ok(f.path).put("info", describe(f))
            "read" -> {
                if (!f.isFile) return fail("'${f.path}' is not a file.")
                val bytes = f.inputStream().use { ins ->
                    val buf = ByteArray(20_000)
                    var total = 0
                    while (total < buf.size) {
                        val n = ins.read(buf, total, buf.size - total)
                        if (n <= 0) break
                        total += n
                    }
                    buf.copyOf(total)
                }
                if (bytes.count { it == 0.toByte() } > 5) return fail("'${f.name}' looks like a binary file, not text.")
                ok("Read ${bytes.size} of ${f.length()} bytes.").put("text", String(bytes, Charsets.UTF_8))
            }
            "write", "append" -> {
                val text = args.optString("text")
                if (text.length > 200_000) return fail("Text is too long (max 200000 characters).")
                if (action == "write" && f.exists() && !confirmed) return needConfirm("overwrite ${f.path}")
                f.parentFile?.mkdirs()
                if (action == "append") f.appendText(text) else f.writeText(text)
                ok("${if (action == "append") "Appended to" else "Wrote"} ${f.path} (${f.length()} bytes).")
            }
            "mkdir" -> { f.mkdirs(); if (f.isDirectory) ok("Folder ready: ${f.path}") else fail("Could not create ${f.path}.") }
            "copy", "move" -> {
                val dest = resolvePath(args.optString("dest"))
                if (!inside(ctx, dest)) return fail("The destination is outside shared storage.")
                if (!f.exists()) return fail("'${f.path}' does not exist.")
                val target = if (dest.isDirectory) File(dest, f.name) else dest
                if (target.exists() && !confirmed) return needConfirm("replace ${target.path}")
                if (action == "move" && protectedPath(f)) return fail("'${f.path}' is a top-level folder and is not moved.")
                if (f.isDirectory) f.copyRecursively(target, overwrite = true) else f.copyTo(target, overwrite = true)
                if (action == "move") { if (f.isDirectory) f.deleteRecursively() else f.delete() }
                ok("${if (action == "move") "Moved" else "Copied"} to ${target.path}.")
            }
            "delete" -> {
                if (!f.exists()) return fail("'${f.path}' does not exist.")
                if (protectedPath(f)) return fail("'${f.path}' is a top-level storage folder; it is never deleted from here.")
                if (!confirmed) return needConfirm("permanently delete ${f.path}${if (f.isDirectory) " and everything in it" else ""}")
                val done = if (f.isDirectory) f.deleteRecursively() else f.delete()
                if (done) ok("Deleted ${f.path}.") else fail("Could not delete ${f.path}.")
            }
            "search" -> {
                val q = args.optString("query").trim()
                if (q.isEmpty()) return fail("Give a name to search for in 'query'.")
                val arr = JSONArray()
                searchStorageFiles(f, q, limit = 50).forEach { arr.put(describe(it).put("path", it.path)) }
                ok("${arr.length()} match(es) for '$q' under ${f.path}.").put("matches", arr)
            }
            else -> fail("action must be one of: list, info, read, write, append, mkdir, copy, move, delete, search.")
        }
    }

    // ------------------------------------------------------------------ calendar

    private fun parseTime(s: String): Long? = try {
        val t = s.trim().replace(' ', 'T').let { if (it.length == 10) it + "T09:00" else it }
        java.time.LocalDateTime.parse(t).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
    } catch (_: Exception) {
        null
    }

    private fun calendarEvent(ctx: Context, args: JSONObject): JSONObject {
        when (args.optString("action", "list").lowercase()) {
            "add" -> {
                if (!has(ctx, Manifest.permission.WRITE_CALENDAR)) {
                    if (!com.jarvis.assistant.shizuku.ShizukuGrant.ensurePermissionIfShizuku(ctx, "calendar") &&
                        !has(ctx, Manifest.permission.WRITE_CALENDAR)
                    ) {
                        return needs("calendar", "Adding a calendar event")
                    }
                }
                val title = args.optString("title").trim()
                val start = parseTime(args.optString("start")) ?: return fail("'start' must look like 2026-10-30T18:00.")
                val end = parseTime(args.optString("end")) ?: (start + 60 * 60_000L)
                if (title.isEmpty()) return fail("An event needs a title.")
                var calId: Long? = null
                ctx.contentResolver.query(
                    CalendarContract.Calendars.CONTENT_URI, arrayOf(CalendarContract.Calendars._ID),
                    "${CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL} >= ? AND ${CalendarContract.Calendars.VISIBLE} = 1",
                    arrayOf("500"), null
                )?.use { if (it.moveToFirst()) calId = it.getLong(0) }
                val id = calId ?: return fail("No writable calendar was found on this phone.")
                val v = ContentValues().apply {
                    put(CalendarContract.Events.CALENDAR_ID, id)
                    put(CalendarContract.Events.TITLE, title)
                    put(CalendarContract.Events.DESCRIPTION, args.optString("notes"))
                    put(CalendarContract.Events.DTSTART, start)
                    put(CalendarContract.Events.DTEND, end)
                    put(CalendarContract.Events.EVENT_TIMEZONE, TimeZone.getDefault().id)
                }
                val uri = ctx.contentResolver.insert(CalendarContract.Events.CONTENT_URI, v)
                return if (uri != null) ok("Event '$title' added for ${fmt(start)}.") else fail("The calendar refused the event.")
            }
            else -> {
                if (!has(ctx, Manifest.permission.READ_CALENDAR)) {
                    if (!com.jarvis.assistant.shizuku.ShizukuGrant.ensurePermissionIfShizuku(ctx, "calendar") &&
                        !has(ctx, Manifest.permission.READ_CALENDAR)
                    ) {
                        return needs("calendar", "Reading the calendar")
                    }
                }
                val days = args.optInt("days", 7).coerceIn(1, 60)
                val now = System.currentTimeMillis()
                val arr = JSONArray()
                ctx.contentResolver.query(
                    CalendarContract.Events.CONTENT_URI,
                    arrayOf(CalendarContract.Events.TITLE, CalendarContract.Events.DTSTART, CalendarContract.Events.EVENT_LOCATION),
                    "${CalendarContract.Events.DTSTART} >= ? AND ${CalendarContract.Events.DTSTART} <= ? AND ${CalendarContract.Events.DELETED} = 0",
                    arrayOf(now.toString(), (now + days * 86_400_000L).toString()), "${CalendarContract.Events.DTSTART} ASC"
                )?.use { c ->
                    while (c.moveToNext() && arr.length() < 30) {
                        arr.put(JSONObject().put("title", c.getString(0) ?: "").put("start", fmt(c.getLong(1))).put("where", c.getString(2) ?: ""))
                    }
                }
                return ok("${arr.length()} event(s) in the next $days day(s).").put("events", arr)
            }
        }
    }

    // ------------------------------------------------------------------ apps

    private fun appUsage(ctx: Context, args: JSONObject): JSONObject {
        if (!usageGranted(ctx)) {
            if (!com.jarvis.assistant.shizuku.ShizukuGrant.ensurePermissionIfShizuku(ctx, "usage_access") &&
                !usageGranted(ctx)
            ) {
                return needs("usage_access", "App usage")
            }
        }
        val hours = args.optInt("hours", 24).coerceIn(1, 24 * 14)
        val usm = ctx.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
        val end = System.currentTimeMillis()
        val stats = usm.queryAndAggregateUsageStats(end - hours * 3_600_000L, end)
        val pm = ctx.packageManager
        val arr = JSONArray()
        stats.values.filter { it.totalTimeInForeground > 60_000L }.sortedByDescending { it.totalTimeInForeground }.take(10).forEach {
            val label = try { pm.getApplicationLabel(pm.getApplicationInfo(it.packageName, 0)).toString() } catch (_: Exception) { it.packageName }
            arr.put(JSONObject().put("app", label).put("package", it.packageName).put("minutes", it.totalTimeInForeground / 60_000L))
        }
        return ok("Most used apps in the last $hours hour(s).").put("apps", arr)
    }

    private fun listApps(ctx: Context, args: JSONObject): JSONObject {
        val q = args.optString("query").trim()
        val matches = com.jarvis.assistant.data.memory.DeviceKnowledgeStore.searchApps(
            ctx, query = q, includeSystem = q.isNotEmpty(), limit = 40
        )
        val arr = JSONArray()
        matches.forEach { entry ->
            arr.put(
                JSONObject()
                    .put("app", entry.appName)
                    .put("package", entry.packageName)
                    .put("version", entry.versionName)
                    .put("category", entry.category)
                    .put("system", entry.isSystem)
            )
        }
        return ok("${arr.length()} app(s)${if (q.isEmpty()) " installed by the user" else " matching '$q'"}.").put("apps", arr)
    }

    // ------------------------------------------------------------------ entry point

    suspend fun handle(name: String, context: Context, args: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        val ctx = context.applicationContext
        try {
            when (name) {
                "permission_center" -> permissionCenter(ctx, args)
                "send_sms" -> sendSms(ctx, args)
                "read_sms" -> readSms(ctx, args)
                "read_call_log" -> readCallLog(ctx, args)
                "add_contact" -> addContact(ctx, args)
                "call_control" -> callControl(ctx, args)
                "file_manager" -> fileManager(ctx, args)
                "send_file_to_telegram" -> sendFileToTelegram(ctx, args)
                "calendar_event" -> calendarEvent(ctx, args)
                "app_usage" -> appUsage(ctx, args)
                "list_installed_apps" -> listApps(ctx, args)
                else -> fail("Unknown tool: $name")
            }
        } catch (e: SecurityException) {
            fail("Android refused this (a permission is missing): ${e.message}. Check permission_center(action=\"status\").")
        } catch (e: Exception) {
            fail("${e.javaClass.simpleName}: ${e.message}")
        }
    }

    // ------------------------------------------------------------------ Gemini tool declarations

    private fun tool(name: String, desc: String, props: List<Triple<String, String, String>>, required: List<String> = emptyList()): JSONObject {
        val p = JSONObject()
        props.forEach { (k, type, d) -> p.put(k, JSONObject().put("type", type).put("description", d)) }
        val params = JSONObject().put("type", "OBJECT").put("properties", p)
        if (required.isNotEmpty()) params.put("required", JSONArray(required))
        return JSONObject().put("name", name).put("description", desc).put("parameters", params)
    }

    fun declarations(): List<JSONObject> = listOf(
        tool(
            "permission_center",
            "Shows which Android permissions and special accesses ARKITAK has, and asks the user to grant missing ones. Use action=status to list granted/missing, action=request with which=<name> (microphone, camera, contacts, sms, calls, calendar, location, location_always, storage, all_files, write_settings, overlay, usage_access, notification_access, accessibility, battery, device_admin, or all) to open the Allow screen. Call it whenever another tool says a permission is missing.",
            listOf(
                Triple("action", "STRING", "status or request"),
                Triple("which", "STRING", "Permission group to request, or all")
            )
        ),
        tool(
            "send_sms",
            "Sends a text message by SMS to a phone number or a contact name. It is NEVER sent on the first call: it returns a preview. Read the preview to the user, and only after a clear yes call again with confirmed=true. Android does not report delivery.",
            listOf(
                Triple("to", "STRING", "Phone number or contact name"),
                Triple("message", "STRING", "The text to send"),
                Triple("confirmed", "BOOLEAN", "True only after the user clearly said yes to this exact message")
            ),
            listOf("to", "message")
        ),
        tool(
            "read_sms",
            "Reads the latest SMS messages on the phone (newest first), optionally only with one person. Use it for 'read my messages', 'what did <name> text me', or to find a code.",
            listOf(
                Triple("count", "INTEGER", "How many messages (1-20, default 5)"),
                Triple("from", "STRING", "Optional contact name or number to filter by")
            )
        ),
        tool(
            "read_call_log",
            "Reads the recent call history (incoming, outgoing, missed) with names, times and durations.",
            listOf(Triple("count", "INTEGER", "How many calls (1-30, default 10)"))
        ),
        tool(
            "add_contact",
            "Saves a new contact (name and phone number) on the phone.",
            listOf(Triple("name", "STRING", "Contact name"), Triple("number", "STRING", "Phone number")),
            listOf("name", "number")
        ),
        tool(
            "call_control",
            "Answers the ringing call or ends the current call.",
            listOf(Triple("action", "STRING", "answer or end")),
            listOf("action")
        ),
        tool(
            "file_manager",
            "Works with files in the phone's shared storage: list, info, read (text, first 20 KB), write, append, mkdir, copy, move, delete, search. Paths are relative to shared storage, e.g. Download/notes.txt. Deleting, overwriting or replacing a file is NEVER done on the first call: it returns requires_confirmation. Ask the user for a clear yes, then call again with confirmed=true.",
            listOf(
                Triple("action", "STRING", "list, info, read, write, append, mkdir, copy, move, delete or search"),
                Triple("path", "STRING", "File or folder path, e.g. Download or Download/a.txt"),
                Triple("dest", "STRING", "Destination for copy/move"),
                Triple("text", "STRING", "Text for write/append"),
                Triple("query", "STRING", "File name to look for when action=search"),
                Triple("confirmed", "BOOLEAN", "True only after the user clearly said yes to this exact action")
            ),
            listOf("action")
        ),
        tool(
            "send_file_to_telegram",
            "Searches for a file in the phone's background storage (Download, Documents, shared storage, MediaStore) WITHOUT needing to unlock the screen and sends it directly as a Telegram document to the owner's linked Telegram chat (or a target @username / chat ID when reachable, falling back honestly to the owner chat if unreachable). Supports delay_seconds (0..120). Always try this FIRST when asked on Telegram for a file from the phone; only call unlock_phone() and inspect app UI if this says not_found_in_background.",
            listOf(
                Triple("query", "STRING", "File name or partial name to locate (e.g. 'FRS.html' or 'OLIVIA--main.zip')"),
                Triple("path", "STRING", "Optional known path relative to shared storage (e.g. 'Download/FRS.html')"),
                Triple("caption", "STRING", "Optional caption for Telegram"),
                Triple("target_chat", "STRING", "Optional target Telegram @username (e.g. '@Shanto1416') or numeric chat ID"),
                Triple("delay_seconds", "INTEGER", "Optional delay in seconds before uploading/sending (0-120)")
            )
        ),
        tool(
            "calendar_event",
            "Lists upcoming calendar events or adds a new one.",
            listOf(
                Triple("action", "STRING", "list or add"),
                Triple("days", "INTEGER", "For list: how many days ahead (default 7)"),
                Triple("title", "STRING", "For add: event title"),
                Triple("start", "STRING", "For add: start time like 2026-10-30T18:00 (local time)"),
                Triple("end", "STRING", "For add: end time, optional (default one hour)"),
                Triple("notes", "STRING", "For add: optional notes")
            )
        ),
        tool(
            "app_usage",
            "Shows which apps the user used the most and for how many minutes.",
            listOf(Triple("hours", "INTEGER", "Look back this many hours (default 24)"))
        ),
        tool(
            "list_installed_apps",
            "Lists installed apps (name and package id). With a query, finds apps whose name or package contains it.",
            listOf(Triple("query", "STRING", "Optional text to search for"))
        )
    )
}
