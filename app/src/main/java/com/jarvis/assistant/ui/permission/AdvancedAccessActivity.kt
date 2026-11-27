package com.jarvis.assistant.ui.permission

import android.Manifest
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.jarvis.assistant.R
import com.jarvis.assistant.databinding.ActivityAdvancedAccessBinding
import com.jarvis.assistant.shizuku.CapabilityAvailability
import com.jarvis.assistant.shizuku.ShizukuAccessStatus
import com.jarvis.assistant.shizuku.ShizukuAppRequest
import com.jarvis.assistant.shizuku.ShizukuConnectionState
import com.jarvis.assistant.shizuku.ShizukuCoordinator
import com.jarvis.assistant.shizuku.ShizukuGrant
import com.jarvis.assistant.shizuku.ShizukuPermissionManager
import com.jarvis.assistant.shizuku.ShizukuStatusSnapshot
import com.jarvis.assistant.shizuku.SystemAccessService
import com.jarvis.assistant.shizuku.tools.ShizukuAutomationEngine
import com.jarvis.assistant.shizuku.adb.AdbPairingService
import com.jarvis.assistant.shizuku.adb.WirelessDebuggingMonitor
import com.jarvis.assistant.ui.popup.HudPopup
import com.jarvis.assistant.util.ThemeManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Full ARKITAK Advanced Access screen integrating:
 * - 7-state Shizuku & Wireless ADB connection dashboard
 * - Wireless Debugging monitor + direct Android Settings navigation
 * - mDNS auto-discovery + manual IP / Port / 6-digit Pairing Code pairing + Notification pairing
 * - Server initialization / reconnect / disconnect controls
 * - "Apps Requesting Shizuku Access" dashboard (Pending / Authorized / Denied / All)
 * - 16-capability audit + live diagnostics log
 */
class AdvancedAccessActivity : AppCompatActivity() {

    enum class RequestFilter { PENDING, GRANTED, DENIED, ALL }

    private lateinit var binding: ActivityAdvancedAccessBinding
    private var currentFilter = RequestFilter.PENDING
    private var latestRequests: List<ShizukuAppRequest> = emptyList()
    private var hostAutoFilled = false
    private var portAutoFilled = false

    private val notificationPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            AdbPairingService.start(this)
            HudPopup.toast(this, "Notification pairing started — open Wireless Debugging to pair.")
        } else {
            HudPopup.toast(this, "Allow notification permission to pair via the notification shade.", long = true)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeManager.applyTheme(this)
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityAdvancedAccessBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ThemeManager.applyDynamicBackground(binding.root)

        val baseLeft = binding.contentColumn.paddingLeft
        val baseTop = binding.contentColumn.paddingTop
        val baseRight = binding.contentColumn.paddingRight
        val baseBottom = binding.contentColumn.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootAdvancedAccess) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            binding.contentColumn.setPadding(
                baseLeft + bars.left,
                baseTop + bars.top,
                baseRight + bars.right,
                baseBottom + bars.bottom
            )
            insets
        }

        ShizukuCoordinator.init(this)
        setupClickListeners()
        observeFlows()
        renderDiagnostics(ShizukuCoordinator.logs.value)
    }

    override fun onResume() {
        super.onResume()
        ShizukuCoordinator.startDiscoveryAndMonitor(this)
        renderCapabilitiesAudit()
    }

    override fun onPause() {
        ShizukuCoordinator.stopDiscoveryAndMonitor(this)
        super.onPause()
    }

    private fun setupClickListeners() {
        binding.btnBack.setOnClickListener { finish() }

        binding.btnOpenWirelessDebugging.setOnClickListener {
            val opened = WirelessDebuggingMonitor.openWirelessDebuggingSettings(this)
            if (!opened) {
                HudPopup.toast(this, "Open Android Settings -> Developer options -> Wireless debugging.", long = true)
            }
        }

        binding.btnNotificationPairing.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                AdbPairingService.start(this)
                HudPopup.toast(this, "Notification pairing active. Open 'Pair device with pairing code' in Wireless Debugging.", long = true)
            }
        }

        binding.btnPairDevice.setOnClickListener {
            val host = binding.etAdbHost.text?.toString()?.trim().orEmpty()
            val port = binding.etAdbPort.text?.toString()?.trim()?.toIntOrNull() ?: -1
            val code = binding.etPairingCode.text?.toString()?.trim().orEmpty()
            binding.tvPairingError.visibility = View.GONE
            binding.progressPairing.visibility = View.VISIBLE
            binding.btnPairDevice.isEnabled = false

            lifecycleScope.launch {
                val res = ShizukuCoordinator.pairDevice(this@AdvancedAccessActivity, host, port, code)
                if (res.success) {
                    binding.etPairingCode.setText("")
                    binding.tvPairingError.visibility = View.GONE
                    HudPopup.toast(this@AdvancedAccessActivity, "Paired! Starting ARKITAK Advanced Access…", long = true)
                    val typedHost = host.takeIf { it.isNotBlank() }
                    val startRes = ShizukuCoordinator.startServer(this@AdvancedAccessActivity, adbHost = typedHost)
                    binding.progressPairing.visibility = View.GONE
                    binding.btnPairDevice.isEnabled = true
                    renderCapabilitiesAudit()
                    if (!startRes.success) {
                        binding.tvPairingError.text = startRes.message
                        binding.tvPairingError.visibility = View.VISIBLE
                    }
                    HudPopup.toast(this@AdvancedAccessActivity, startRes.message, long = true)
                } else {
                    binding.progressPairing.visibility = View.GONE
                    binding.btnPairDevice.isEnabled = true
                    binding.tvPairingError.text = res.message
                    binding.tvPairingError.visibility = View.VISIBLE
                }
            }
        }

        binding.btnStartServer.setOnClickListener { launchServerStart() }
        binding.btnReconnect.setOnClickListener { launchServerStart() }
        binding.btnDisconnect.setOnClickListener {
            ShizukuCoordinator.disconnect(this)
            renderCapabilitiesAudit()
        }

        binding.btnGrantAllPermissions.setOnClickListener {
            binding.btnGrantAllPermissions.isEnabled = false
            lifecycleScope.launch {
                val report = withContext(Dispatchers.IO) {
                    ShizukuGrant.grantAll(this@AdvancedAccessActivity)
                }
                ShizukuCoordinator.refreshState(this@AdvancedAccessActivity)
                binding.btnGrantAllPermissions.isEnabled =
                    ShizukuCoordinator.snapshot.value.state == ShizukuConnectionState.CONNECTED
                renderCapabilitiesAudit()
                renderDiagnostics(ShizukuCoordinator.logs.value)
                HudPopup.toast(this@AdvancedAccessActivity, report.summary(), long = true)
            }
        }

        binding.btnFilterPending.setOnClickListener { selectFilter(RequestFilter.PENDING) }
        binding.btnFilterAuthorized.setOnClickListener { selectFilter(RequestFilter.GRANTED) }
        binding.btnFilterDenied.setOnClickListener { selectFilter(RequestFilter.DENIED) }
        binding.btnFilterAll.setOnClickListener { selectFilter(RequestFilter.ALL) }

        binding.btnRefreshDiagnostics.setOnClickListener {
            ShizukuCoordinator.refreshState(this)
            renderCapabilitiesAudit()
            renderDiagnostics(ShizukuCoordinator.logs.value)
        }
    }

    private fun launchServerStart() {
        val typedHost = binding.etAdbHost.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
        binding.btnStartServer.isEnabled = false
        binding.btnReconnect.isEnabled = false
        lifecycleScope.launch {
            val res = ShizukuCoordinator.startServer(this@AdvancedAccessActivity, adbHost = typedHost)
            binding.btnStartServer.isEnabled = true
            binding.btnReconnect.isEnabled = true
            renderCapabilitiesAudit()
            if (!res.success) {
                binding.tvPairingError.text = res.message
                binding.tvPairingError.visibility = View.VISIBLE
            }
            HudPopup.toast(this@AdvancedAccessActivity, res.message, long = true)
        }
    }

    private fun observeFlows() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    ShizukuCoordinator.snapshot.collect { snap ->
                        renderSnapshot(snap)
                    }
                }
                launch {
                    ShizukuCoordinator.logs.collect { lines ->
                        renderDiagnostics(lines)
                    }
                }
                launch {
                    ShizukuPermissionManager.getRequestsFlow(this@AdvancedAccessActivity).collect { list ->
                        latestRequests = list
                        renderAppRequests()
                    }
                }
            }
        }
    }

    private fun renderSnapshot(snap: ShizukuStatusSnapshot) {
        binding.tvConnectionState.text = snap.state.label
        binding.tvStatusDetail.text = snap.statusDetail
        binding.tvServerMeta.text = "UID: ${snap.serverUid} • Mode: ${snap.serverMode} • API v${snap.serverVersion} • Self: ${if (snap.selfPermissionGranted) "Allowed" else "No"}"

        when (snap.state) {
            ShizukuConnectionState.CONNECTED -> {
                binding.tvConnectionState.setBackgroundResource(R.drawable.bg_jarvis_status_badge_green)
                binding.tvConnectionState.setTextColor(Color.parseColor("#10B981"))
            }
            ShizukuConnectionState.PAIRED -> {
                binding.tvConnectionState.setBackgroundResource(R.drawable.bg_jarvis_status_badge)
                binding.tvConnectionState.setTextColor(Color.parseColor("#3B82F6"))
            }
            ShizukuConnectionState.PAIRING, ShizukuConnectionState.STARTING_SERVER -> {
                binding.tvConnectionState.setBackgroundResource(R.drawable.bg_jarvis_status_badge)
                binding.tvConnectionState.setTextColor(Color.parseColor("#F59E0B"))
            }
            ShizukuConnectionState.CONNECTION_LOST, ShizukuConnectionState.ERROR -> {
                binding.tvConnectionState.setBackgroundResource(R.drawable.bg_jarvis_status_badge)
                binding.tvConnectionState.setTextColor(Color.parseColor("#EF4444"))
            }
            ShizukuConnectionState.NOT_CONNECTED -> {
                binding.tvConnectionState.setBackgroundResource(R.drawable.bg_jarvis_status_badge)
                binding.tvConnectionState.setTextColor(resolveThemeColor(R.attr.themeAccent))
            }
        }

        if (snap.state == ShizukuConnectionState.ERROR && !snap.lastError.isNullOrBlank()) {
            binding.tvPairingError.text = snap.lastError
            binding.tvPairingError.visibility = View.VISIBLE
        } else if (snap.lastError.isNullOrBlank()) {
            binding.tvPairingError.visibility = View.GONE
        }

        binding.tvWirelessDebuggingStatus.text = buildString {
            append(snap.wirelessDebugging.summary())
            append(" • USB ADB: ")
            append(if (snap.wirelessDebugging.adbEnabled) "ON" else "OFF")
        }
        binding.tvMdnsDiscovery.text = buildString {
            append("Pairing port: ")
            append(snap.pairingEndpoint?.let { "${it.host}:${it.port}" } ?: "none")
            append(" • Connect port: ")
            append(snap.connectEndpoint?.let { "${it.host}:${it.port}" } ?: "none")
        }

        // Auto-populate IP & Pairing Port when mDNS discovers a pairing service
        val ep = snap.pairingEndpoint
        if (ep != null) {
            val curHost = binding.etAdbHost.text?.toString()?.trim().orEmpty()
            val curPort = binding.etAdbPort.text?.toString()?.trim().orEmpty()
            if (curHost.isEmpty() || hostAutoFilled) {
                binding.etAdbHost.setText(ep.host)
                hostAutoFilled = true
            }
            if (curPort.isEmpty() || portAutoFilled) {
                binding.etAdbPort.setText(ep.port.toString())
                portAutoFilled = true
            }
        }

        val isConnected = snap.state == ShizukuConnectionState.CONNECTED
        binding.btnDisconnect.isEnabled = isConnected
        binding.btnGrantAllPermissions.isEnabled = isConnected
        binding.btnGrantAllPermissions.alpha = if (isConnected) 1f else 0.5f
        renderCapabilitiesAudit()
    }

    private fun selectFilter(filter: RequestFilter) {
        currentFilter = filter
        binding.btnFilterPending.setBackgroundResource(
            if (filter == RequestFilter.PENDING) R.drawable.bg_chip_selected else R.drawable.bg_chip_unselected
        )
        binding.btnFilterAuthorized.setBackgroundResource(
            if (filter == RequestFilter.GRANTED) R.drawable.bg_chip_selected else R.drawable.bg_chip_unselected
        )
        binding.btnFilterDenied.setBackgroundResource(
            if (filter == RequestFilter.DENIED) R.drawable.bg_chip_selected else R.drawable.bg_chip_unselected
        )
        binding.btnFilterAll.setBackgroundResource(
            if (filter == RequestFilter.ALL) R.drawable.bg_chip_selected else R.drawable.bg_chip_unselected
        )
        renderAppRequests()
    }

    private fun renderAppRequests() {
        val pendingCount = latestRequests.count { it.status == ShizukuAccessStatus.PENDING }
        val grantedCount = latestRequests.count { it.status == ShizukuAccessStatus.GRANTED }
        val deniedCount = latestRequests.count { it.status == ShizukuAccessStatus.DENIED }
        binding.tvAppRequestsSummary.text =
            "Pending: $pendingCount • Authorized: $grantedCount • Denied: $deniedCount"

        val filtered = when (currentFilter) {
            RequestFilter.PENDING -> latestRequests.filter { it.status == ShizukuAccessStatus.PENDING }
            RequestFilter.GRANTED -> latestRequests.filter { it.status == ShizukuAccessStatus.GRANTED }
            RequestFilter.DENIED -> latestRequests.filter { it.status == ShizukuAccessStatus.DENIED }
            RequestFilter.ALL -> latestRequests
        }

        binding.containerAppRequests.removeAllViews()
        if (filtered.isEmpty()) {
            binding.tvEmptyRequests.text = when (currentFilter) {
                RequestFilter.PENDING -> "No pending Shizuku access requests"
                RequestFilter.GRANTED -> "No authorized Shizuku apps yet"
                RequestFilter.DENIED -> "No denied Shizuku requests"
                RequestFilter.ALL -> "No apps have requested Shizuku access yet"
            }
            binding.tvEmptyRequests.visibility = View.VISIBLE
            return
        }
        binding.tvEmptyRequests.visibility = View.GONE

        for (req in filtered) {
            binding.containerAppRequests.addView(buildAppRequestRow(req))
        }
    }

    private fun buildAppRequestRow(req: ShizukuAppRequest): View {
        val rowCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = ContextCompat.getDrawable(this@AdvancedAccessActivity, R.drawable.bg_jarvis_action_card)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }

        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val icon = ImageView(this).apply {
            val appDrawable = req.loadIcon(this@AdvancedAccessActivity)
            if (appDrawable != null) {
                setImageDrawable(appDrawable)
            } else {
                setImageResource(R.drawable.ic_settings_plug)
                imageTintList = ColorStateList.valueOf(resolveThemeColor(R.attr.themeAccent))
            }
            contentDescription = "${req.appLabel} icon"
        }
        top.addView(icon, LinearLayout.LayoutParams(dp(40), dp(40)))

        val info = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, dp(8), 0)
        }
        val tvName = TextView(this).apply {
            text = req.appLabel
            setTextColor(resolveThemeColor(R.attr.themeTextPrimary))
            textSize = 14.5f
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val tvPkg = TextView(this).apply {
            text = "${req.packageName} • UID ${req.uid}"
            setTextColor(resolveThemeColor(R.attr.themeTextMuted))
            textSize = 11.5f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        info.addView(tvName)
        info.addView(tvPkg)
        top.addView(info, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val badge = TextView(this).apply {
            text = req.status.label
            textSize = 11f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = ContextCompat.getDrawable(
                this@AdvancedAccessActivity,
                if (req.status == ShizukuAccessStatus.GRANTED) R.drawable.bg_jarvis_status_badge_green else R.drawable.bg_jarvis_status_badge
            )
            setTextColor(
                when (req.status) {
                    ShizukuAccessStatus.GRANTED -> Color.parseColor("#10B981")
                    ShizukuAccessStatus.DENIED -> Color.parseColor("#EF4444")
                    ShizukuAccessStatus.PENDING -> Color.parseColor("#F59E0B")
                    ShizukuAccessStatus.NOT_REQUESTED -> resolveThemeColor(R.attr.themeTextMuted)
                }
            )
        }
        top.addView(badge)
        rowCard.addView(top)

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        val btnGrant = Button(this).apply {
            text = "Grant"
            isAllCaps = false
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = ContextCompat.getDrawable(this@AdvancedAccessActivity, R.drawable.bg_jarvis_pill_button)
            minHeight = dp(48)
            contentDescription = "Grant ${req.appLabel}"
            tag = "grant_${req.packageName}"
            isEnabled = req.status != ShizukuAccessStatus.GRANTED
            alpha = if (isEnabled) 1f else 0.5f
            setOnClickListener {
                lifecycleScope.launch {
                    val (_, msg) = withContext(Dispatchers.IO) {
                        ShizukuPermissionManager.grantAccess(this@AdvancedAccessActivity, req.packageName)
                    }
                    HudPopup.toast(this@AdvancedAccessActivity, msg)
                }
            }
        }
        val btnDeny = Button(this).apply {
            text = "Deny"
            isAllCaps = false
            textSize = 12f
            setTextColor(resolveThemeColor(R.attr.themeTextPrimary))
            background = ContextCompat.getDrawable(this@AdvancedAccessActivity, R.drawable.bg_chip_unselected)
            minHeight = dp(48)
            contentDescription = "Deny ${req.appLabel}"
            tag = "deny_${req.packageName}"
            isEnabled = req.status != ShizukuAccessStatus.DENIED
            alpha = if (isEnabled) 1f else 0.5f
            setOnClickListener {
                lifecycleScope.launch {
                    val (_, msg) = withContext(Dispatchers.IO) {
                        ShizukuPermissionManager.denyAccess(this@AdvancedAccessActivity, req.packageName)
                    }
                    HudPopup.toast(this@AdvancedAccessActivity, msg)
                }
            }
        }
        actions.addView(btnGrant, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(8) })
        actions.addView(btnDeny, LinearLayout.LayoutParams(0, dp(48), 1f))
        rowCard.addView(actions)

        return rowCard
    }

    private fun renderCapabilitiesAudit() {
        val caps = SystemAccessService.getInstance().auditCapabilities(this)
        val available = caps.count { it.availability == CapabilityAvailability.AVAILABLE }
        val extCaps = ShizukuAutomationEngine.buildCapabilityMatrix()
        val extAvail = extCaps.count { it.status == "AVAILABLE" }
        binding.tvCapabilitiesSummary.text = buildString {
            appendLine("System Capabilities Ready: $available / ${caps.size}")
            for (c in caps) {
                val mark = when (c.availability) {
                    CapabilityAvailability.AVAILABLE -> "✓"
                    CapabilityAvailability.ROOT_ONLY -> "ROOT"
                    CapabilityAvailability.UNAVAILABLE_DISCONNECTED -> "•"
                }
                appendLine("$mark ${c.title}: ${c.note}")
            }
            appendLine()
            appendLine("Extended Skill Domains Ready: $extAvail / ${extCaps.size}")
            for (ec in extCaps) {
                val mark = when (ec.status) {
                    "AVAILABLE" -> "✓"
                    "ROOT_REQUIRED" -> "ROOT"
                    "SDK_UNSUPPORTED" -> "SDK"
                    else -> "•"
                }
                appendLine("$mark [${ec.category}] ${ec.name}: ${ec.detail}")
            }
        }.trim()
    }

    private fun renderDiagnostics(lines: List<String>) {
        val report = ShizukuCoordinator.buildDiagnosticsReport(this)
        val combined = buildString {
            appendLine(report)
            if (lines.isNotEmpty()) {
                appendLine()
                appendLine("--- Event Log ---")
                lines.takeLast(12).forEach { appendLine(it) }
            }
        }.trim()
        binding.tvDiagnosticsLog.text = combined
    }

    private fun resolveThemeColor(attribute: Int): Int {
        val value = TypedValue()
        theme.resolveAttribute(attribute, value, true)
        return value.data
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
