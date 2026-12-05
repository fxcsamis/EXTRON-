package com.jarvis.assistant.offline

import android.Manifest
import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.os.SystemClock
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Commands that work with NO LLM and NO internet. Used by the text chat window and by SMS control.
 * handle() returns the reply text, or null when the text is not an offline command.
 */
object OfflineCommands {

    private var ringtone: Ringtone? = null

    val HELP = """
ARKITAK অফলাইন কমান্ড (LLM/ইন্টারনেট লাগে না):
• status — ফোনের সব তথ্য একসাথে
• owner — ARKITAK ওনার ও ডেভেলপার প্রোফাইল
• battery, storage, network, time, device
• torch on / torch off
• volume up / down / max / mute
• ring — ফোন খুঁজতে জোরে বাজবে, ring stop
• open <অ্যাপের নাম>
• chat window — টেক্সট চ্যাট উইন্ডো
• offline 2 ghonta / offline 30 min — ভয়েস ও AI বন্ধ, শুধু লোকাল ও SMS
• offline off
• sleep / sleep 30 min / sleep off — শুধু mic ও avatar বন্ধ, Telegram/ইঞ্জিন চালু থাকবে
• sms on <password> / sms off — চ্যাট উইন্ডো থেকে (password: ইংরেজি অক্ষর+সংখ্যা, কমপক্ষে ৬, যেমন akt705645)
• sms owner <আপনার নম্বর> / sms owner off — শুধু ওই নম্বরের SMS মানবে
SMS দিয়ে: ARK <password> <কমান্ড>   যেমন: ARK akt705645 battery
""".trimIndent()

    fun handle(c: Context, raw: String, activity: Activity? = null, viaSms: Boolean = false): String? {
        val t = normalize(raw)
        if (t.isEmpty()) return null

        if (t == "help" || t == "?" || t.startsWith("help ") || t == "commands" || t == "সাহায্য") return HELP
        // Long sentences are normal chat for the AI, not offline commands.
        if (t.split(" ").size > 5) return null

        // ARKITAK's own Telegram remote-control settings (so "telegram setting kholo" does not open the real Telegram app)
        if (!viaSms && has(t, "telegram") && has(t, "setting", "settings", "connect", "link", "configure", "সেটিং", "সেটআপ", "কানেক্ট", "লিংক")) {
            val r = com.jarvis.assistant.remote.TelegramRemote.handleTool(c, org.json.JSONObject().put("action", "open_settings"))
            return r.optString("message")
        }

        // ARKITAK's own memory commands (so "memory stats" is not mistaken for RAM and "memory dashboard kholo" for an app name)
        if (!viaSms && has(t, "memory dashboard", "dashboard kholo", "memory kholo", "open memory", "মেমরি ড্যাশবোর্ড", "মেমোরি ড্যাশবোর্ড")) {
            return try {
                c.startActivity(Intent(c, com.jarvis.assistant.longmem.MemoryDashboardActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                "Memory Dashboard খুলছি (ফোনের লক চাইবে)।"
            } catch (e: Exception) {
                "Memory Dashboard খোলা গেল না: ${e.message}"
            }
        }
        if (!viaSms && has(t, "memory stats", "memory status", "memory koto", "মেমরি স্ট্যাটাস", "মেমোরি স্ট্যাটাস")) {
            return try {
                val all = com.jarvis.assistant.longmem.LongMemory.all(c)
                val days = com.jarvis.assistant.longmem.LongMemory.historyDays(c)
                val pend = com.jarvis.assistant.longmem.LongMemory.pendingList(c).size
                "ARKITAK memory: ${all.size}টা স্মৃতি, ${days.size} দিনের কথোপকথন (${days.sumOf { it.second }}টা বার্তা), " +
                    "${com.jarvis.assistant.longmem.LongMemory.storageBytes(c) / 1024} KB ব্যবহার" + if (pend > 0) ", $pend টা আপনার অনুমতির অপেক্ষায়।" else "।"
            } catch (e: Exception) {
                "Memory পড়া গেল না: ${e.message}"
            }
        }

        if (!viaSms && has(t, "self review", "improvement report", "kemon korcho", "উন্নতির রিপোর্ট", "সেলফ রিভিউ")) {
            return try { com.jarvis.assistant.selfimprove.SelfImprove.summaryText(c) } catch (e: Exception) { "Review পড়া গেল না: ${e.message}" }
        }
        gamingCmd(c, t, viaSms)?.let { return it }
        sleepCmd(c, t)?.let { return it }
        offlineCmd(c, t)?.let { return it }
        smsCmd(c, t, activity, viaSms)?.let { return it }

        if (has(t, "chat window", "chat kholo", "window kholo", "চ্যাট উইন্ডো")) {
            if (viaSms) return "চ্যাট উইন্ডো SMS থেকে খোলা যায় না।"
            if (activity != null) return "চ্যাট উইন্ডো তো খোলাই আছে।"
            return try {
                ChatWindowActivity.open(c)
                "চ্যাট উইন্ডো খুলেছি।"
            } catch (e: Exception) {
                "চ্যাট উইন্ডো খোলা গেল না: ${e.message}"
            }
        }

        if (has(t, "ring", "find phone", "ফোন খুঁজ", "রিং")) {
            if (has(t, "stop", "off", "bondho", "বন্ধ")) {
                stopRing()
                return "রিং বন্ধ করেছি।"
            }
            return startRing(c)
        }

        if (has(t, "torch", "flash", "flashlight", "টর্চ")) {
            val off = has(t, "off", "nibhao", "bondho", "নিভাও", "বন্ধ")
            return setTorch(c, !off)
        }

        if (has(t, "volume", "ভলিউম")) return volume(c, t)

        val open1 = Regex("^(?:open|kholo|খোলো|ওপেন)\\s+(.+)$").find(t)
        val open2 = Regex("^(.+?)\\s+(?:kholo|খোলো|open koro|ওপেন করো)$").find(t)
        val appQuery = open1?.groupValues?.get(1) ?: open2?.groupValues?.get(1)
        if (appQuery != null) {
            val r = openApp(c, appQuery.trim())
            // no such app: when this is a normal chat (not SMS, not offline mode) let the AI handle the sentence
            if (r.endsWith("পাইনি।") && !viaSms && !OfflineMode.isOffline(c)) return null
            return r
        }

        if (has(t, "status", "phone info", "info", "ফোন তথ্য", "ফোনের তথ্য")) return status(c)
        if (has(t, "battery", "charge", "ব্যাটারি", "চার্জ")) return battery(c)
        if (has(t, "storage", "ram", "memory", "space", "স্টোরেজ", "মেমোরি")) return storage(c)
        if (has(t, "network", "wifi", "internet", "net", "নেট", "ইন্টারনেট", "নেটওয়ার্ক")) return network(c)
        if (has(t, "time", "date", "সময়", "তারিখ", "কয়টা")) return timeNow()
        if (has(t, "device", "model", "android version", "ডিভাইস")) return device()

        if (has(t, "owner", "creator", "developer", "about", "shanto", "sami", "মালিক", "ওনার", "ডেভেলপার")) {
            return com.jarvis.assistant.security.DeveloperInfo.offlineOwnerCard()
        }

        return null
    }

    // ---------------------------------------------------------------- helpers

    private fun normalize(raw: String): String {
        val sb = StringBuilder()
        for (ch in raw.trim().lowercase(Locale.ROOT)) {
            sb.append(if (ch in '০'..'৯') ('0' + (ch - '০')) else ch)
        }
        return sb.toString().replace(Regex("\\s+"), " ")
    }

    /** ASCII keywords match as whole words; Bangla keywords match as substrings. */
    private fun has(t: String, vararg keys: String): Boolean = keys.any { key ->
        val k = key.trim()
        if (k.all { it.code < 128 }) {
            Regex("(^|[^a-z0-9])" + Regex.escape(k) + "($|[^a-z0-9])").containsMatchIn(t)
        } else {
            t.contains(k)
        }
    }

    private fun gb(bytes: Long): String = "%.1f GB".format(bytes / 1073741824.0)

    // ---------------------------------------------------------------- gaming / monitor / cooling offline shortcuts

    private fun gamingCmd(c: Context, t: String, viaSms: Boolean): String? {
        return try {
            when {
                !viaSms && (t == "gaming hub" || t == "gaming hub kholo" || t == "open gaming hub") -> {
                    c.startActivity(Intent(c, com.jarvis.assistant.gaming.ui.GamingHubActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    "Gaming & Performance Monitor Hub খুলছি।"
                }
                !viaSms && (t == "overlay design" || t == "overlay customize" || t == "overly degain change") -> {
                    c.startActivity(Intent(c, com.jarvis.assistant.gaming.ui.OverlayConfigActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    "Floating Overlay Customizer খুলছি।"
                }
                t == "fps monitor" || t == "fps monitoring" -> {
                    com.jarvis.assistant.gaming.GamingModeEngine.getInstance(c)
                        .startMonitor(setOf(com.jarvis.assistant.gaming.data.MetricModuleId.FPS))
                }
                t == "full monitor" || t == "full system monitor" || t == "monitor on" -> {
                    com.jarvis.assistant.gaming.GamingModeEngine.getInstance(c).startMonitor(emptySet())
                }
                t == "monitor off" || t == "monitor stop" -> {
                    com.jarvis.assistant.gaming.GamingModeEngine.getInstance(c).stopMonitor()
                }
                t == "game lock" || t == "game locked" || t == "game locked kora dao" -> {
                    com.jarvis.assistant.gaming.overlay.GameGestureLockManager.getInstance(c).enableLock().second
                }
                t == "unlock game" || t == "game unlock" -> {
                    com.jarvis.assistant.gaming.overlay.GameGestureLockManager.getInstance(c).disableLock()
                }
                t == "gaming mode" || t == "gaming mode on" -> kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) {
                    com.jarvis.assistant.gaming.GamingModeEngine.getInstance(c)
                        .switchMode(com.jarvis.assistant.gaming.data.GamingRunMode.GAMING).messageBn
                }
                t == "balanced mode" || t == "balanced mode on" -> kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) {
                    com.jarvis.assistant.gaming.GamingModeEngine.getInstance(c)
                        .switchMode(com.jarvis.assistant.gaming.data.GamingRunMode.BALANCED).messageBn
                }
                t == "gaming off" || t == "gaming mode off" -> kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) {
                    com.jarvis.assistant.gaming.GamingModeEngine.getInstance(c).deactivateAll().messageBn
                }
                t == "cooling mode" || t == "smart cooling" -> kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) {
                    com.jarvis.assistant.gaming.thermal.SmartCoolingEngine.runSmartCoolingPass(c).adviceBn
                }
                t == "unfreeze all" -> kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) {
                    com.jarvis.assistant.gaming.freeze.AppFreezeManager.getInstance(c).emergencyUnfreezeAll().message
                }
                else -> null
            }
        } catch (e: Exception) {
            "Gaming কমান্ড চালানো যায়নি: ${e.message}"
        }
    }

    // ---------------------------------------------------------------- offline mode / sms settings

    private fun sleepCmd(c: Context, t: String): String? {
        val isSleepQuery = t == "sleep" || t.startsWith("sleep ") || t.contains("sleep mode") || t.contains("স্লিপ")
        if (!isSleepQuery) return null
        if (has(t, "status", "স্ট্যাটাস")) {
            return if (SleepMode.isSleeping(c)) {
                "Sleep mode চালু (${SleepMode.untilText(c)} পর্যন্ত) — mic ও avatar বন্ধ; Telegram ও ইঞ্জিন সচল।"
            } else {
                "Sleep mode এখন বন্ধ।"
            }
        }
        if (has(t, "off", "stop", "end", "cancel", "wake", "bondho", "শেষ", "বন্ধ", "জাগাও")) {
            if (!SleepMode.isSleeping(c)) return "Sleep mode এখন চালু নেই।"
            SleepMode.wake(c, startVoice = true)
            return "Sleep mode শেষ — ARKITAK জেগে উঠেছে।"
        }
        val m = Regex("(\\d+)\\s*(ঘণ্টা|ঘন্টা|ghonta|ghanta|hours?|hrs?|h|মিনিট|minutes?|mins?|m)").find(t)
        if (m != null) {
            val n = m.groupValues[1].toLongOrNull() ?: return "সংখ্যাটা বুঝিনি।"
            val unit = m.groupValues[2]
            val isHour = unit.startsWith("h") || unit.startsWith("g") || unit.startsWith("ঘ")
            val minutes = (if (isHour) n * 60 else n).coerceIn(1L, 7L * 24 * 60)
            SleepMode.enter(c, minutes * 60_000L)
            return "Sleep mode চালু — ${SleepMode.untilText(c)} পর্যন্ত ($minutes মিনিট)। শুধু mic ও avatar বন্ধ; Telegram ও সব মূল ইঞ্জিন চালু আছে। জাগাতে: sleep off"
        }
        val rest = t.removePrefix("sleep").trim()
        if (rest.isEmpty() || rest in setOf("on", "mode", "mode on", "start", "চালু", "অন", "মোড") || t.contains("sleep mode") || t.contains("স্লিপ")) {
            SleepMode.enter(c, 0L)
            return "Sleep mode চালু — শুধু mic, avatar ও ভারী ব্যাকগ্রাউন্ড লোড বন্ধ; Telegram ও সব মূল ইঞ্জিন চালু আছে। জাগাতে: sleep off"
        }
        return null
    }

    private fun offlineCmd(c: Context, t: String): String? {
        if (!(t.contains("offline") || t.contains("অফলাইন"))) return null
        if (has(t, "off", "stop", "end", "cancel", "bondho", "শেষ", "বন্ধ")) {
            if (!OfflineMode.isOffline(c)) return "Offline mode এখন চালু নেই।"
            OfflineMode.end(c)
            return "Offline mode শেষ। ভয়েস আবার চালু হচ্ছে।"
        }
        val m = Regex("(\\d+)\\s*(ঘণ্টা|ঘন্টা|ghonta|ghanta|hours?|hrs?|h|মিনিট|minutes?|mins?|m)").find(t)
            ?: return "কতক্ষণের জন্য? যেমন: offline 2 ghonta অথবা offline 30 min"
        val n = m.groupValues[1].toLongOrNull() ?: return "সংখ্যাটা বুঝিনি।"
        val unit = m.groupValues[2]
        val isHour = unit.startsWith("h") || unit.startsWith("g") || unit.startsWith("ঘ")
        val minutes = (if (isHour) n * 60 else n).coerceIn(1L, 7L * 24 * 60)
        OfflineMode.start(c, minutes * 60_000L)
        OfflineMode.stopVoice(c)
        return "Offline mode চালু — ${OfflineMode.untilText(c)} পর্যন্ত ($minutes মিনিট)। এই সময় ভয়েস বন্ধ; চ্যাট উইন্ডো ও SMS চলবে। বন্ধ করতে: offline off"
    }

    private fun smsCmd(c: Context, t: String, activity: Activity?, viaSms: Boolean): String? {
        val own = Regex("^sms\\s+owner\\s*(\\S*)$").find(t)
        if (own != null) {
            if (viaSms) return "SMS সেটিং SMS দিয়ে বদলানো যায় না। চ্যাট উইন্ডো ব্যবহার করুন।"
            val num = own.groupValues[1]
            if (num.isEmpty()) {
                val cur = OfflineMode.ownerNumber(c)
                return if (cur.isBlank()) "কোনো owner নম্বর সেট নেই (যেকোনো নম্বর password দিয়ে চেষ্টা করতে পারে)। সেট করতে: sms owner +8801XXXXXXXXX" else "Owner নম্বর: $cur। বন্ধ করতে: sms owner off"
            }
            if (num == "off") {
                OfflineMode.setOwnerNumber(c, null)
                return "Owner নম্বর সরিয়েছি: এখন যেকোনো নম্বর থেকে (সঠিক password দিলে) কমান্ড চলবে।"
            }
            if (num.count { it.isDigit() } < 8) return "পুরো নম্বর দিন। যেমন: sms owner +8801712345678"
            OfflineMode.setOwnerNumber(c, num)
            return "Owner নম্বর সেট: $num। এখন শুধু এই নম্বরের SMS কমান্ড মানা হবে।"
        }
        val m = Regex("^sms\\s+(on|off|pin)\\s*(\\S*)$").find(t) ?: return null
        if (viaSms) return "SMS সেটিং SMS দিয়ে বদলানো যায় না। চ্যাট উইন্ডো ব্যবহার করুন।"
        if (m.groupValues[1] == "off") {
            OfflineMode.setSmsEnabled(c, false)
            return "SMS কমান্ড বন্ধ করেছি।"
        }
        val pin = m.groupValues[2]
        if (!OfflineMode.isValidPassword(pin)) return "Password দিন: ইংরেজি অক্ষর ও সংখ্যা, কমপক্ষে ৬টা (স্পেস বা চিহ্ন ছাড়া)। যেমন: sms on akt705645"
        OfflineMode.setPin(c, pin)
        OfflineMode.setSmsEnabled(c, true)
        val need = listOf(Manifest.permission.RECEIVE_SMS, Manifest.permission.SEND_SMS)
            .filter { c.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (need.isNotEmpty()) {
            return if (activity != null) {
                activity.requestPermissions(need.toTypedArray(), 77)
                "Password সেভ হয়েছে। SMS অনুমতি চাইছি — Allow করুন। তারপর SMS পাঠান: ARK $pin status"
            } else {
                "Password সেভ হয়েছে, কিন্তু SMS অনুমতি লাগবে। চ্যাট উইন্ডো থেকে আবার 'sms on $pin' লিখুন।"
            }
        }
        return "SMS কমান্ড চালু। অন্য ফোন থেকে পাঠান: ARK $pin status"
    }

    // ---------------------------------------------------------------- actions

    private fun setTorch(c: Context, on: Boolean): String = try {
        val cm = c.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val id = cm.cameraIdList.firstOrNull {
            cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        }
        if (id == null) {
            "এই ফোনে ফ্ল্যাশ পাওয়া যায়নি।"
        } else {
            cm.setTorchMode(id, on)
            if (on) "টর্চ চালু করেছি।" else "টর্চ বন্ধ করেছি।"
        }
    } catch (e: Exception) {
        "টর্চ চালানো গেল না: ${e.message}"
    }

    private fun volume(c: Context, t: String): String {
        return try {
        val am = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        when {
            has(t, "max", "full", "সর্বোচ্চ") -> am.setStreamVolume(AudioManager.STREAM_MUSIC, max, 0)
            has(t, "mute", "zero", "মিউট") -> am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
            has(t, "up", "barao", "বাড়াও") -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, 0)
            has(t, "down", "komao", "কমাও") -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, 0)
            else -> return "volume up / down / max / mute লিখুন।"
        }
        "ভলিউম এখন ${am.getStreamVolume(AudioManager.STREAM_MUSIC)}/$max।"
    } catch (e: Exception) {
        "ভলিউম বদলানো গেল না: ${e.message}"
    }
    }

    private fun startRing(c: Context): String = try {
        stopRing()
        val am = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.setStreamVolume(AudioManager.STREAM_ALARM, am.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0)
        val r = RingtoneManager.getRingtone(
            c.applicationContext, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
        )
        r.audioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        r.play()
        ringtone = r
        Handler(Looper.getMainLooper()).postDelayed({ stopRing() }, 30_000L)
        "ফোন ৩০ সেকেন্ড জোরে বাজবে। থামাতে: ring stop"
    } catch (e: Exception) {
        "রিং বাজানো গেল না: ${e.message}"
    }

    private fun stopRing() {
        try {
            ringtone?.stop()
        } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("OfflineCommands", e) }
        ringtone = null
    }

    private fun openApp(c: Context, query: String): String {
        return try {
            val pm = c.packageManager
            val q = query.lowercase(Locale.ROOT)
            val apps = pm.getInstalledApplications(0).filter { pm.getLaunchIntentForPackage(it.packageName) != null }
            val label = { a: android.content.pm.ApplicationInfo -> pm.getApplicationLabel(a).toString().lowercase(Locale.ROOT) }
            val app = apps.firstOrNull { label(it) == q } ?: apps.firstOrNull { label(it).contains(q) }
            if (app == null) {
                "'$query' নামে কোনো অ্যাপ পাইনি।"
            } else {
                val i = pm.getLaunchIntentForPackage(app.packageName)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    ?: return "'$query' খোলা গেল না।"
                c.startActivity(i)
                "${pm.getApplicationLabel(app)} খুলছি।"
            }
        } catch (e: Exception) {
            "অ্যাপ খোলা গেল না: ${e.message}"
        }
    }

    // ---------------------------------------------------------------- info

    private fun battery(c: Context): String {
        val i = c.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?: return "ব্যাটারির তথ্য পাওয়া গেল না।"
        val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        val pct = if (level >= 0 && scale > 0) level * 100 / scale else -1
        val temp = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1) / 10.0
        val plugged = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        val how = when {
            plugged and BatteryManager.BATTERY_PLUGGED_USB != 0 -> "USB-তে চার্জ হচ্ছে"
            plugged and BatteryManager.BATTERY_PLUGGED_AC != 0 -> "চার্জারে লাগানো"
            plugged and BatteryManager.BATTERY_PLUGGED_WIRELESS != 0 -> "ওয়্যারলেস চার্জ হচ্ছে"
            else -> "চার্জ হচ্ছে না"
        }
        return "ব্যাটারি: $pct% ($how), তাপমাত্রা ${"%.1f".format(temp)}°C"
    }

    private fun storage(c: Context): String {
        val st = StatFs(Environment.getDataDirectory().path)
        val mi = ActivityManager.MemoryInfo()
        (c.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(mi)
        return "স্টোরেজ: ${gb(st.availableBytes)} ফাঁকা / ${gb(st.totalBytes)}। RAM: ${gb(mi.availMem)} ফাঁকা / ${gb(mi.totalMem)}।"
    }

    private fun network(c: Context): String {
        val cm = c.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return "ইন্টারনেট নেই (কোনো নেটওয়ার্ক সংযুক্ত না)।"
        val type = when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "মোবাইল ডেটা"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            else -> "অন্য নেটওয়ার্ক"
        }
        val ok = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        return "নেটওয়ার্ক: $type" + if (ok) " (ইন্টারনেট চলছে)" else " (সংযুক্ত, কিন্তু ইন্টারনেট যাচাই হয়নি)"
    }

    private fun timeNow(): String =
        "এখন: " + SimpleDateFormat("EEE, dd MMM yyyy, hh:mm a", Locale.getDefault()).format(Date())

    private fun device(): String {
        val up = SystemClock.elapsedRealtime() / 60_000L
        return "ডিভাইস: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), চালু আছে ${up / 60} ঘণ্টা ${up % 60} মিনিট।"
    }

    private fun status(c: Context): String {
        val lines = mutableListOf(battery(c), storage(c), network(c), timeNow(), device())
        lines += if (SleepMode.isSleeping(c)) "Sleep mode: চালু (${SleepMode.untilText(c)} — mic/avatar বন্ধ, Telegram চালু)" else "Sleep mode: বন্ধ"
        lines += if (OfflineMode.isOffline(c)) "Offline mode: চালু (${OfflineMode.untilText(c)} পর্যন্ত)" else "Offline mode: বন্ধ"
        lines += if (OfflineMode.smsEnabled(c)) "SMS কমান্ড: চালু" else "SMS কমান্ড: বন্ধ"
        return lines.joinToString("\n")
    }
}
