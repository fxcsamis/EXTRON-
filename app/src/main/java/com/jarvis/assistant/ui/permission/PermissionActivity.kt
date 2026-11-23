package com.jarvis.assistant.ui.permission

import android.Manifest
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import android.widget.LinearLayout
import android.widget.Toast
import android.view.Gravity
import android.view.ViewGroup
import android.graphics.Typeface
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.jarvis.assistant.automation.accessibility.PermissionAutoGrant
import com.jarvis.assistant.util.PhoneAccess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.jarvis.assistant.shizuku.ShizukuGrant
import com.jarvis.assistant.shizuku.ShizukuManager
import org.json.JSONObject
import androidx.core.widget.NestedScrollView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.jarvis.assistant.databinding.ActivityPermissionBinding
import com.jarvis.assistant.util.PermissionHelper
import com.jarvis.assistant.util.ThemeManager

class PermissionActivity : AppCompatActivity() {

    companion object {
        /** Set when the screen is opened automatically at app start because permissions are missing. */
        const val EXTRA_GATE = "permission_gate"
    }

    private lateinit var binding: ActivityPermissionBinding
    private var gateMode = false
    private var autoRequested = false

    private val micLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { updatePermissionStates() }

    private val locationLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { updatePermissionStates() }

    private val notificationLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { updatePermissionStates() }

    private val allPermissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result -> onPermissionResult(result) }
    private val contactsLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { updatePermissionStates() }
    private val callLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { updatePermissionStates() }
    private val cameraLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { updatePermissionStates() }
    private val bluetoothLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { updatePermissionStates() }
    private val extraStatus = mutableMapOf<String, TextView>()
    private val extraButtons = mutableMapOf<String, Button>()

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeManager.applyTheme(this)
        super.onCreate(savedInstanceState)
        binding = ActivityPermissionBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ThemeManager.applyDynamicBackground(binding.root)

        gateMode = intent.getBooleanExtra(EXTRA_GATE, false)
        if (gateMode) {
            com.jarvis.assistant.ui.popup.HudPopup.toast(this, "In the permission pop-up choose \"While using the app\" for Microphone and Location.", long = true)
        }

        binding.btnBack.setOnClickListener {
            finish()
        }
        addExtraPermissionCards()
        addAutoAllowButton()

        binding.btnGrantMic.setOnClickListener {
            if (!PermissionHelper.hasRecordAudioPermission(this)) {
                micLauncher.launch(Manifest.permission.RECORD_AUDIO)
            } else PermissionHelper.openAppSettings(this)
        }

        binding.btnGrantLocation.setOnClickListener {
            if (!PermissionHelper.hasLocationPermission(this)) {
                locationLauncher.launch(
                    arrayOf(
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION
                    )
                )
            } else PermissionHelper.openAppSettings(this)
        }

        binding.btnGrantNotification.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                if (!PermissionHelper.hasNotificationPermission(this)) {
                    notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else PermissionHelper.openAppSettings(this)
            } else {
                updatePermissionStates()
            }
        }

        binding.btnGrantOverlay.setOnClickListener {
            if (!PermissionHelper.hasOverlayPermission(this)) {
                PermissionHelper.requestOverlayPermission(this)
            } else PermissionHelper.requestOverlayPermission(this)
        }

        binding.btnGrantAccessibility.setOnClickListener {
            if (ShizukuManager.hasPermission()) {
                lifecycleScope.launch {
                    val line = withContext(Dispatchers.IO) { ShizukuGrant.enableAccessibility(this@PermissionActivity) }
                    updatePermissionStates()
                    if (!line.ok && !PermissionHelper.isAccessibilityServiceEnabled(this@PermissionActivity)) {
                        PermissionHelper.openAccessibilitySettings(this@PermissionActivity)
                    } else {
                        Toast.makeText(this@PermissionActivity, "Accessibility enabled via Shizuku.", Toast.LENGTH_SHORT).show()
                    }
                }
            } else {
                PermissionHelper.openAccessibilitySettings(this)
            }
        }

        binding.btnGrantAll.setOnClickListener {
            requestAllMissingPermissions()
        }

        binding.btnOpenSettings.setOnClickListener {
            PermissionHelper.openAppSettings(this)
        }
    }

    override fun onPause() {
        super.onPause()
        ShizukuManager.onChange = null
    }

    /** Shizuku card / button: set it up step by step, or (when active) let ARKITAK grant itself everything. */
    private fun shizukuTap() {
        if (ShizukuManager.state(this) == ShizukuManager.State.READY) {
            Toast.makeText(this, "Shizuku: granting everything…", Toast.LENGTH_SHORT).show()
            lifecycleScope.launch {
                val rep = withContext(Dispatchers.IO) { ShizukuGrant.grantAll(this@PermissionActivity) }
                Toast.makeText(this@PermissionActivity, rep.summary().take(300), Toast.LENGTH_LONG).show()
                updatePermissionStates()
            }
        } else {
            val st = ShizukuManager.request(this)
            Toast.makeText(this, ShizukuManager.howTo(st).take(300), Toast.LENGTH_LONG).show()
        }
    }

    override fun onResume() {
        super.onResume()
        ShizukuManager.onChange = { runOnUiThread { updatePermissionStates() } }
        updatePermissionStates()
        // Opened as the start-up gate: ask straight away, once per visit.
        if (gateMode && !autoRequested && !PermissionHelper.hasCoreRuntimePermissions(this)) {
            autoRequested = true
            requestAllMissingPermissions()
        }
    }

    private fun onPermissionResult(result: Map<String, Boolean>) {
        updatePermissionStates()
        if (PermissionHelper.hasCoreRuntimePermissions(this)) return
        // Denied and Android will not show the pop-up again -> send the user to the app settings page.
        val blocked = result.filter { !it.value }.keys.any { !shouldShowRequestPermissionRationale(it) }
        if (blocked) showSettingsDialog()
    }

    private fun showSettingsDialog() {
        com.jarvis.assistant.ui.popup.HudDialogBuilder(this)
            .setTitle("Permissions needed")
            .setMessage(
                "Android will not show the pop-up again. Open Settings > Permissions and set Microphone, " +
                    "Location and Notifications to \"Allow only while using the app\" (or Allow)."
            )
            .setPositiveButton("Open Settings") { _, _ -> PermissionHelper.openAppSettings(this) }
            .setNegativeButton("Later", null)
            .show()
    }

    private fun finishGateIfDone() {
        if (gateMode && PermissionHelper.hasCoreRuntimePermissions(this)) finish()
    }

    private fun updatePermissionStates() {
        val hasMic = PermissionHelper.hasRecordAudioPermission(this)
        val hasLoc = PermissionHelper.hasLocationPermission(this)
        val hasNotif = PermissionHelper.hasNotificationPermission(this)
        val hasOverlay = PermissionHelper.hasOverlayPermission(this)
        val hasA11y = PermissionHelper.isAccessibilityServiceEnabled(this)

        updateCardState(hasMic, binding.tvStatusMic, binding.btnGrantMic)
        updateCardState(hasLoc, binding.tvStatusLocation, binding.btnGrantLocation)
        updateCardState(hasNotif, binding.tvStatusNotification, binding.btnGrantNotification)
        updateCardState(hasOverlay, binding.tvStatusOverlay, binding.btnGrantOverlay)
        updateCardState(hasA11y, binding.tvStatusAccessibility, binding.btnGrantAccessibility)
        updateExtraPermission("contacts", PermissionHelper.hasContactsPermission(this))
        updateExtraPermission("phone", hasPermission(Manifest.permission.CALL_PHONE))
        updateExtraPermission("camera", hasPermission(Manifest.permission.CAMERA))
        updateExtraPermission("bluetooth", Build.VERSION.SDK_INT < Build.VERSION_CODES.S || hasPermission(Manifest.permission.BLUETOOTH_CONNECT))
        updateExtraPermission("battery", PermissionHelper.hasBatteryOptimizationPermission(this))
        updateExtraPermission("brightness", PermissionHelper.hasWriteSettingsPermission(this))
        val st = PhoneAccess.statusMap(this)
        for (k in listOf("sms", "calls", "calendar", "storage", "all_files", "usage_access", "notification_access", "device_admin", "location_always")) {
            updateExtraPermission(k, st[k] == true)
        }
        updateExtraPermission("shizuku", ShizukuManager.hasPermission())
        extraStatus["shizuku"]?.text = ShizukuManager.statusText(this)
        extraButtons["shizuku"]?.text = ShizukuManager.buttonText(this)
        if (st.containsKey("termux")) updateExtraPermission("termux", st["termux"] == true)
        else extraStatus["termux"]?.apply { text = "Termux is not installed"; setTextColor(Color.parseColor("#F59E0B")) }

        val shizukuSnap = com.jarvis.assistant.shizuku.ShizukuCoordinator.snapshot.value
        val advStatusTv = extraStatus["advanced_access"]
        val advButton = extraButtons["advanced_access"]
        if (advStatusTv != null && advButton != null) {
            when (shizukuSnap.state) {
                com.jarvis.assistant.shizuku.ShizukuConnectionState.CONNECTED -> {
                    advStatusTv.text = "Connected ✓ (${shizukuSnap.serverMode}, UID ${shizukuSnap.serverUid})"
                    advStatusTv.setTextColor(Color.parseColor("#10B981"))
                    advButton.text = "Manage"
                }
                com.jarvis.assistant.shizuku.ShizukuConnectionState.PAIRED -> {
                    advStatusTv.text = "Paired • Server not started"
                    advStatusTv.setTextColor(Color.parseColor("#3B82F6"))
                    advButton.text = "Open"
                }
                com.jarvis.assistant.shizuku.ShizukuConnectionState.PAIRING,
                com.jarvis.assistant.shizuku.ShizukuConnectionState.STARTING_SERVER -> {
                    advStatusTv.text = shizukuSnap.state.label + "…"
                    advStatusTv.setTextColor(Color.parseColor("#F59E0B"))
                    advButton.text = "View"
                }
                com.jarvis.assistant.shizuku.ShizukuConnectionState.CONNECTION_LOST,
                com.jarvis.assistant.shizuku.ShizukuConnectionState.ERROR -> {
                    advStatusTv.text = shizukuSnap.state.label
                    advStatusTv.setTextColor(Color.parseColor("#EF4444"))
                    advButton.text = "Fix"
                }
                com.jarvis.assistant.shizuku.ShizukuConnectionState.NOT_CONNECTED -> {
                    advStatusTv.text = "Not Connected"
                    advStatusTv.setTextColor(Color.parseColor("#F59E0B"))
                    advButton.text = "Setup"
                }
            }
        }

        if (hasMic && hasLoc && hasNotif && hasA11y) {
            binding.btnGrantAll.text = "ALL ESSENTIAL PERMISSIONS GRANTED ✓"
            binding.btnGrantAll.alpha = 0.7f
            binding.btnGrantAll.isEnabled = false
        } else {
            binding.btnGrantAll.text = "GRANT ALL PERMISSIONS"
            binding.btnGrantAll.alpha = 1.0f
            binding.btnGrantAll.isEnabled = true
        }
        finishGateIfDone()
    }

    private fun updateCardState(granted: Boolean, statusTv: TextView, button: Button) {
        if (granted) {
            statusTv.text = "Active & Granted ✓"
            statusTv.setTextColor(Color.parseColor("#10B981")) // Emerald Green
            button.text = "Manage"
            button.alpha = 1.0f
            button.isEnabled = true
        } else {
            statusTv.text = "Action Required • Tap Grant"
            statusTv.setTextColor(Color.parseColor("#F59E0B")) // Amber
            button.text = "Grant"
            button.alpha = 1.0f
            button.isEnabled = true
        }
    }

    private fun requestAllMissingPermissions() {
        val missing = mutableListOf<String>()
        if (!PermissionHelper.hasRecordAudioPermission(this)) {
            missing.add(Manifest.permission.RECORD_AUDIO)
        }
        if (!PermissionHelper.hasLocationPermission(this)) {
            missing.add(Manifest.permission.ACCESS_FINE_LOCATION)
            missing.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !PermissionHelper.hasNotificationPermission(this)) {
            missing.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        listOf(
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.CALL_PHONE,
            Manifest.permission.CAMERA,
            Manifest.permission.SEND_SMS,
            Manifest.permission.READ_SMS,
            Manifest.permission.RECEIVE_SMS,
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.READ_CALL_LOG,
            Manifest.permission.ANSWER_PHONE_CALLS
        ).forEach {
            if (!hasPermission(it)) missing.add(it)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !hasPermission(Manifest.permission.BLUETOOTH_CONNECT)) {
            missing.add(Manifest.permission.BLUETOOTH_CONNECT)
        }

        if (ShizukuManager.hasPermission()) {
            shizukuTap()
            return
        }

        if (missing.isNotEmpty()) {
            allPermissionsLauncher.launch(missing.toTypedArray())
        } else if (!PermissionHelper.isAccessibilityServiceEnabled(this)) {
            PermissionHelper.openAccessibilitySettings(this)
        } else if (!PermissionHelper.hasOverlayPermission(this)) {
            PermissionHelper.requestOverlayPermission(this)
        }
    }

    /** The big button above "Grant all": goes through every missing permission and presses Allow for you. */
    private fun addAutoAllowButton() {
        val parent = binding.btnGrantAll.parent as? ViewGroup ?: return
        val index = parent.indexOfChild(binding.btnGrantAll)
        val auto = Button(this).apply {
            text = "AUTO-ALLOW EVERYTHING"
            setTextColor(Color.WHITE); textSize = 14f; setTypeface(typeface, Typeface.BOLD)
            background = ContextCompat.getDrawable(this@PermissionActivity, com.jarvis.assistant.R.drawable.bg_jarvis_pill_button)
            setOnClickListener {
                if (PermissionAutoGrant.running.value) PermissionAutoGrant.stop()
                else if (ShizukuManager.hasPermission()) shizukuTap() // silent and fastest
                else PermissionAutoGrant.start(this@PermissionActivity)
            }
        }
        val report = TextView(this).apply {
            textSize = 12f; setTextColor(resolveThemeColor(com.jarvis.assistant.R.attr.themeTextMuted))
            setPadding(dp(4), 0, dp(4), dp(10)); visibility = View.GONE
        }
        parent.addView(auto, index, LinearLayout.LayoutParams(-1, dp(52)).apply { bottomMargin = dp(8) })
        parent.addView(report, index + 1, LinearLayout.LayoutParams(-1, -2))
        lifecycleScope.launch {
            PermissionAutoGrant.progress.collect { p ->
                if (PermissionAutoGrant.running.value && p.isNotEmpty()) auto.text = "⏳ $p — tap to stop"
            }
        }
        lifecycleScope.launch {
            PermissionAutoGrant.running.collect { r ->
                if (!r) { auto.text = "AUTO-ALLOW EVERYTHING"; updatePermissionStates() }
            }
        }
        lifecycleScope.launch {
            PermissionAutoGrant.summary.collect { t ->
                report.text = t
                report.visibility = if (t.isBlank()) View.GONE else View.VISIBLE
            }
        }
    }

    private fun hasPermission(permission: String) = ContextCompat.checkSelfPermission(this, permission) == android.content.pm.PackageManager.PERMISSION_GRANTED

    private fun addExtraPermissionCards() {
        val scroll = (binding.root as ViewGroup).getChildAt(0) as? NestedScrollView ?: return
        val column = scroll.getChildAt(0) as? LinearLayout ?: return
        val insertion = (0 until column.childCount).firstOrNull { column.getChildAt(it).id == com.jarvis.assistant.R.id.cardAccessibilityPermission }
            ?.plus(1) ?: (column.childCount - 2).coerceAtLeast(0)
        val section = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun card(key: String, title: String, details: String, iconId: Int, action: () -> Unit) {
            val body = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = androidx.core.content.ContextCompat.getDrawable(this@PermissionActivity, com.jarvis.assistant.R.drawable.bg_jarvis_card)
                setPadding(dp(18), dp(18), dp(18), dp(18))
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(14) }
            }
            val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; orientation = LinearLayout.HORIZONTAL }
            val icon = ImageView(this).apply {
                setImageResource(iconId)
                imageTintList = android.content.res.ColorStateList.valueOf(resolveThemeColor(com.jarvis.assistant.R.attr.themeAccent))
                background = androidx.core.content.ContextCompat.getDrawable(this@PermissionActivity, com.jarvis.assistant.R.drawable.bg_jarvis_avatar)
                setPadding(dp(8), dp(8), dp(8), dp(8))
                contentDescription = null
            }
            row.addView(icon, LinearLayout.LayoutParams(dp(40), dp(40)))
            val labels = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), 0, dp(8), 0) }
            val heading = TextView(this).apply { text = title; setTextColor(resolveThemeColor(com.jarvis.assistant.R.attr.themeTextPrimary)); textSize = 15f; setTypeface(typeface, Typeface.BOLD) }
            val status = TextView(this).apply { text = "Checking…"; setTextColor(resolveThemeColor(com.jarvis.assistant.R.attr.themeTextMuted)); textSize = 12f }
            labels.addView(heading); labels.addView(status)
            row.addView(labels, LinearLayout.LayoutParams(0, -2, 1f))
            val button = Button(this).apply {
                text = "Grant"; textSize = 12f; setTypeface(typeface, Typeface.BOLD)
                setTextColor(Color.WHITE)
                background = androidx.core.content.ContextCompat.getDrawable(this@PermissionActivity, com.jarvis.assistant.R.drawable.bg_jarvis_pill_button)
                setPadding(dp(12), 0, dp(12), 0)
                setOnClickListener { action() }
            }
            row.addView(button, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36)))
            val description = TextView(this).apply { text = details; setTextColor(resolveThemeColor(com.jarvis.assistant.R.attr.themeTextMuted)); textSize = 12f; setPadding(0, dp(10), 0, 0) }
            body.addView(row); body.addView(description)
            section.addView(body)
            extraStatus[key] = status
            extraButtons[key] = button
        }
        card("shizuku", "Shizuku (advanced access)", "Optional, very powerful: with Shizuku running, ARKITAK grants itself every permission silently (no pop-ups, even after a reinstall) and can tap, type, install apps, switch Wi-Fi/data/Bluetooth, take screenshots and more. Install Shizuku, start it once with Wireless debugging, then tap Grant.", com.jarvis.assistant.R.drawable.ic_settings_plug) {
            shizukuTap()
        }
        card("contacts", "Contacts", "Lets WhatsApp and calling features resolve saved contact names.", com.jarvis.assistant.R.drawable.ic_nav_chat) {
            if (!PermissionHelper.hasContactsPermission(this)) contactsLauncher.launch(Manifest.permission.READ_CONTACTS) else PermissionHelper.openAppSettings(this)
        }
        card("phone", "Phone calls", "Needed only when you ask ARKITAK to place a normal phone call.", com.jarvis.assistant.R.drawable.ic_settings_voice) {
            if (!hasPermission(Manifest.permission.CALL_PHONE)) callLauncher.launch(Manifest.permission.CALL_PHONE) else PermissionHelper.openAppSettings(this)
        }
        card("camera", "Camera and flashlight", "Camera access is used only for the flashlight control.", com.jarvis.assistant.R.drawable.ic_settings_orb) {
            if (!hasPermission(Manifest.permission.CAMERA)) cameraLauncher.launch(Manifest.permission.CAMERA) else PermissionHelper.openAppSettings(this)
        }
        card("bluetooth", "Nearby Bluetooth devices", "Optional: allows ARKITAK to detect and route audio to a connected headset.", com.jarvis.assistant.R.drawable.ic_settings_plug) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !hasPermission(Manifest.permission.BLUETOOTH_CONNECT)) bluetoothLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT) else PermissionHelper.openAppSettings(this)
        }
        card("battery", "Background battery access", "Recommended on Vivo devices so voice service and overlay can stay active in the background.", com.jarvis.assistant.R.drawable.ic_settings_silent) {
            PermissionHelper.requestBatteryOptimization(this)
        }
        card("brightness", "Modify system settings", "Optional: lets ARKITAK adjust screen brightness when you ask.", com.jarvis.assistant.R.drawable.ic_settings_palette) {
            PermissionHelper.requestWriteSettings(this)
        }
        val more = listOf(
            Triple("sms", "SMS messages", "Lets ARKITAK read and send text messages when you ask."),
            Triple("calls", "Calls and call log", "Answer or end calls, and read your recent calls."),
            Triple("calendar", "Calendar", "Read your upcoming events and add new ones."),
            Triple("storage", "Photos, videos and music", "Lets ARKITAK see your media files."),
            Triple("all_files", "All files access", "Lets ARKITAK list, read and organise files, and keep memory on the SD card."),
            Triple("usage_access", "Usage access", "Lets ARKITAK tell you which apps you used and for how long."),
            Triple("notification_access", "Notification access", "Lets ARKITAK read incoming notifications and unread messages."),
            Triple("device_admin", "Screen lock (device admin)", "Lets ARKITAK lock the screen when you ask."),
            Triple("location_always", "Location all the time", "Lets ARKITAK know your location even when the screen is off."),
            Triple("termux", "Termux commands", "Lets ARKITAK run terminal commands in Termux (Termux must be installed).")
        )
        for ((key, title, details) in more) {
            card(key, title, details, com.jarvis.assistant.R.drawable.ic_settings_plug) {
                lifecycleScope.launch(Dispatchers.IO) {
                    PhoneAccess.handle("permission_center", this@PermissionActivity, JSONObject().put("action", "request").put("which", key))
                }
            }
        }
        card(
            "advanced_access",
            "Advanced Access",
            "Optional: Advanced Android System Control through Wireless ADB Pairing and Shizuku.",
            com.jarvis.assistant.R.drawable.ic_settings_shield
        ) {
            startActivity(android.content.Intent(this@PermissionActivity, AdvancedAccessActivity::class.java))
        }
        val note = TextView(this).apply {
            text = "Screen sharing uses Android’s one-time screen-capture confirmation when you start sharing. Internet, network, notifications, and foreground-service access are managed by Android."
            setTextColor(resolveThemeColor(com.jarvis.assistant.R.attr.themeTextMuted)); textSize = 11f; setPadding(dp(4), dp(4), dp(4), dp(16))
        }
        section.addView(note)
        column.addView(section, insertion)
    }

    private fun updateExtraPermission(key: String, granted: Boolean) {
        val status = extraStatus[key] ?: return
        status.text = if (granted) "Granted ✓" else "Not granted"
        status.setTextColor(if (granted) Color.parseColor("#10B981") else Color.parseColor("#F59E0B"))
        extraButtons[key]?.text = if (granted) "Manage" else "Grant"
    }

    private fun resolveThemeColor(attribute: Int): Int {
        val value = android.util.TypedValue()
        theme.resolveAttribute(attribute, value, true)
        return value.data
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
