package com.jarvis.assistant.admin

import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.jarvis.assistant.R
import com.jarvis.assistant.databinding.ActivityDeviceOwnerSetupBinding
import com.jarvis.assistant.ui.popup.HudDialogBuilder
import com.jarvis.assistant.util.ThemeManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.TimeZone

/**
 * Advanced Test-Device Utility:
 * 1. Stages this phone's currently installed ARKITAK APK into cacheDir (`LocalApkStager`).
 * 2. Starts a lightweight NanoHTTPD server bound to the active Wi-Fi IP (`LocalApkHttpServer`).
 * 3. Computes URL-safe Base64 SHA-256 checksum and generates an Android Enterprise QR code.
 * 4. Auto-stops cleanly when leaving the screen (`onPause`/`onDestroy`) or after 30 minutes.
 * 5. Lets an active Device Owner cleanly revoke Device Owner mode (`clearDeviceOwnerApp`).
 */
class DeviceOwnerSetupActivity : AppCompatActivity() {

    private lateinit var binding: ActivityDeviceOwnerSetupBinding
    private val mainHandler = Handler(Looper.getMainLooper())
    private var activeServer: LocalApkHttpServer? = null
    private val logLines = ArrayDeque<String>()

    private val autoStopRunnable = Runnable {
        appendLog("Auto-stopping HTTP server after 30-minute timeout.")
        stopLocalServer("Server auto-stopped after 30 minutes. Tap Generate QR to start again.")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeManager.applyTheme(this)
        super.onCreate(savedInstanceState)
        binding = ActivityDeviceOwnerSetupBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ThemeManager.applyDynamicBackground(binding.root)

        binding.btnBack.setOnClickListener { finish() }

        binding.tvScopeNotice.text = buildString {
            appendLine("1. ${DeviceOwnerPolicy.REQUIREMENT_FACTORY_RESET}")
            appendLine("2. ${DeviceOwnerPolicy.REQUIREMENT_SAME_WIFI}")
            appendLine("3. ${DeviceOwnerPolicy.HARD_LIMIT_POWER_MENU}")
            append("4. ${DeviceOwnerPolicy.HARD_LIMIT_FORCE_STOP}")
        }

        val adminComponent = ArkitakDeviceAdminReceiver.componentName(this).flattenToString()
        binding.tvAdbInstructions.text = buildString {
            appendLine("Activate without factory reset (requires 0 Google/user accounts):")
            appendLine("  adb shell dpm set-device-owner $adminComponent")
            appendLine()
            appendLine("Remove Device Owner via ADB (or use Exit button above):")
            append("  adb shell dpm remove-active-admin $adminComponent")
        }

        binding.btnGenerateQr.setOnClickListener { startQrAndServer() }
        binding.btnStopServer.setOnClickListener {
            stopLocalServer("Server stopped by user. Tap Generate QR to serve again.")
        }
        binding.btnExitDeviceOwner.setOnClickListener { confirmExitDeviceOwner() }

        refreshDeviceOwnerStatus()
    }

    override fun onResume() {
        super.onResume()
        refreshDeviceOwnerStatus()
    }

    override fun onPause() {
        super.onPause()
        // Always stop listening when leaving this screen so the local APK port never lingers open.
        if (activeServer != null) {
            stopLocalServer("Server stopped because you left this screen. Tap Generate QR to start again.")
        }
    }

    override fun onDestroy() {
        stopLocalServer(null)
        super.onDestroy()
    }

    private fun refreshDeviceOwnerStatus() {
        val isOwner = DeviceOwnerManager.isDeviceOwnerApp(this)
        val uninstallBlocked = if (isOwner) DeviceOwnerManager.isUninstallBlocked(this) else false
        val mode = DeviceOwnerPolicy.selectSuppressionMode(isOwner)

        if (isOwner) {
            binding.tvDeviceOwnerBadge.text = "DEVICE OWNER ACTIVE"
            binding.tvDeviceOwnerBadge.setTextColor(Color.parseColor("#10B981"))
            binding.tvDeviceOwnerBadge.setBackgroundResource(R.drawable.bg_jarvis_status_badge_green)
        } else {
            binding.tvDeviceOwnerBadge.text = "STANDARD MODE"
            binding.tvDeviceOwnerBadge.setBackgroundResource(R.drawable.bg_jarvis_status_badge)
        }

        val modeLabel = when (mode) {
            PanicSuppressionMode.LOCK_TASK -> "LockTask Kiosk Suppression (Device Owner)"
            PanicSuppressionMode.ACCESSIBILITY_FALLBACK -> "Accessibility + Overlay Fallback"
        }
        binding.tvDeviceOwnerDetails.text = buildString {
            appendLine("Panic Suppression: $modeLabel")
            appendLine("Uninstall Blocked: ${if (uninstallBlocked) "Yes (protected while Device Owner)" else "No"}")
            append("Power Menu / Settings Force Stop: Always permitted by Android OS")
        }

        binding.btnExitDeviceOwner.isEnabled = isOwner
        binding.btnExitDeviceOwner.alpha = if (isOwner) 1.0f else 0.45f
    }

    private fun startQrAndServer() {
        val wifiResult = WifiIpResolver.resolveLocalWifiIpv4(this)
        if (wifiResult is WifiIpResult.Unavailable) {
            stopLocalServer(null)
            binding.tvServerStatus.text = "Cannot start server: ${wifiResult.reason}"
            binding.qrContainer.visibility = View.GONE
            binding.tvChecksumInfo.visibility = View.GONE
            appendLog("ERROR: ${wifiResult.reason}")
            return
        }
        val wifiIp = (wifiResult as WifiIpResult.Connected).ipv4

        binding.btnGenerateQr.isEnabled = false
        binding.tvServerStatus.text = "Staging installed APK & computing SHA-256 checksum…"

        lifecycleScope.launch {
            try {
                val staged = withContext(Dispatchers.IO) { LocalApkStager.stageInstalledApk(applicationContext) }
                val checksum = withContext(Dispatchers.IO) { DeviceOwnerPolicy.computeSha256UrlSafeBase64(staged) }
                stopLocalServer(null)

                val server = withContext(Dispatchers.IO) {
                    LocalApkHttpServer.startWithFallback(
                        bindHost = wifiIp,
                        apkFile = staged,
                        deleteApkOnStop = true
                    ) { logMsg ->
                        mainHandler.post { appendLog(logMsg) }
                    }
                }
                activeServer = server

                val payload = DeviceOwnerPolicy.buildProvisioningQrPayload(
                    componentFlattened = ArkitakDeviceAdminReceiver.componentName(applicationContext).flattenToString(),
                    downloadUrl = server.downloadUrl,
                    checksumBase64Url = checksum,
                    skipEncryption = true,
                    leaveAllSystemAppsEnabled = true,
                    locale = Locale.getDefault().toLanguageTag(),
                    timeZone = TimeZone.getDefault().id
                )

                val qrBitmap = withContext(Dispatchers.Default) { QrCodeRenderer.encodeToBitmap(payload, 720) }

                binding.ivQrCode.setImageBitmap(qrBitmap)
                binding.qrContainer.visibility = View.VISIBLE
                binding.tvChecksumInfo.visibility = View.VISIBLE
                binding.tvChecksumInfo.text = buildString {
                    appendLine("URL: ${server.downloadUrl}")
                    append("SHA-256 (URL-safe Base64): $checksum")
                }
                binding.tvServerStatus.text =
                    "Server running at http://$wifiIp:${server.listeningPort} — keep this screen open and both phones on the same Wi-Fi until setup finishes."
                binding.btnStopServer.isEnabled = true
                binding.btnGenerateQr.isEnabled = true

                mainHandler.removeCallbacks(autoStopRunnable)
                mainHandler.postDelayed(autoStopRunnable, DeviceOwnerPolicy.SERVER_AUTO_STOP_MS)
            } catch (t: Throwable) {
                binding.btnGenerateQr.isEnabled = true
                binding.btnStopServer.isEnabled = false
                binding.qrContainer.visibility = View.GONE
                val err = "Failed to start local APK server: ${t.message}"
                binding.tvServerStatus.text = err
                appendLog("ERROR: $err")
            }
        }
    }

    private fun stopLocalServer(statusMessage: String?) {
        mainHandler.removeCallbacks(autoStopRunnable)
        val server = activeServer
        activeServer = null
        if (server != null) {
            Thread {
                server.stopAndCleanup()
            }.start()
        }
        binding.btnStopServer.isEnabled = false
        binding.btnGenerateQr.isEnabled = true
        binding.qrContainer.visibility = View.GONE
        binding.tvChecksumInfo.visibility = View.GONE
        if (!statusMessage.isNullOrBlank()) {
            binding.tvServerStatus.text = statusMessage
        }
    }

    private fun confirmExitDeviceOwner() {
        HudDialogBuilder(this)
            .setTitle("Exit Device Owner Mode?")
            .setMessage("This will remove uninstall protection, clear LockTask policies, and call clearDeviceOwnerApp so ARKITAK can be uninstalled normally.")
            .setPositiveButton("Exit Device Owner") { _, _ ->
                val (ok, msg) = DeviceOwnerManager.exitDeviceOwnerMode(this)
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                appendLog("Exit Device Owner ($ok): $msg")
                refreshDeviceOwnerStatus()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun appendLog(line: String) {
        if (logLines.size >= 40) logLines.removeFirst()
        logLines.addLast(line)
        binding.tvServerLog.text = logLines.joinToString("\n")
    }
}
