package com.jarvis.assistant.util

import android.app.ActivityManager
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.os.StatFs
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

/**
 * Scans the phone once (hardware, Android version, installed apps and their versions, root) and keeps
 * the result cached, so the assistant already knows the device instead of asking or searching during a
 * task. Re-scans automatically when an app is installed, updated or removed.
 */
object DeviceProfile {

    private const val TAG = "DeviceProfile"
    private const val CACHE_FILE = "device_profile.txt"
    private const val FINGERPRINT_FILE = "device_profile.fp"
    private const val MAX_CHARS = 2_800

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var summary: String = ""

    @Volatile
    private var appCount: Int = 0

    @Volatile
    private var rescanJob: Job? = null

    @Volatile
    private var started = false

    private val NOTABLE_SYSTEM = setOf(
        "com.android.vending", "com.google.android.gms", "com.android.chrome",
        "com.google.android.googlequicksearchbox", "com.android.settings",
        "com.google.android.apps.maps", "com.google.android.youtube", "com.google.android.apps.photos",
        "com.google.android.inputmethod.latin", "com.google.android.dialer", "com.google.android.contacts",
        "com.google.android.apps.messaging", "com.android.camera", "com.google.android.webview"
    )

    fun init(app: Application) {
        if (started) return
        started = true
        try {
            val f = File(app.filesDir, CACHE_FILE)
            if (f.exists()) summary = f.readText()
        } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("DeviceProfile", e) }
        // Scan only when there is no saved scan or the installed apps / OS build changed.
        if (needsFullScan(app)) scheduleRescan(app, 0L)

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                Log.i(TAG, "Package change: ${intent.action} ${intent.data}")
                scheduleRescan(app, 2_000L)
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }
        try {
            ContextCompat.registerReceiver(app, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
        } catch (e: Exception) {
            Log.w(TAG, "Could not register package receiver: ${e.message}")
        }
    }

    private fun scheduleRescan(app: Application, delayMs: Long) {
        rescanJob?.cancel()
        rescanJob = scope.launch {
            if (delayMs > 0) delay(delayMs)
            rescan(app)
        }
    }

    /** Text added to the system prompt (empty until the first scan finished). */
    fun promptSection(): String =
        if (summary.isBlank()) ""
        else "[DEVICE PROFILE - scanned automatically from this phone; use it to act faster and do not ask the user for these details]:\n$summary\n"

    fun installedAppCount(): Int = appCount

    /** One line of the scan status list shown in Test Mode. */
    data class ScanStep(val name: String, val ok: Boolean, val detail: String, val ms: Long)

    @Volatile
    var lastReport: List<ScanStep> = emptyList()
        private set

    private inline fun runStep(report: MutableList<ScanStep>, name: String, block: () -> String) {
        val t0 = SystemClock.elapsedRealtime()
        try {
            val detail = block()
            report.add(ScanStep(name, true, detail, SystemClock.elapsedRealtime() - t0))
        } catch (e: Exception) {
            report.add(ScanStep(name, false, "${e.javaClass.simpleName}: ${e.message}", SystemClock.elapsedRealtime() - t0))
        }
    }

    /** Runs a full scan and returns what succeeded and what failed. */
    fun scanWithReport(context: Context): List<ScanStep> {
        rescan(context)
        return lastReport
    }

    private fun fingerprint(context: Context): String = try {
        val pkgs = packages(context.packageManager)
        var h = 1125899906842597L
        for (p in pkgs) {
            h = 31 * h + p.packageName.hashCode()
            h = 31 * h + p.lastUpdateTime
        }
        "${pkgs.size}:$h:${Build.VERSION.INCREMENTAL}"
    } catch (_: Exception) {
        ""
    }

    /** True when there is no saved scan, or the installed apps / Android build changed since the last scan. */
    fun needsFullScan(context: Context): Boolean {
        val app = context.applicationContext
        val cache = File(app.filesDir, CACHE_FILE)
        val fp = File(app.filesDir, FINGERPRINT_FILE)
        if (!cache.exists() || !fp.exists()) return true
        return try { fp.readText() != fingerprint(app) } catch (_: Exception) { true }
    }

    fun rescan(context: Context) {
        val report = ArrayList<ScanStep>()
        try {
            val app = context.applicationContext
            val text = build(app, report)
            runStep(report, "Save scan result") {
                summary = text
                File(app.filesDir, CACHE_FILE).writeText(text)
                File(app.filesDir, FINGERPRINT_FILE).writeText(fingerprint(app))
                "${text.length} characters saved"
            }
            Log.i(TAG, "Device profile updated (${text.length} chars, $appCount apps)")
        } catch (e: Exception) {
            report.add(ScanStep("Scan", false, "${e.javaClass.simpleName}: ${e.message}", 0L))
            Log.e(TAG, "Device scan failed: ${e.message}")
        }
        lastReport = report
    }

    private fun packages(pm: PackageManager): List<PackageInfo> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.getInstalledPackages(0)
        }
    }

    private fun gb(bytes: Long): String = String.format(Locale.US, "%.1f GB", bytes / 1_073_741_824.0)

    private fun build(context: Context, report: MutableList<ScanStep>): String {
        val sb = StringBuilder()
        val pm = context.packageManager

        runStep(report, "Phone model") {
            sb.append("Device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(" (").append(Build.DEVICE).append(")\n")
            "${Build.MANUFACTURER} ${Build.MODEL}"
        }
        runStep(report, "Android version") {
            sb.append("Android: ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT)
                .append("), security patch ").append(Build.VERSION.SECURITY_PATCH).append('\n')
            "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"
        }
        runStep(report, "Hardware (CPU, RAM, storage, screen)") {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val mem = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(mem)
            val dm = context.resources.displayMetrics
            val stat = StatFs(Environment.getDataDirectory().path)
            val soc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) "${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}" else Build.HARDWARE
            sb.append("Hardware: ").append(soc).append(", ABI ").append(Build.SUPPORTED_ABIS.joinToString("/"))
                .append(", RAM ").append(gb(mem.totalMem))
                .append(", storage free ").append(gb(stat.availableBytes)).append(" of ").append(gb(stat.totalBytes))
                .append(", screen ").append(dm.widthPixels).append('x').append(dm.heightPixels).append('\n')
            "$soc, RAM ${gb(mem.totalMem)}, free storage ${gb(stat.availableBytes)}"
        }
        runStep(report, "Phone capabilities") {
            val features = listOf(
                "android.hardware.camera.flash" to "flashlight",
                "android.hardware.nfc" to "NFC",
                "android.hardware.fingerprint" to "fingerprint",
                "android.hardware.bluetooth" to "Bluetooth",
                "android.hardware.wifi" to "Wi-Fi",
                "android.hardware.location.gps" to "GPS",
                "android.hardware.telephony" to "telephony",
                "android.hardware.camera" to "camera"
            ).filter { pm.hasSystemFeature(it.first) }.joinToString(", ") { it.second }
            sb.append("Capabilities: ").append(features).append('\n')
            features
        }
        runStep(report, "Root check") {
            val rooted = RootShell.looksRooted()
            sb.append("Root: ").append(if (rooted) "yes (silent control of Wi-Fi/Bluetooth/data/location possible)" else "no").append('\n')
            if (rooted) "su found (rooted)" else "not rooted"
        }

        runStep(report, "Battery") {
            val bm = context.getSystemService(Context.BATTERY_SERVICE) as android.os.BatteryManager
            val level = bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
            val st = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val status = st?.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1) ?: -1
            val charging = status == android.os.BatteryManager.BATTERY_STATUS_CHARGING ||
                status == android.os.BatteryManager.BATTERY_STATUS_FULL
            "$level%" + if (charging) " (charging)" else ""
        }
        runStep(report, "Network") {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            val caps = cm.getNetworkCapabilities(cm.activeNetwork)
            when {
                caps == null -> "offline"
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi connected"
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile data connected"
                else -> "connected"
            }
        }
        runStep(report, "Sensors") {
            val sm = context.getSystemService(Context.SENSOR_SERVICE) as android.hardware.SensorManager
            "${sm.getSensorList(android.hardware.Sensor.TYPE_ALL).size} sensors"
        }
        runStep(report, "Display") {
            val dm = context.getSystemService(Context.DISPLAY_SERVICE) as android.hardware.display.DisplayManager
            val d = dm.getDisplay(android.view.Display.DEFAULT_DISPLAY)
            "${"%.0f".format(Locale.US, d.refreshRate)} Hz, ${context.resources.displayMetrics.densityDpi} dpi"
        }
        runStep(report, "Language and time zone") {
            "${Locale.getDefault().toLanguageTag()}, ${java.util.TimeZone.getDefault().id}"
        }
        runStep(report, "Web engine") {
            val wv = android.webkit.WebView.getCurrentWebViewPackage()
                ?: throw IllegalStateException("no WebView installed")
            "${wv.packageName} ${wv.versionName}"
        }

        var all: List<PackageInfo> = emptyList()
        runStep(report, "Read installed apps") {
            all = packages(pm)
            appCount = all.size
            if (all.isEmpty()) throw IllegalStateException("no apps visible (package visibility blocked)")
            "${all.size} apps found"
        }

        runStep(report, "App names and versions") {
            val userApps = mutableListOf<String>()
            val notable = mutableListOf<String>()
            var otherSystem = 0
            var failedLabels = 0
            for (p in all) {
                val ai = p.applicationInfo ?: continue
                val isSystem = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                val label = try { pm.getApplicationLabel(ai).toString() } catch (_: Exception) { failedLabels++; p.packageName }
                val version = p.versionName ?: "?"
                when {
                    p.packageName in NOTABLE_SYSTEM -> notable.add("$label [${p.packageName}] v$version")
                    !isSystem -> userApps.add("$label v$version")
                    else -> otherSystem++
                }
            }
            userApps.sortBy { it.lowercase() }
            notable.sortBy { it.lowercase() }
            sb.append("Key system/Google apps: ").append(if (notable.isEmpty()) "none found" else notable.joinToString("; ")).append('\n')
            val hasTermux = all.any { it.packageName == "com.termux" }
            sb.append("Terminal: ").append(if (hasTermux) "Termux installed" else "no terminal app detected").append('\n')
            sb.append("Installed user apps (").append(userApps.size).append("), other system apps: ").append(otherSystem).append('\n')
            for (e in userApps) {
                if (sb.length + e.length + 3 > MAX_CHARS) {
                    sb.append("... (list shortened)\n")
                    break
                }
                sb.append("- ").append(e).append('\n')
            }
            "${userApps.size} user apps, ${notable.size} key apps, $otherSystem system apps" +
                if (failedLabels > 0) ", $failedLabels names unreadable" else ""
        }
        return sb.toString()
    }
}
