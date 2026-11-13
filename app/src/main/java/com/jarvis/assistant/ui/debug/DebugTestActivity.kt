package com.jarvis.assistant.ui.debug

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService
import com.jarvis.assistant.background.JarvisConversationService
import com.jarvis.assistant.util.DebugLog
import com.jarvis.assistant.util.DeviceLocation
import com.jarvis.assistant.util.DeviceProfile
import com.jarvis.assistant.util.LearnedTasks
import com.jarvis.assistant.util.LocationWeatherHelper
import com.jarvis.assistant.util.PermissionHelper
import com.jarvis.assistant.util.RootShell
import com.jarvis.assistant.util.ThemeManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Test Mode: runs real checks of every feature and real prompts through ARKITAK, and shows how long each
 * took, how many steps failed and what the error was, so the results can be copied and shared.
 */
class DebugTestActivity : AppCompatActivity() {

    private lateinit var output: TextView
    private lateinit var scroll: ScrollView
    private lateinit var btnSelf: Button
    private lateinit var btnPrompts: Button
    private val report = StringBuilder()
    private var running = false
    private var passed = 0
    private var failed = 0

    /** Complex prompts, one per feature. They really act on the phone. */
    private val promptTests = listOf(
        "Location" to "Where am I right now? Tell me my exact current location and do not open any map.",
        "Weather" to "What is the weather like at my location right now?",
        "Device knowledge" to "Which phone model and Android version do I have, and is Chrome installed on it? Answer from what you already know.",
        "Control panel" to "Turn on Wi-Fi and tell me when it is done.",
        "Screen task" to "Open Chrome, then come back to the home screen and tell me what you did.",
        "Multi-step" to "Open Chrome, search for GitHub, open the first result, tell me what you see on the screen, then go back to the home screen."
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeManager.applyTheme(this)
        super.onCreate(savedInstanceState)

        val pad = dp(14)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0B0F1A"))
            setPadding(pad, pad + dp(24), pad, pad)
        }
        root.addView(TextView(this).apply {
            text = "ARKITAK Test Mode"
            setTextColor(Color.WHITE); textSize = 20f; setTypeface(typeface, Typeface.BOLD)
        })
        root.addView(TextView(this).apply {
            text = "Self-tests check permissions, GPS, weather, root, device scan and internet. Prompt tests send real prompts to ARKITAK (it must be running) and really act on your phone."
            setTextColor(Color.parseColor("#9CA3AF")); textSize = 12f; setPadding(0, dp(6), 0, dp(10))
        })

        btnSelf = button("Run self-tests") { runSelfTests() }
        btnPrompts = button("Run prompt tests (live)") { runPromptTests() }
        val copy = button("Copy report") {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("ARKITAK test report", report.toString()))
            com.jarvis.assistant.ui.popup.HudPopup.toast(this, "Report copied")
        }
        val scanBtn = button("Phone scan (show status)") { runPhoneScan() }
        val assistantBtn = button("Set ARKITAK as default assistant") {
            try {
                startActivity(android.content.Intent(android.provider.Settings.ACTION_VOICE_INPUT_SETTINGS))
            } catch (e: Exception) {
                com.jarvis.assistant.ui.popup.HudPopup.toast(this, "Open Settings > Apps > Default apps > Digital assistant app", long = true)
            }
        }
        val batteryBtn = button("Allow background running (battery)") {
            try {
                startActivity(com.jarvis.assistant.background.KeepAlive.batteryOptimizationIntent(this))
            } catch (e: Exception) {
                com.jarvis.assistant.ui.popup.HudPopup.toast(this, "Open Settings > Battery > ARKITAK > Unrestricted", long = true)
            }
        }
        val close = button("Close") { finish() }
        for (b in listOf(btnSelf, btnPrompts, scanBtn, assistantBtn, batteryBtn, copy, close)) root.addView(b)

        output = TextView(this).apply {
            setTextColor(Color.parseColor("#E5E7EB")); textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(0, dp(10), 0, dp(40))
        }
        scroll = ScrollView(this).apply { addView(output) }
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
    }

    private fun button(label: String, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        isAllCaps = false
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    private fun append(line: String) {
        report.append(line).append('\n')
        output.text = report.toString()
        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    private fun setBusy(busy: Boolean) {
        running = busy
        btnSelf.isEnabled = !busy
        btnPrompts.isEnabled = !busy
    }

    private fun header(title: String) {
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        append("\n=== $title  ($time) ===")
    }

    // ------------------------------------------------------------------ self tests

    private fun runSelfTests() {
        if (running) return
        setBusy(true)
        passed = 0; failed = 0
        lifecycleScope.launch {
            header("SELF TESTS")
            val app = applicationContext

            test("Core permissions (mic, location, notifications)") {
                val mic = PermissionHelper.hasRecordAudioPermission(app)
                val loc = PermissionHelper.hasLocationPermission(app)
                val notif = PermissionHelper.hasNotificationPermission(app)
                (mic && loc && notif) to "mic=$mic location=$loc notifications=$notif"
            }
            test("Accessibility service") {
                val on = PermissionHelper.isAccessibilityServiceEnabled(app)
                (on && JarvisAccessibilityService.instance != null) to "enabled=$on connected=${JarvisAccessibilityService.instance != null}"
            }
            test("Overlay permission") {
                val on = PermissionHelper.hasOverlayPermission(app)
                on to "overlay=$on"
            }
            test("Gemini API key saved") {
                val set = JarvisApp.instance.preferences.apiKey.isNotBlank()
                set to (if (set) "key is set" else "no API key saved in Settings")
            }
            test("Internet to Google AI") {
                val code = httpCode("https://generativelanguage.googleapis.com/")
                (code > 0) to "HTTP $code"
            }
            test("Location switch (GPS) on") {
                val on = DeviceLocation.isLocationEnabled(app)
                on to "location enabled=$on"
            }
            test("Live GPS fix") {
                val fix = DeviceLocation.getFix(app, preferGps = true, budgetMs = 12_000L, allowStale = false)
                if (fix == null) Pair(false, "no fresh fix within 12 s (indoors, GPS off or permission missing)")
                else Pair(true, "lat=${"%.5f".format(Locale.US, fix.latitude)} lon=${"%.5f".format(Locale.US, fix.longitude)} accuracy=${fix.accuracyMeters ?: -1f} m via ${fix.provider}")
            }
            test("Address lookup") {
                val fix = DeviceLocation.getFix(app, preferGps = false, budgetMs = 8_000L, allowStale = true)
                if (fix == null) Pair(false, "no location to look up")
                else {
                    val place = DeviceLocation.reverseGeocode(app, fix.latitude, fix.longitude, allowOnlineFallback = true)
                    (place != null) to (place?.summary ?: "address lookup failed")
                }
            }
            test("Weather") {
                val w = LocationWeatherHelper.fetchWeather(app)
                (w != null) to (if (w != null) "${w.cityName}: ${w.temperature}" else "weather could not load")
            }
            test("Device scan") {
                DeviceProfile.rescan(app)
                val n = DeviceProfile.installedAppCount()
                (n > 0) to "apps found: $n"
            }
            test("Root") {
                val sees = RootShell.looksRooted()
                if (!sees) true to "not rooted (silent toggles will use quick settings)"
                else {
                    val ok = RootShell.hasRootAccess()
                    ok to (if (ok) "root access works" else "su found but root was denied")
                }
            }
            test("ARKITAK service running") {
                val on = JarvisConversationService.isServiceRunning()
                on to "running=$on"
            }
            test("Battery optimization exempt (keeps ARKITAK alive)") {
                val ok = com.jarvis.assistant.background.KeepAlive.isIgnoringBatteryOptimizations(app)
                ok to (if (ok) "exempt" else "NOT exempt: Android may kill the background listener")
            }
            test("Default assistant") {
                val current = android.provider.Settings.Secure.getString(app.contentResolver, "assistant").orEmpty()
                val ok = current.contains(app.packageName)
                ok to (if (ok) "ARKITAK is the default assistant" else "not set (Settings > Default apps > Digital assistant)")
            }
            test("Wake word listener") {
                val s = JarvisConversationService.wakeStatus()
                (s.contains("listener=running") || s.contains("standby=false")) to s
            }
            test("Learned tasks stored") {
                true to "${LearnedTasks.count(app)} saved"
            }

            append("\nSelf-tests: $passed passed, $failed failed")
            setBusy(false)
        }
    }

    private fun runPhoneScan() {
        if (running) return
        setBusy(true)
        lifecycleScope.launch {
            header("PHONE SCAN")
            append("Scanning the whole phone, please wait...")
            val steps = withContext(Dispatchers.IO) { DeviceProfile.scanWithReport(applicationContext) }
            var ok = 0
            for (s in steps) {
                if (s.ok) ok++
                append("${if (s.ok) "SUCCESS" else "FAILED "}  ${s.name}  (${s.ms} ms)\n        ${s.detail}")
            }
            append("\nScan finished: $ok succeeded, ${steps.size - ok} failed")
            setBusy(false)
        }
    }

    private suspend fun test(name: String, block: suspend () -> Pair<Boolean, String>) {
        val t0 = SystemClock.elapsedRealtime()
        val (ok, detail) = try {
            withContext(Dispatchers.IO) { block() }
        } catch (e: Exception) {
            false to "Exception: ${e.javaClass.simpleName}: ${e.message}"
        }
        val ms = SystemClock.elapsedRealtime() - t0
        if (ok) passed++ else failed++
        append("${if (ok) "PASS" else "FAIL"}  $name  (${ms} ms)\n        $detail")
    }

    private fun httpCode(url: String): Int = try {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 6_000
        c.readTimeout = 6_000
        val code = c.responseCode
        c.disconnect()
        code
    } catch (e: Exception) {
        -1
    }

    // ------------------------------------------------------------------ live prompt tests

    private fun runPromptTests() {
        if (running) return
        if (!JarvisConversationService.isServiceRunning()) {
            com.jarvis.assistant.ui.popup.HudPopup.toast(this, "Start ARKITAK first (tap the mic on Home), then run the prompt tests.", long = true)
            return
        }
        setBusy(true)
        passed = 0; failed = 0
        lifecycleScope.launch {
            header("LIVE PROMPT TESTS")
            val times = mutableListOf<Long>()
            for ((label, prompt) in promptTests) {
                val ms = runPrompt(label, prompt)
                if (ms != null) times.add(ms)
                delay(2_000L)
            }
            append("\nPrompt tests: $passed passed, $failed failed")
            if (times.isNotEmpty()) append("Average completion time: ${times.average().toLong()} ms")
            setBusy(false)
        }
    }

    /** Sends one prompt to ARKITAK and reports timing, tool calls and failures. Returns total ms if it finished. */
    private suspend fun runPrompt(label: String, prompt: String): Long? {
        append("\n--- $label ---\nPrompt: $prompt")
        val start = System.currentTimeMillis()
        JarvisConversationService.sendTextMessage(prompt)

        var finished = false
        while (System.currentTimeMillis() - start < 90_000L) {
            delay(500L)
            val ev = DebugLog.since(start)
            val calls = ev.count { it.kind == "tool_call" }
            val results = ev.count { it.kind == "tool_result" }
            val lastAt = ev.maxOfOrNull { it.atMs } ?: start
            val turnDone = ev.any { it.kind == "turn_complete" }
            if (turnDone && results >= calls && System.currentTimeMillis() - lastAt > 3_000L) {
                finished = true
                break
            }
        }

        val events = DebugLog.since(start)
        val toolFails = events.count { it.kind == "tool_result" && it.ok == false }
        val errors = events.count { it.kind == "error" }
        for (e in events) {
            if (e.kind == "prompt") continue
            val sec = "%.1f".format(Locale.US, (e.atMs - start) / 1000.0)
            val mark = when (e.ok) { true -> "OK  "; false -> "FAIL"; null -> "    " }
            append("  +${sec}s $mark ${e.kind}: ${e.text}")
        }
        val total = System.currentTimeMillis() - start
        val firstReact = events.firstOrNull { it.kind == "tool_call" || it.kind == "turn_complete" }?.let { it.atMs - start }
        val ok = finished && toolFails == 0 && errors == 0
        if (ok) passed++ else failed++
        append(
            "${if (ok) "PASS" else "FAIL"}  $label  total=${total} ms  first reaction=${firstReact ?: -1} ms  " +
                "tool failures=$toolFails  errors=$errors" + if (!finished) "  (timed out after 90 s)" else ""
        )
        return if (finished) total else null
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
}
