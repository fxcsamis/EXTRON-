package com.jarvis.assistant.ui.setup

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import androidx.lifecycle.lifecycleScope
import com.airbnb.lottie.LottieAnimationView
import com.airbnb.lottie.LottieComposition
import com.airbnb.lottie.LottieCompositionFactory
import com.airbnb.lottie.LottieDrawable
import com.airbnb.lottie.LottieListener
import com.airbnb.lottie.LottieTask
import com.airbnb.lottie.RenderMode
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.R
import com.jarvis.assistant.background.KeepAlive
import androidx.core.graphics.ColorUtils
import com.jarvis.assistant.util.ErrorLog
import com.jarvis.assistant.util.DeviceLocation
import com.jarvis.assistant.util.DeviceProfile
import com.jarvis.assistant.util.Immersive
import com.jarvis.assistant.util.LocationSettingsPrompt
import com.jarvis.assistant.util.PermissionHelper
import com.jarvis.assistant.util.PhoneAccess
import com.jarvis.assistant.automation.accessibility.AutoAllow
import com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService
import com.jarvis.assistant.terminal.TermuxBridge
import com.jarvis.assistant.terminal.TerminalSetup
import kotlinx.coroutines.Job
import org.json.JSONObject
import com.jarvis.assistant.util.ThemeManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/**
 * Opens with the app. Native full-screen UI in the app's own theme:
 *  - Lottie scanning animation in the middle,
 *  - the name of the item being scanned at the top,
 *  - a glass log underneath (green = success, amber = needs approval, red = failed),
 * followed by the permission wizard (HUD popups, one permission at a time).
 */
class SetupActivity : AppCompatActivity() {

    companion object {
        @Volatile
        var shownThisProcess = false
    }

    private class Item(
        val id: String,
        val title: String,
        val desc: String,
        val check: (Context) -> Boolean,
        val runtime: Array<String> = emptyArray(),
        val special: ((SetupActivity) -> Unit)? = null,
        val autoLabel: String = "ARKITAK"
    ) {
        var permanentlyDenied = false
        var skipped = false
    }

    private val main = Handler(Looper.getMainLooper())
    private var items: List<Item> = emptyList()
    private var waiting: Item? = null
    private var permScreen = false
    private var finishing = false
    private var themeBg = Color.BLACK
    private var themeLight = false
    private val cardViews = ArrayList<Triple<Item, TextView, TextView>>()
    private lateinit var tvPermHint: TextView
    private lateinit var autoBtn: TextView
    private var autoJob: Job? = null
    private var scanJob: Job? = null
    private var refreshJob: Job? = null
    private val stLock = Any()
    @Volatile private var stCache: Map<String, Boolean> = emptyMap()
    @Volatile private var stAt = 0L
    private val lastCheckedOk = ConcurrentHashMap<String, Boolean>()
    private val resumeRefreshRunnable = Runnable { refreshPermissionScreen() }
    private var lottieTask: LottieTask<LottieComposition>? = null
    private var lottieListener: LottieListener<LottieComposition>? = null

    // ui
    private lateinit var rootContainer: FrameLayout
    private lateinit var tvScanTitle: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvTotal: TextView
    private lateinit var barDone: View
    private lateinit var barRest: View
    private lateinit var logBox: LinearLayout
    private lateinit var logScroll: ScrollView
    private lateinit var lottie: LottieAnimationView
    private var fg = Color.WHITE
    private var dim = Color.GRAY
    private var accent = Color.CYAN
    private var okColor = Color.GREEN
    private var warnColor = Color.YELLOW
    private var badColor = Color.RED
    private var mono: Typeface = Typeface.MONOSPACE
    private var orbitron: Typeface = Typeface.DEFAULT_BOLD
    private var rajdhani: Typeface = Typeface.DEFAULT
    @Volatile private var fontsLoaded = false

    private val runtimeLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        val item = waiting
        waiting = null
        if (item != null) {
            val denied = result.filter { !it.value }.keys
            if (denied.isNotEmpty() && denied.any { !shouldShowRequestPermissionRationale(it) }) item.permanentlyDenied = true
        }
        refreshPermissionScreen()
    }

    private val locationSwitchLauncher = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {
        waiting = null
        refreshPermissionScreen()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeManager.applyTheme(this)
        super.onCreate(savedInstanceState)
        shownThisProcess = true
        items = buildItems()
        buildUi()
        Immersive.apply(window)
        startScan()
    }

    override fun onResume() {
        super.onResume()
        Immersive.apply(window)
        if (!permScreen && this::lottie.isInitialized && lottie.composition != null && !lottie.isAnimating) {
            lottie.resumeAnimation()
        }
        // Returned from a system settings page: check what the user just did.
        if (permScreen) {
            waiting = null
            main.removeCallbacks(resumeRefreshRunnable)
            main.postDelayed(resumeRefreshRunnable, 300L)
        }
    }

    override fun onPause() {
        main.removeCallbacks(resumeRefreshRunnable)
        if (!permScreen && this::lottie.isInitialized && lottie.isAnimating) {
            lottie.pauseAnimation()
        }
        super.onPause()
    }

    override fun onDestroy() {
        main.removeCallbacks(resumeRefreshRunnable)
        scanJob?.cancel()
        refreshJob?.cancel()
        autoJob?.cancel()
        try {
            lottieListener?.let { lottieTask?.removeListener(it) }
            lottieListener = null
            lottieTask = null
            if (this::lottie.isInitialized) {
                lottie.cancelAnimation()
            }
        } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("SetupActivity", e) }
        super.onDestroy()
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        // The scan and the wizard must run; back does nothing until the setup is finished.
        if (finishing) super.onBackPressed()
    }

    // ------------------------------------------------------------------ ui

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun loadFontsSync() {
        if (fontsLoaded) return
        val app = applicationContext
        mono = try { ResourcesCompat.getFont(app, R.font.share_tech_mono_regular) } catch (_: Exception) { null } ?: Typeface.MONOSPACE
        orbitron = try { ResourcesCompat.getFont(app, R.font.orbitron_bold) } catch (_: Exception) { null } ?: Typeface.DEFAULT_BOLD
        rajdhani = try { ResourcesCompat.getFont(app, R.font.rajdhani_semibold) } catch (_: Exception) { null } ?: Typeface.DEFAULT
        fontsLoaded = true
    }

    private fun buildUi() {
        val prefs = JarvisApp.instance.preferences
        val bg = ThemeManager.getThemeBgColor(prefs.appTheme, prefs.customThemeColor)
        val light = ThemeManager.isLight(bg)
        themeBg = bg
        themeLight = light
        fg = if (light) 0xFF0F1B2D.toInt() else 0xFFEAF6FF.toInt()
        dim = if (light) 0xFF51647A.toInt() else 0xFF8FB3C9.toInt()
        accent = if (light) 0xFF0A7FA8.toInt() else 0xFF3FD6FF.toInt()
        okColor = if (light) 0xFF0E8F5F.toInt() else 0xFF24FFB0.toInt()
        warnColor = if (light) 0xFFC77700.toInt() else 0xFFFFB020.toInt()
        badColor = if (light) 0xFFD6203A.toInt() else 0xFFFF5C73.toInt()

        rootContainer = FrameLayout(this)
        rootContainer.setBackgroundColor(bg)

        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(44), dp(18), dp(22))
        }

        tvScanTitle = TextView(this).apply {
            text = "SYSTEM SCAN"
            typeface = orbitron
            textSize = 19f
            letterSpacing = 0.22f
            setTextColor(accent)
            gravity = Gravity.CENTER
        }
        column.addView(tvScanTitle)

        tvStatus = TextView(this).apply {
            text = "Preparing..."
            typeface = mono
            textSize = 13f
            setTextColor(fg)
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(8), 0, dp(10))
        }
        column.addView(tvStatus)

        // progress bar
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = GradientDrawable().apply {
                setColor(if (light) 0x22000000 else 0x33FFFFFF)
                cornerRadius = dp(3).toFloat()
            }
        }
        barDone = View(this).apply {
            background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(accent, okColor)).apply {
                cornerRadius = dp(3).toFloat()
            }
        }
        barRest = View(this)
        bar.addView(barDone, LinearLayout.LayoutParams(0, dp(5), 0.001f))
        bar.addView(barRest, LinearLayout.LayoutParams(0, dp(5), 0.999f))
        column.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // lottie in the middle (decoded asynchronously so the first frame commits immediately)
        lottie = LottieAnimationView(this).apply {
            repeatCount = LottieDrawable.INFINITE
            renderMode = RenderMode.HARDWARE
        }
        val lottieHolder = FrameLayout(this)
        lottieHolder.addView(lottie, FrameLayout.LayoutParams(dp(250), dp(250), Gravity.CENTER))
        column.addView(lottieHolder, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        val listener = LottieListener<LottieComposition> { composition ->
            if (!isFinishing && !isDestroyed && !permScreen) {
                lottie.setComposition(composition)
                lottie.playAnimation()
            }
        }
        lottieListener = listener
        lottieTask = LottieCompositionFactory.fromRawRes(applicationContext, R.raw.face_scanning).addListener(listener)

        // glass log
        logBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        logScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(logBox)
        }
        val glass = FrameLayout(this).apply {
            background = glassDrawable(dp(22))
            elevation = dp(6).toFloat()
            clipToOutline = true
            addView(logScroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        column.addView(glass, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.25f))

        tvTotal = TextView(this).apply {
            typeface = orbitron
            textSize = 13f
            letterSpacing = 0.1f
            setTextColor(okColor)
            gravity = Gravity.CENTER
            minHeight = dp(24)
            setPadding(0, dp(10), 0, 0)
        }
        column.addView(tvTotal)

        rootContainer.addView(column, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(rootContainer)
    }

    /** Glass panel tinted from the app theme colour (not white). */
    private fun glassDrawable(radius: Int): GradientDrawable {
        val top = if (themeLight) ColorUtils.blendARGB(themeBg, Color.BLACK, 0.07f) else ColorUtils.blendARGB(themeBg, Color.WHITE, 0.16f)
        val bottom = if (themeLight) ColorUtils.blendARGB(themeBg, Color.BLACK, 0.13f) else ColorUtils.blendARGB(themeBg, Color.WHITE, 0.07f)
        return GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(ColorUtils.setAlphaComponent(top, 0xD8), ColorUtils.setAlphaComponent(bottom, 0xD8))
        ).apply {
            cornerRadius = radius.toFloat()
            setStroke(dp(1), ColorUtils.setAlphaComponent(accent, 0x66))
        }
    }

    private fun setProgress(fraction: Float) {
        val f = fraction.coerceIn(0.001f, 1f)
        (barDone.layoutParams as LinearLayout.LayoutParams).weight = f
        (barRest.layoutParams as LinearLayout.LayoutParams).weight = 1f - f + 0.0001f
        barDone.requestLayout()
        barRest.requestLayout()
    }

    private fun addLog(mark: String, name: String, detail: String, ms: Long?, color: Int, wholeLineColored: Boolean) {
        val sb = SpannableStringBuilder()
        sb.append(mark).append("  ")
        sb.setSpan(ForegroundColorSpan(color), 0, mark.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        val nameStart = sb.length
        sb.append(name)
        sb.setSpan(ForegroundColorSpan(if (wholeLineColored) color else fg), nameStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        if (detail.isNotBlank()) {
            sb.append("  ")
            val dStart = sb.length
            sb.append(detail)
            sb.setSpan(ForegroundColorSpan(if (wholeLineColored) color else dim), dStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        if (ms != null) {
            sb.append("  ")
            val mStart = sb.length
            sb.append("${ms}ms")
            sb.setSpan(ForegroundColorSpan(dim), mStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        val tv = TextView(this).apply {
            text = sb
            typeface = mono
            textSize = 12.5f
            setPadding(0, dp(3), 0, dp(3))
            alpha = 0f
            translationX = dp(18).toFloat()
        }
        logBox.addView(tv)
        tv.animate().alpha(1f).translationX(0f).setDuration(220L).start()
        logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
    }

    // ------------------------------------------------------------------ items

    private fun buildItems(): List<Item> {
        val list = ArrayList<Item>()
        list.add(
            Item("mic", "Microphone", "ARKITAK needs the microphone to hear you. Choose \"While using the app\".",
                { PermissionHelper.hasRecordAudioPermission(it) }, arrayOf(Manifest.permission.RECORD_AUDIO))
        )
        list.add(
            Item("loc", "Location", "Used for \"where am I\" and the weather card. Choose \"While using the app\" and Precise.",
                { PermissionHelper.hasLocationPermission(it) },
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
        )
        list.add(
            Item("locsw", "Device location switch", "Switches the phone's Location (GPS) on, like Google Maps does.",
                { DeviceLocation.isLocationEnabled(it) }, emptyArray(),
                { a -> LocationSettingsPrompt.ensureLocationOn(a, a.locationSwitchLauncher) })
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list.add(
                Item("notif", "Notifications", "Needed for the always-on listening notification.",
                    { PermissionHelper.hasNotificationPermission(it) }, arrayOf(Manifest.permission.POST_NOTIFICATIONS))
            )
        }
        list.add(
            Item("contacts", "Contacts", "To find the person when you say \"call\" or \"message\".",
                { PermissionHelper.hasContactsPermission(it) }, arrayOf(Manifest.permission.READ_CONTACTS))
        )
        list.add(
            Item("phone", "Phone calls", "To place calls for you by voice.",
                { granted(it, Manifest.permission.CALL_PHONE) }, arrayOf(Manifest.permission.CALL_PHONE))
        )
        list.add(
            Item("camera", "Camera", "For the flashlight and camera features.",
                { PermissionHelper.hasCameraPermission(it) }, arrayOf(Manifest.permission.CAMERA))
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            list.add(
                Item("bt", "Nearby devices (Bluetooth)", "To switch Bluetooth and talk to headsets.",
                    { granted(it, Manifest.permission.BLUETOOTH_CONNECT) }, arrayOf(Manifest.permission.BLUETOOTH_CONNECT))
            )
        }
        list.add(
            Item("overlay", "Display over other apps", "Shows the avatar, task steps and learning window on top of other apps. Also lets Android start ARKITAK in the background.",
                { PermissionHelper.hasOverlayPermission(it) }, emptyArray(), { a -> PermissionHelper.requestOverlayPermission(a) })
        )
        list.add(
            Item("a11y", "Accessibility (screen control)", "Lets ARKITAK tap, type and scroll for you. If Shizuku is connected, ARKITAK turns this on automatically.",
                { PermissionHelper.isAccessibilityServiceEnabled(it) }, emptyArray(), { a ->
                    if (com.jarvis.assistant.shizuku.ShizukuManager.hasPermission()) {
                        lifecycleScope.launch {
                            val line = withContext(Dispatchers.IO) {
                                com.jarvis.assistant.shizuku.ShizukuGrant.enableAccessibility(a)
                            }
                            refreshPermissionScreen()
                            if (!line.ok && !PermissionHelper.isAccessibilityServiceEnabled(a)) {
                                PermissionHelper.openAccessibilitySettings(a)
                            }
                        }
                    } else {
                        PermissionHelper.openAccessibilitySettings(a)
                    }
                })
        )
        list.add(
            Item("sys", "Modify system settings", "Needed to change brightness, volume and other phone settings by voice.",
                { PermissionHelper.hasWriteSettingsPermission(it) }, emptyArray(), { a -> PermissionHelper.requestWriteSettings(a) })
        )
        list.add(
            Item("battery", "Run in background (battery)", "Stops Android from killing ARKITAK while you are not using the screen.",
                { KeepAlive.isIgnoringBatteryOptimizations(it) }, emptyArray(),
                { a ->
                    try {
                        a.startActivity(KeepAlive.batteryOptimizationIntent(a))
                    } catch (_: Exception) {
                        PermissionHelper.requestBatteryOptimization(a)
                    }
                })
        )
        list.add(
            Item("assist", "Default assistant", "Choose ARKITAK as the digital assistant so the power button / corner swipe wakes it.",
                { isDefaultAssistant(it) }, emptyArray(),
                { a ->
                    try {
                        a.startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS))
                    } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("SetupActivity", e) }
                })
        )
        // ---- everything else the voice tools use (so one screen covers it all)
        val sms = arrayOf(Manifest.permission.SEND_SMS, Manifest.permission.RECEIVE_SMS, Manifest.permission.READ_SMS)
        list.add(Item("sms", "SMS messages", "To read and send text messages when you ask.", { c -> sms.all { granted(c, it) } }, sms))
        val calls = arrayOf(Manifest.permission.ANSWER_PHONE_CALLS, Manifest.permission.READ_PHONE_STATE, Manifest.permission.READ_CALL_LOG)
        list.add(Item("calls", "Answer calls and call log", "To answer or end calls and read your recent calls.", { c -> calls.all { granted(c, it) } }, calls))
        val writeContacts = arrayOf(Manifest.permission.WRITE_CONTACTS)
        list.add(Item("contactsw", "Save contacts", "To add a new contact when you ask.", { c -> granted(c, Manifest.permission.WRITE_CONTACTS) }, writeContacts))
        val cal = arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
        list.add(Item("calendar", "Calendar", "To read your upcoming events and add new ones.", { c -> cal.all { granted(c, it) } }, cal))
        val media = if (Build.VERSION.SDK_INT >= 33)
            arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.READ_MEDIA_AUDIO)
        else arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        list.add(Item("media", "Photos, videos and music", "So ARKITAK can see your media files.", { c -> media.all { granted(c, it) } }, media))
        list.add(Item("allfiles", "All files access", "To list, read and organise files, and to keep memory on the SD card.", { st("all_files") }, emptyArray(), { a -> a.requestVia("all_files") }))
        list.add(Item("usage", "Usage access", "To tell you which apps you used and for how long.", { st("usage_access") }, emptyArray(), { a -> a.requestVia("usage_access") }))
        list.add(Item("notiflisten", "Notification access", "To read incoming notifications and unread messages.", { st("notification_access") }, emptyArray(), { a -> a.requestVia("notification_access") }))
        list.add(Item("dnd", "Do Not Disturb access", "To switch silent / Do Not Disturb on and off when you ask.", { st("dnd_access") }, emptyArray(), { a -> a.requestVia("dnd_access") }))
        list.add(Item("admin", "Screen lock (device admin)", "To lock the screen when you ask.", { st("device_admin") }, emptyArray(), { a -> a.requestVia("device_admin") }))
        if (Build.VERSION.SDK_INT >= 29) {
            list.add(Item("bgloc", "Location all the time", "So location also works with the screen off. Choose \"Allow all the time\".",
                { c -> granted(c, Manifest.permission.ACCESS_BACKGROUND_LOCATION) }, arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION)))
        }
        if (Build.VERSION.SDK_INT >= 31) {
            list.add(Item("exact", "Exact alarms and reminders", "So alarms and reminders ring on time.", { st("exact_alarm") }, emptyArray(), { a -> a.requestVia("exact_alarm") }))
        }
        // ---- Termux (the terminal): three steps, same ones as the terminal Setup menu
        list.add(Item("termux_app", "Termux installed", "The terminal needs Termux (the F-Droid or GitHub build, not the Play Store one).",
            { TermuxBridge.isInstalled(it) }, emptyArray(),
            { a -> try { a.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://f-droid.org/packages/com.termux/")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("SetupActivity", e) } }))
        list.add(Item("termux_perm", "Termux: run commands", "Lets ARKITAK send commands to Termux.",
            { TermuxBridge.hasPermission(it) }, arrayOf(TermuxBridge.PERM)))
        list.add(Item("termux_link", "Termux: link check", "Runs a real test command. If Termux blocks outside apps, the fix command is copied and Termux opens: paste it and press Enter.",
            { TermuxBridge.verified }, emptyArray(), { a -> a.fixTermuxLink() }, "Termux"))
        list.add(
            Item(
                id = "advanced_access",
                title = "Advanced Access",
                desc = "Optional: Advanced Android System Control through Wireless ADB Pairing and Shizuku.",
                check = { ctx ->
                    com.jarvis.assistant.shizuku.ShizukuCoordinator.refreshState(ctx)
                    com.jarvis.assistant.shizuku.ShizukuCoordinator.snapshot.value.state ==
                        com.jarvis.assistant.shizuku.ShizukuConnectionState.CONNECTED
                },
                runtime = emptyArray(),
                special = { a ->
                    a.startActivity(Intent(a, com.jarvis.assistant.ui.permission.AdvancedAccessActivity::class.java))
                }
            )
        )
        return list
    }

    /** Opens the real Android screen for one of the special accesses (same code the voice tool uses). */
    private fun requestVia(which: String) {
        lifecycleScope.launch {
            PhoneAccess.handle("permission_center", this@SetupActivity, JSONObject().put("action", "request").put("which", which))
        }
    }

    /** Cached read of PhoneAccess.statusMap so the list can check many items cheaply and thread-safely. */
    private fun st(key: String): Boolean {
        synchronized(stLock) {
            val now = SystemClock.elapsedRealtime()
            if (now - stAt > 400L) {
                stCache = try { PhoneAccess.statusMap(applicationContext) } catch (_: Exception) { emptyMap() }
                stAt = now
            }
            return stCache[key] == true
        }
    }

    /** Runs the real Termux round trip and applies the fix for whatever is wrong. */
    private fun fixTermuxLink() {
        lifecycleScope.launch {
            tvPermHint.text = "Testing Termux…"
            val d = TermuxBridge.selfTest(this@SetupActivity)
            when (d.issue) {
                TermuxBridge.Issue.NONE -> tvPermHint.text = "Termux works ✓"
                TermuxBridge.Issue.EXTERNAL_APPS_DISABLED -> {
                    TerminalSetup.copyAndOpenTermux(this@SetupActivity)
                    tvPermHint.text = "Command copied. In Termux: long-press, Paste, press Enter. Then come back here."
                }
                TermuxBridge.Issue.BACKGROUND_BLOCKED -> TerminalSetup.openTermuxOverlaySettings(this@SetupActivity)
                TermuxBridge.Issue.NO_PERMISSION -> runtimeLauncher.launch(arrayOf(TermuxBridge.PERM))
                else -> tvPermHint.text = TermuxBridge.guidance(d.issue).ifBlank { "Termux did not answer." }
            }
            refreshPermissionScreen()
        }
    }

    private fun isOk(item: Item): Boolean = try { item.check(applicationContext) } catch (_: Exception) { false }

    /** AUTO-ALLOW EVERYTHING: silently grants via Shizuku when ready, or uses Accessibility to press Allow. */
    private fun startAuto() {
        if (autoJob?.isActive == true) {
            autoJob?.cancel()
            autoBtn.text = "AUTO-ALLOW EVERYTHING"
            return
        }
        if (com.jarvis.assistant.shizuku.ShizukuManager.hasPermission()) {
            autoJob = lifecycleScope.launch {
                autoBtn.text = "⏳ Granting silently via Shizuku…"
                val rep = withContext(Dispatchers.IO) {
                    com.jarvis.assistant.shizuku.ShizukuGrant.grantAll(this@SetupActivity)
                }
                refreshPermissionScreen()
                autoBtn.text = "AUTO-ALLOW EVERYTHING"
                tvPermHint.text = "Shizuku silent grant complete: ${rep.summary()}"
                tvPermHint.setTextColor(dim)
            }
            return
        }
        val svc = JarvisAccessibilityService.instance
        if (svc == null) {
            PermissionHelper.openAccessibilitySettings(this)
            tvPermHint.text = "Accessibility is off. Android only lets you switch that one on by hand (or connect Shizuku in Advanced Access): turn ARKITAK on, come back here and press AUTO-ALLOW again."
            return
        }
        autoJob = lifecycleScope.launch {
            val termuxThere = TermuxBridge.isInstalled(this@SetupActivity)
            // overlay first: once Android lets ARKITAK show windows over other apps it may also start screens from the background
            val todo = items.filter {
                it.id != "a11y" && it.id != "termux_app" && it.id != "advanced_access" && !it.skipped && !isOk(it) &&
                    !(it.id.startsWith("termux_") && !termuxThere)
            }.sortedBy { if (it.id == "overlay") 0 else if (it.runtime.isNotEmpty()) 1 else 2 }
            var granted = 0
            val failed = ArrayList<String>()
            for ((i, item) in todo.withIndex()) {
                autoBtn.text = "⏳ ${item.title}  (${i + 1}/${todo.size})  — tap to stop"
                onAllow(item)
                val ok = AutoAllow.run(svc, item.autoLabel, 25_000L) { isOk(item) }
                waiting = null
                if (ok) granted++ else failed.add(item.title)
                refreshPermissionScreen()
                if (PermissionHelper.hasOverlayPermission(this@SetupActivity)) {
                    try {
                        startActivity(Intent(this@SetupActivity, SetupActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
                    } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("SetupActivity", e) }
                    delay(400)
                }
            }
            try {
                startActivity(Intent(this@SetupActivity, SetupActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
            } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("SetupActivity", e) }
            autoBtn.text = "AUTO-ALLOW EVERYTHING"
            tvPermHint.text = if (todo.isEmpty()) "Everything that can be allowed is already allowed ✓"
            else "Allowed $granted of ${todo.size}." + if (failed.isEmpty()) "" else " Still needed: ${failed.joinToString(", ")}. " +
                "On Android 13+ an app from an APK can have some of these blocked: App info > menu > Allow restricted settings, then press again."
            tvPermHint.setTextColor(dim)
        }
    }

    private fun granted(context: Context, permission: String) =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    private fun isDefaultAssistant(context: Context): Boolean = try {
        Settings.Secure.getString(context.contentResolver, "assistant").orEmpty().contains(context.packageName)
    } catch (_: Exception) {
        false
    }

    // ------------------------------------------------------------------ scan

    private fun startScan() {
        scanJob?.cancel()
        scanJob = lifecycleScope.launch {
            withContext(Dispatchers.IO) { loadFontsSync() }
            if (!permScreen) {
                tvScanTitle.typeface = orbitron
                tvStatus.typeface = mono
                tvTotal.typeface = orbitron
            }
            tvStatus.text = "Scanning: phone hardware and system"
            val savedErrors = withContext(Dispatchers.IO) { ErrorLog.takeSaved(applicationContext).takeLast(4) }
            for (line in savedErrors) {
                addLog("ERR", "Previous error", line.take(170), null, badColor, true)
            }
            delay(450L)
            val steps = withContext(Dispatchers.IO) { DeviceProfile.scanWithReport(applicationContext) }

            val totalRows = steps.size + items.size
            var shown = 0
            var okCount = 0
            var badCount = 0

            for (s in steps) {
                tvStatus.text = "Scanning: ${s.name}"
                delay(170L)
                if (s.ok) {
                    okCount++
                    addLog("OK", s.name, s.detail, s.ms, okColor, false)
                } else {
                    badCount++
                    addLog("FAIL", s.name, s.detail, s.ms, badColor, true)
                }
                shown++
                setProgress(shown.toFloat() / totalRows)
            }

            for (item in items) {
                tvStatus.text = "Checking permission: ${item.title}"
                delay(130L)
                val ok = withContext(Dispatchers.IO) { isOk(item) }
                lastCheckedOk[item.id] = ok
                if (ok) {
                    okCount++
                    addLog("OK", item.title, "granted", null, okColor, false)
                } else {
                    badCount++
                    addLog("ASK", item.title, "needs your approval", null, warnColor, true)
                }
                shown++
                setProgress(shown.toFloat() / totalRows)
            }

            setProgress(1f)
            tvStatus.text = "Scan complete"
            tvTotal.setTextColor(if (badCount == 0) okColor else warnColor)
            tvTotal.text = "$okCount OK   $badCount NEED ATTENTION"
            delay(1200L)
            showPermissionScreen()
        }
    }

    // ------------------------------------------------------------------ permission screen (native)

    @androidx.annotation.VisibleForTesting
    internal fun showPermissionScreenForTest() {
        showPermissionScreen()
    }

    private fun showPermissionScreen() {
        permScreen = true
        scanJob?.cancel()
        try {
            lottieListener?.let { lottieTask?.removeListener(it) }
            lottieListener = null
            lottieTask = null
            if (this::lottie.isInitialized) {
                lottie.cancelAnimation()
                lottie.clearAnimation()
            }
        } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("SetupActivity", e) }
        if (!fontsLoaded) loadFontsSync()

        cardViews.clear()
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(44), dp(18), dp(18))
        }
        col.addView(TextView(this).apply {
            text = "PERMISSIONS"
            typeface = orbitron
            textSize = 19f
            letterSpacing = 0.22f
            setTextColor(accent)
            gravity = Gravity.CENTER
        })
        tvPermHint = TextView(this).apply {
            typeface = mono
            textSize = 12.5f
            setTextColor(dim)
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(12))
        }
        col.addView(tvPermHint)

        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        for (item in items) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = glassDrawable(dp(16))
                setPadding(dp(14), dp(12), dp(14), dp(12))
            }
            val top = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            top.addView(TextView(this).apply {
                text = item.title.uppercase()
                typeface = orbitron
                textSize = 12f
                letterSpacing = 0.06f
                setTextColor(fg)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            val status = TextView(this).apply {
                typeface = mono
                textSize = 11f
            }
            top.addView(status)
            card.addView(top)
            card.addView(TextView(this).apply {
                text = item.desc
                typeface = rajdhani
                textSize = 13.5f
                setTextColor(dim)
                setPadding(0, dp(6), 0, dp(8))
            })
            val allow = TextView(this).apply {
                text = "ALLOW"
                typeface = orbitron
                textSize = 11f
                letterSpacing = 0.1f
                gravity = Gravity.CENTER
                setTextColor(if (themeLight) Color.WHITE else 0xFF06121B.toInt())
                setPadding(dp(18), dp(9), dp(18), dp(9))
                background = GradientDrawable().apply {
                    setColor(accent)
                    cornerRadius = dp(8).toFloat()
                }
                setOnClickListener { onAllow(item) }
            }
            card.addView(allow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.END
            })
            list.addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            })
            cardViews.add(Triple(item, status, allow))
        }
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(list)
        }
        col.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        autoBtn = TextView(this).apply {
            text = "AUTO-ALLOW EVERYTHING"
            typeface = orbitron
            textSize = 13f
            letterSpacing = 0.12f
            gravity = Gravity.CENTER
            setTextColor(if (themeLight) Color.WHITE else 0xFF06121B.toInt())
            setPadding(dp(20), dp(14), dp(20), dp(14))
            background = GradientDrawable().apply {
                setColor(accent)
                cornerRadius = dp(12).toFloat()
            }
            setOnClickListener { startAuto() }
        }
        col.addView(autoBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })

        val cont = TextView(this).apply {
            text = "CONTINUE"
            typeface = orbitron
            textSize = 13f
            letterSpacing = 0.14f
            gravity = Gravity.CENTER
            setTextColor(if (themeLight) Color.WHITE else 0xFF06121B.toInt())
            setPadding(dp(20), dp(14), dp(20), dp(14))
            background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(accent, okColor)).apply {
                cornerRadius = dp(12).toFloat()
            }
            setOnClickListener {
                finishing = true
                finish()
            }
        }
        col.addView(cont, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })

        // Render cached scan statuses on the initial frame with zero blocking Binder/PackageManager IPC,
        // then swap only the child inside rootContainer (avoids a second setContentView / WMS sync stall).
        applyPermissionStates(lastCheckedOk)
        rootContainer.removeAllViews()
        rootContainer.addView(col, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        refreshPermissionScreen()
    }

    private fun refreshPermissionScreen() {
        if (!permScreen) return
        refreshJob?.cancel()
        refreshJob = lifecycleScope.launch {
            val snapshot = withContext(Dispatchers.IO) {
                synchronized(stLock) { stAt = 0L }
                val out = HashMap<String, Boolean>(items.size)
                for (item in items) {
                    val ok = try { item.check(applicationContext) } catch (e: Exception) {
                        ErrorLog.record(applicationContext, "Permission check ${item.id}", "${e.javaClass.simpleName}: ${e.message}")
                        false
                    }
                    out[item.id] = ok
                    lastCheckedOk[item.id] = ok
                }
                out
            }
            if (!permScreen || isFinishing || isDestroyed) return@launch
            applyPermissionStates(snapshot)
        }
    }

    private fun applyPermissionStates(results: Map<String, Boolean>) {
        var granted = 0
        for ((item, status, button) in cardViews) {
            val ok = results[item.id] == true
            if (ok) granted++
            if (item.id == "advanced_access") {
                val st = com.jarvis.assistant.shizuku.ShizukuCoordinator.snapshot.value.state
                status.text = st.label.uppercase()
                status.setTextColor(
                    when (st) {
                        com.jarvis.assistant.shizuku.ShizukuConnectionState.CONNECTED -> okColor
                        com.jarvis.assistant.shizuku.ShizukuConnectionState.ERROR,
                        com.jarvis.assistant.shizuku.ShizukuConnectionState.CONNECTION_LOST -> badColor
                        else -> warnColor
                    }
                )
                button.visibility = View.VISIBLE
                button.text = when (st) {
                    com.jarvis.assistant.shizuku.ShizukuConnectionState.CONNECTED -> "MANAGE"
                    com.jarvis.assistant.shizuku.ShizukuConnectionState.PAIRED -> "OPEN"
                    else -> "SETUP"
                }
            } else {
                status.text = if (ok) "GRANTED" else "NEEDED"
                status.setTextColor(if (ok) okColor else warnColor)
                button.visibility = if (ok) View.GONE else View.VISIBLE
                button.text = if (item.permanentlyDenied) "OPEN SETTINGS" else "ALLOW"
            }
        }
        tvPermHint.text = "$granted of ${items.size} granted. Tap ALLOW on an item, or press AUTO-ALLOW EVERYTHING."
    }

    private fun onAllow(item: Item) {
        try {
            waiting = item
            if (item.runtime.isNotEmpty()) {
                if (item.permanentlyDenied) {
                    item.permanentlyDenied = false
                    PermissionHelper.openAppSettings(this)
                } else {
                    runtimeLauncher.launch(item.runtime)
                }
            } else {
                item.special?.invoke(this)
                // Settings pages return through onResume; the location switch dialog through its launcher.
            }
        } catch (e: Exception) {
            ErrorLog.record(this, "Allow ${item.id}", "${e.javaClass.simpleName}: ${e.message}")
            tvPermHint.text = "Error: ${e.javaClass.simpleName}: ${e.message}"
            tvPermHint.setTextColor(badColor)
        }
    }
}
