package com.jarvis.assistant.ui.settings

import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.R
import com.jarvis.assistant.data.model.GeminiConstants
import com.jarvis.assistant.databinding.FragmentSettingsBinding
import com.jarvis.assistant.ui.memory.MemoryActivity
import com.jarvis.assistant.ui.permission.PermissionActivity
import com.jarvis.assistant.ui.voice.VoiceEnrollmentActivity

class SettingsFragment : Fragment() {

    private var _binding: FragmentSettingsBinding? = null
    private val binding get() = _binding!!
    private val preferences by lazy { JarvisApp.instance.preferences }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentSettingsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        com.jarvis.assistant.util.ThemeManager.applyDynamicBackground(binding.root)

        loadUserData()
        setupClickListeners()
    }

    override fun onResume() {
        super.onResume()
        if (_binding != null) {
            com.jarvis.assistant.util.ThemeManager.applyDynamicBackground(binding.root)
            loadUserData()
        }
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden && _binding != null) {
            binding.root.visibility = View.VISIBLE
            com.jarvis.assistant.util.ThemeManager.applyDynamicBackground(binding.root)
            loadUserData()
        } else if (hidden && _binding != null) {
            binding.root.visibility = View.GONE
        }
    }

    private fun loadUserData() {
        val userName = preferences.userName.ifBlank { "My King" }
        binding.tvProfileName.text = userName
        binding.tvProfileSubtitle.text = "ARKITAK OPERATOR • PRIMARY USER"

        // Owner Voice Profile Status
        val hasVoiceProfile = preferences.hasOwnerVoiceProfile()
        if (hasVoiceProfile) {
            binding.tvOwnerVoiceBadge.text = "ACTIVE"
            binding.tvOwnerVoiceBadge.setTextColor(Color.parseColor("#10B981"))
            binding.tvOwnerVoiceBadge.setBackgroundResource(R.drawable.bg_jarvis_status_badge_green)
            binding.tvOwnerVoiceSubtitle.text = "Voice Profile Active • Only you can speak"

            binding.tvProfileVoiceStatus.text = "VOICE ENROLLED"
            binding.tvProfileVoiceStatus.setTextColor(Color.parseColor("#10B981"))
            binding.chipProfileVoiceStatus.setBackgroundResource(R.drawable.bg_jarvis_status_badge_green)
            binding.ivProfileVoiceBadgeIcon.setImageResource(R.drawable.ic_verified_badge)
            binding.ivProfileVoiceBadgeIcon.imageTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#10B981"))
        } else {
            binding.tvOwnerVoiceBadge.text = "SETUP"
            binding.tvOwnerVoiceBadge.setTextColor(ContextCompat.getColor(requireContext(), R.color.accent_sapphire))
            binding.tvOwnerVoiceBadge.setBackgroundResource(R.drawable.bg_jarvis_status_badge)
            binding.tvOwnerVoiceSubtitle.text = "Not enrolled • Tap to record voice profile"

            binding.tvProfileVoiceStatus.text = "ENROLL VOICE"
            binding.tvProfileVoiceStatus.setTextColor(ContextCompat.getColor(requireContext(), R.color.accent_sapphire))
            binding.chipProfileVoiceStatus.setBackgroundResource(R.drawable.bg_jarvis_status_badge)
            binding.ivProfileVoiceBadgeIcon.setImageResource(R.drawable.ic_settings_owner_voice)
            binding.ivProfileVoiceBadgeIcon.imageTintList = android.content.res.ColorStateList.valueOf(
                ContextCompat.getColor(requireContext(), R.color.accent_sapphire)
            )
        }

        // Language
        binding.tvCurrentLanguage.text = preferences.language

        // Persona & Voice
        val currentPersona = preferences.personality
        val currentVoice = preferences.voice
        binding.tvCurrentPersona.text = "$currentPersona • Voice: $currentVoice"
        binding.tvProfilePersonaChip.text = currentPersona.uppercase()

        // Silent Execution Mode
        binding.switchSilentMode.isChecked = preferences.isSilentExecutionMode

        // Model
        val modelDisplay = preferences.aiModel.removePrefix("models/")
        binding.tvCurrentModel.text = "$modelDisplay • Live WebSocket"

        // Theme
        binding.tvCurrentTheme.text = when (preferences.appTheme) {
            "dark" -> "Dark Theme"
            "red" -> "Red Theme"
            "sunset" -> "Sunset Theme"
            "custom" -> "Custom (${preferences.customThemeColor})"
            else -> "Light Theme"
        }

        val pinSet = com.jarvis.assistant.panic.PanicPinStore.hasPin(requireContext())
        binding.tvPanicPinStatus.text = if (pinSet) {
            "Owner Panic PIN configured • Tap to manage or trigger"
        } else {
            "No Panic PIN set yet • Tap to configure"
        }

        val isDeviceOwner = com.jarvis.assistant.admin.DeviceOwnerManager.isDeviceOwnerApp(requireContext())
        binding.tvDeviceOwnerStatus.text = if (isDeviceOwner) {
            "Device Owner ACTIVE • LockTask & uninstall protection enabled"
        } else {
            "Standard Mode • Local Wi-Fi QR server for test-device reset"
        }
    }

    private fun setupClickListeners() {
        // Profile Card -> Change Name
        binding.cardProfile.setOnClickListener {
            showEditNameDialog()
        }

        // Voice Status Chip on Profile Card -> Opens Voice Enrollment
        binding.chipProfileVoiceStatus.setOnClickListener {
            startActivity(Intent(requireContext(), VoiceEnrollmentActivity::class.java))
        }

        // Section 1: AI & Voice Intelligence
        binding.rowOwnerVoice.setOnClickListener {
            startActivity(Intent(requireContext(), VoiceEnrollmentActivity::class.java))
        }

        binding.rowLanguage.setOnClickListener {
            showLanguageDialog()
        }

        binding.rowPersonaVoice.setOnClickListener {
            startActivity(Intent(requireContext(), PersonaActivity::class.java))
        }

        binding.switchSilentMode.setOnCheckedChangeListener { _, isChecked ->
            preferences.isSilentExecutionMode = isChecked
            val msg = if (isChecked) "Silent Execution Mode Enabled" else "Silent Execution Mode Disabled"
            com.jarvis.assistant.ui.popup.HudPopup.toast(requireContext(), msg)
        }

        // Section 2: System & Intelligence Data
        binding.rowApiConnection.setOnClickListener {
            startActivity(Intent(requireContext(), ApiConnectionActivity::class.java))
        }

        binding.rowMemory.setOnClickListener {
            startActivity(Intent(requireContext(), MemoryActivity::class.java))
        }

        binding.rowPermissions.setOnClickListener {
            startActivity(Intent(requireContext(), PermissionActivity::class.java))
        }

        binding.rowOverlayAvatars.setOnClickListener {
            startActivity(Intent(requireContext(), OverlayAvatarActivity::class.java))
        }

        binding.rowApplications.setOnClickListener {
            startActivity(Intent(requireContext(), HandsFreeActivity::class.java))
        }

        binding.rowTerminal.setOnClickListener {
            startActivity(Intent(requireContext(), com.jarvis.assistant.terminal.TerminalActivity::class.java))
        }

        // Section 3: Appearance & Security
        binding.rowAppTheme.setOnClickListener {
            ThemeSelectionBottomSheet.newInstance().show(childFragmentManager, ThemeSelectionBottomSheet.TAG)
        }

        binding.rowPrivacyPolicy.setOnClickListener {
            startActivity(Intent(requireContext(), PrivacyShieldActivity::class.java))
        }

        binding.rowAppIdentity.setOnClickListener {
            com.jarvis.assistant.ui.popup.HudDialogBuilder(requireContext())
                .setTitle("About ARKITAK")
                .setMessage(com.jarvis.assistant.security.DeveloperInfo.aboutText())
                .setPositiveButton("Close", null)
                .show()
        }

        binding.rowPanicMode.setOnClickListener {
            showPanicModeDialog()
        }

        binding.rowDeviceOwner.setOnClickListener {
            startActivity(Intent(requireContext(), com.jarvis.assistant.admin.DeviceOwnerSetupActivity::class.java))
        }
    }

    private fun showPanicModeDialog() {
        val ctx = requireContext()
        val pinSet = com.jarvis.assistant.panic.PanicPinStore.hasPin(ctx)
        val nm = ctx.getSystemService(android.content.Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager
        val fullScreenAllowed = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            nm?.canUseFullScreenIntent() == true
        } else {
            true
        }
        val fsNote = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            if (fullScreenAllowed) "\nFull-screen lock UI (API 34+): Granted."
            else "\nFull-screen lock UI (API 34+): Denied (overlay still works when unlocked; tap Allow Full-Screen to permit lock-screen launch)."
        } else {
            ""
        }

        val viewLayout = android.widget.LinearLayout(ctx).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            val pad = (16 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
            if (!fullScreenAllowed && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                addView(android.widget.Button(ctx).apply {
                    text = "Allow Full-Screen Notifications (API 34)"
                    setOnClickListener {
                        try {
                            startActivity(
                                Intent(android.provider.Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT).apply {
                                    data = Uri.parse("package:${ctx.packageName}")
                                }
                            )
                        } catch (_: Throwable) {
                            Toast.makeText(ctx, "Open App Info > Full screen notifications to enable.", Toast.LENGTH_LONG).show()
                        }
                    }
                })
            }
        }

        val builder = com.jarvis.assistant.ui.popup.HudDialogBuilder(ctx)
            .setTitle("Panic & Anti-Theft Mode")
            .setMessage(
                (if (pinSet) {
                    "Owner Panic PIN is configured. You can change the PIN or manually activate Panic Mode."
                } else {
                    "Configure a 4-12 digit owner Panic PIN before activating Panic Mode locally."
                }) + fsNote
            )
            .setView(viewLayout)
            .setPositiveButton(if (pinSet) "Change PIN" else "Set PIN") { _, _ ->
                showSetPanicPinDialog()
            }
            .setNegativeButton("Close", null)

        if (pinSet) {
            builder.setNeutralButton("Activate Panic") { _, _ ->
                com.jarvis.assistant.ui.popup.HudDialogBuilder(ctx)
                    .setTitle("Activate Panic Mode?")
                    .setMessage("Locks device overlay until disarmed via owner PIN, strict owner voice, or Telegram 'disarm'. Emergency dialing stays enabled.")
                    .setPositiveButton("Activate") { _, _ ->
                        val (_, msg) = com.jarvis.assistant.panic.PanicController.armLocally(ctx)
                        Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }
        builder.show()
    }

    private fun showSetPanicPinDialog() {
        val ctx = requireContext()
        val input = EditText(ctx).apply {
            hint = "4-12 digits"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD
        }
        com.jarvis.assistant.ui.popup.HudDialogBuilder(ctx)
            .setTitle("Set Owner Panic PIN")
            .setMessage("Stored salted & encrypted locally. Required to disarm Panic Mode on-device (alongside strict owner voice & Telegram).")
            .setView(input)
            .setPositiveButton("Save PIN") { _, _ ->
                val raw = input.text?.toString().orEmpty().trim()
                if (com.jarvis.assistant.panic.PanicPinStore.savePin(ctx, raw)) {
                    Toast.makeText(ctx, "Owner Panic PIN saved.", Toast.LENGTH_SHORT).show()
                    loadUserData()
                } else {
                    Toast.makeText(ctx, "Enter 4 to 12 digits.", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showLanguageDialog() {
        val languages = GeminiConstants.SUPPORTED_LANGUAGES.toTypedArray()
        val currentIndex = languages.indexOfFirst { it.equals(preferences.language, ignoreCase = true) }.let { if (it >= 0) it else 0 }

        com.jarvis.assistant.ui.popup.HudDialogBuilder(requireContext())
            .setTitle("Select Conversation Language")
            .setSingleChoiceItems(languages, currentIndex) { dialog, which ->
                val chosen = languages[which]
                preferences.language = chosen
                binding.tvCurrentLanguage.text = chosen
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showEditNameDialog() {
        val input = EditText(requireContext()).apply {
            setText(preferences.userName.ifBlank { "My King" })
            setSelection(text.length)
        }
        com.jarvis.assistant.ui.popup.HudDialogBuilder(requireContext())
            .setTitle("Operator Name")
            .setMessage("Enter the name ARKITAK should use to address you:")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val newName = input.text.toString().trim()
                if (newName.isNotBlank()) {
                    preferences.userName = newName
                    loadUserData()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }


    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
