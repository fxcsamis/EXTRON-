package com.jarvis.assistant.ui.voice

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.R
import com.jarvis.assistant.audio.OwnerVoiceManager
import com.jarvis.assistant.audio.VoskModelManager
import com.jarvis.assistant.databinding.ActivityVoiceEnrollmentBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.util.Locale

class VoiceEnrollmentActivity : AppCompatActivity() {

    private lateinit var binding: ActivityVoiceEnrollmentBinding
    private val preferences by lazy { JarvisApp.instance.preferences }

    private val samplePrompts = listOf(
        "\"Hey ARKITAK, wake up\"",
        "\"ARKITAK, turn on the flashlight\"",
        "\"ARKITAK, what is the weather today?\""
    )

    private val recordedVectors = mutableListOf<FloatArray>()
    private var currentSampleIndex = 0

    private var isRecording = false
    private var isTesting = false
    private var updatingSwitchUi = false
    private var recordingJob: Job? = null
    private var audioRecord: AudioRecord? = null
    private val recordingBuffer = ByteArrayOutputStream()
    private var pendingAuthCallback: ((Boolean, String) -> Unit)? = null

    private val keyguardLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val cb = pendingAuthCallback
        pendingAuthCallback = null
        if (result.resultCode == RESULT_OK) {
            cb?.invoke(true, "Device credential verified.")
        } else {
            cb?.invoke(false, "Authentication cancelled.")
        }
    }

    private val requestAudioLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            com.jarvis.assistant.ui.popup.HudPopup.toast(this, "Microphone permission required for voice enrollment", long = true)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        com.jarvis.assistant.util.ThemeManager.applyTheme(this)
        super.onCreate(savedInstanceState)
        binding = ActivityVoiceEnrollmentBinding.inflate(layoutInflater)
        setContentView(binding.root)
        com.jarvis.assistant.util.ThemeManager.applyDynamicBackground(binding.root)

        binding.btnBack.setOnClickListener { finish() }

        // Trigger Vosk initialization in background if not already started
        VoskModelManager.init(applicationContext, lifecycleScope)

        setupUI()
        setupListeners()
        checkPermissions()
    }

    private fun checkPermissions() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestAudioLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun setupUI() {
        val lockExpected = com.jarvis.assistant.audio.auth.VoiceCryptoStore.isVoiceLockExpected(this)
        val health = com.jarvis.assistant.audio.auth.SdCardStateMonitor.checkStorageHealth(this, preferences, triggeredByRemovalEvent = false)
        val hasProfile = preferences.hasOwnerVoiceProfile()
        val isUsable = if (lockExpected) {
            health == com.jarvis.assistant.audio.auth.VoiceStorageHealth.ACTIVE_VERIFIED && preferences.isOwnerVoiceEnabled && hasProfile
        } else {
            preferences.isOwnerVoiceEnabled && hasProfile
        }

        updatingSwitchUi = true
        binding.switchOwnerOnly.isChecked = isUsable
        binding.switchOwnerOnly.isEnabled = hasProfile
        updatingSwitchUi = false

        when {
            lockExpected && health != com.jarvis.assistant.audio.auth.VoiceStorageHealth.ACTIVE_VERIFIED -> {
                binding.tvEnrollmentStatus.text = "VOICE LOCK: INACTIVE (SD UNAVAILABLE)"
                binding.tvEnrollmentStatus.setTextColor(getColor(R.color.status_red))
                binding.tvStatusDescription.text = com.jarvis.assistant.audio.auth.VoiceSecurityNotifier.MSG_PROFILE_UNAVAILABLE
            }
            hasProfile -> {
                binding.tvEnrollmentStatus.text = if (isUsable) "OWNER VOICE: ACTIVE" else "OWNER VOICE: PAUSED"
                binding.tvEnrollmentStatus.setTextColor(getColor(if (isUsable) R.color.primary_cyan else R.color.text_secondary))
                binding.tvStatusDescription.text = "ARKITAK is calibrated to your voice. Encrypted vector vault is bound to this phone; strangers and spoof playback are blocked."
                binding.viewStatusDot.setBackgroundResource(R.drawable.circle_cyan)
            }
            else -> {
                binding.tvEnrollmentStatus.text = "OWNER VOICE: NOT ENROLLED"
                binding.tvEnrollmentStatus.setTextColor(getColor(R.color.status_amber))
                binding.tvStatusDescription.text = "Enroll 3 voice samples below or say \"Voice training on\". Once saved, ARKITAK will respond ONLY to you."
            }
        }

        val cards = com.jarvis.assistant.audio.auth.VoiceCryptoStore.getRegisteredCards(this)
        val mountedSdDirs = com.jarvis.assistant.audio.auth.VoiceCryptoStore.discoverRemovableSdVoiceDirs(this)
        binding.tvSdStorageStatus.text = when (health) {
            com.jarvis.assistant.audio.auth.VoiceStorageHealth.ACTIVE_VERIFIED ->
                if (mountedSdDirs.isNotEmpty()) "SD Vault: VERIFIED & MOUNTED (${cards.size}/3 cards)"
                else "Vault: DEVICE-KEYSTORE ACTIVE (Insert SD card to add hardware backup)"
            com.jarvis.assistant.audio.auth.VoiceStorageHealth.UNAVAILABLE_SD_REMOVED ->
                "SD Vault: REMOVED — Voice Lock INACTIVE"
            com.jarvis.assistant.audio.auth.VoiceStorageHealth.UNAVAILABLE_FOREIGN_DEVICE ->
                "SD Vault: REJECTED — Bound to a different phone"
            com.jarvis.assistant.audio.auth.VoiceStorageHealth.UNAVAILABLE_CORRUPTED_OR_TAMPERED ->
                "SD Vault: CORRUPTED OR TAMPERED — Profile unavailable"
            com.jarvis.assistant.audio.auth.VoiceStorageHealth.INACTIVE_NOT_ENROLLED ->
                if (mountedSdDirs.isNotEmpty()) "SD Card Ready (${mountedSdDirs.size} detected) • Not yet locked"
                else "No removable SD card detected"
        }
        binding.tvBackupCardsSummary.text = if (cards.isEmpty()) {
            "Registered Backup Cards: 0 / ${com.jarvis.assistant.audio.auth.VoiceCryptoStore.MAX_BACKUP_CARDS} (AES-256-GCM + HMAC-SHA256)"
        } else {
            val labels = cards.joinToString(", ") { it.label }
            "Registered Backup Cards: ${cards.size} / ${com.jarvis.assistant.audio.auth.VoiceCryptoStore.MAX_BACKUP_CARDS} ($labels) • Tap to manage"
        }

        // Sensitivity
        val threshold = preferences.ownerVoiceThreshold
        when {
            threshold <= OwnerVoiceManager.STRICT_THRESHOLD + 0.02f -> binding.rbStrict.isChecked = true
            threshold >= OwnerVoiceManager.RELAXED_THRESHOLD - 0.02f -> binding.rbRelaxed.isChecked = true
            else -> binding.rbBalanced.isChecked = true
        }

        updateEnrollmentStepUI()
    }

    private fun updateEnrollmentStepUI() {
        if (currentSampleIndex < samplePrompts.size) {
            binding.tvStepIndicator.text = "TRAIN STEP ${currentSampleIndex + 1} OF 3"
            binding.tvPromptPhrase.text = samplePrompts[currentSampleIndex]
            binding.btnRecordSample.text = "TAP & SPEAK PHRASE"
            binding.tvRecordFeedback.text = "Tap to start recording sample ${currentSampleIndex + 1}"
        } else {
            binding.tvStepIndicator.text = "ENROLLMENT COMPLETE"
            binding.tvPromptPhrase.text = "All 3 samples registered!"
            binding.btnRecordSample.text = "RE-RECORD SAMPLES"
            binding.tvRecordFeedback.text = "Owner voice profile is active and secured."
        }

        // Dot indicators
        val tvAccent = android.util.TypedValue()
        theme.resolveAttribute(R.attr.themeAccent, tvAccent, true)
        val accentColor = if (tvAccent.data != 0) tvAccent.data else ContextCompat.getColor(this, R.color.primary_cyan)

        val tvMuted = android.util.TypedValue()
        theme.resolveAttribute(R.attr.themeTextMuted, tvMuted, true)
        val mutedColor = if (tvMuted.data != 0) tvMuted.data else ContextCompat.getColor(this, R.color.text_muted)

        val greenColor = ContextCompat.getColor(this, R.color.status_green)

        binding.tvStep1Dot.setTextColor(if (recordedVectors.size >= 1) greenColor else if (currentSampleIndex == 0) accentColor else mutedColor)
        binding.tvStep2Dot.setTextColor(if (recordedVectors.size >= 2) greenColor else if (currentSampleIndex == 1) accentColor else mutedColor)
        binding.tvStep3Dot.setTextColor(if (recordedVectors.size >= 3) greenColor else if (currentSampleIndex == 2) accentColor else mutedColor)
    }

    private fun setupListeners() {
        binding.switchOwnerOnly.setOnCheckedChangeListener { _, isChecked ->
            if (updatingSwitchUi) return@setOnCheckedChangeListener
            if (!isChecked && com.jarvis.assistant.audio.auth.VoiceCryptoStore.isVoiceLockExpected(this)) {
                updatingSwitchUi = true
                binding.switchOwnerOnly.isChecked = true
                updatingSwitchUi = false
                NativeAuthHelper.authenticateOwner(
                    activity = this,
                    title = "Pause Voice Lock",
                    subtitle = "Confirm device PIN, pattern, or biometric to pause Owner Voice Lock",
                    keyguardLauncher = keyguardLauncher,
                    pendingCallbackSlot = { cb -> pendingAuthCallback = cb }
                ) { ok, msg ->
                    if (ok) {
                        preferences.isOwnerVoiceEnabled = false
                        setupUI()
                    } else {
                        com.jarvis.assistant.ui.popup.HudPopup.toast(this, msg, long = true)
                    }
                }
                return@setOnCheckedChangeListener
            }
            preferences.isOwnerVoiceEnabled = isChecked
            setupUI()
        }

        binding.btnRecordSample.setOnClickListener {
            if (isRecording) {
                stopRecordingSample()
            } else {
                val restartEnrollment = currentSampleIndex >= samplePrompts.size || preferences.hasOwnerVoiceProfile()
                if (restartEnrollment && com.jarvis.assistant.audio.auth.VoiceCryptoStore.isVoiceLockExpected(this) && recordedVectors.isEmpty()) {
                    NativeAuthHelper.authenticateOwner(
                        activity = this,
                        title = "Re-calibrate Owner Voice",
                        subtitle = "Verify device credential before re-recording your Owner Voice Profile",
                        keyguardLauncher = keyguardLauncher,
                        pendingCallbackSlot = { cb -> pendingAuthCallback = cb }
                    ) { ok, msg ->
                        if (ok) {
                            recordedVectors.clear()
                            currentSampleIndex = 0
                            updateEnrollmentStepUI()
                            startRecordingSample()
                        } else {
                            com.jarvis.assistant.ui.popup.HudPopup.toast(this, msg, long = true)
                        }
                    }
                } else {
                    if (currentSampleIndex >= samplePrompts.size) {
                        recordedVectors.clear()
                        currentSampleIndex = 0
                        updateEnrollmentStepUI()
                    }
                    startRecordingSample()
                }
            }
        }

        binding.btnTestVoice.setOnClickListener {
            if (isTesting) {
                stopTestingVoice()
            } else {
                startTestingVoice()
            }
        }

        binding.rgSensitivity.setOnCheckedChangeListener { _, checkedId ->
            when (checkedId) {
                R.id.rbStrict -> preferences.ownerVoiceThreshold = OwnerVoiceManager.STRICT_THRESHOLD
                R.id.rbBalanced -> preferences.ownerVoiceThreshold = OwnerVoiceManager.DEFAULT_THRESHOLD
                R.id.rbRelaxed -> preferences.ownerVoiceThreshold = OwnerVoiceManager.RELAXED_THRESHOLD
            }
            com.jarvis.assistant.ui.popup.HudPopup.toast(this, "Sensitivity updated")
        }

        binding.btnRegisterBackupCard.setOnClickListener {
            if (com.jarvis.assistant.audio.auth.VoiceCryptoStore.loadVerifiedVault(this) == null) {
                com.jarvis.assistant.ui.popup.HudPopup.toast(this, "Enroll and lock an Owner Voice Profile first.", long = true)
                return@setOnClickListener
            }
            val dirs = com.jarvis.assistant.audio.auth.VoiceCryptoStore.discoverRemovableSdVoiceDirs(this)
            if (dirs.isEmpty()) {
                com.jarvis.assistant.ui.popup.HudPopup.toast(
                    this,
                    "No removable SD card detected. Insert a microSD card (and grant All Files access in Permissions) to register a backup card.",
                    long = true
                )
                return@setOnClickListener
            }
            NativeAuthHelper.authenticateOwner(
                activity = this,
                title = "Register Backup SD Card",
                subtitle = "Confirm device PIN, pattern, or biometric to register this SD card",
                keyguardLauncher = keyguardLauncher,
                pendingCallbackSlot = { cb -> pendingAuthCallback = cb }
            ) { ok, msg ->
                if (!ok) {
                    com.jarvis.assistant.ui.popup.HudPopup.toast(this, msg, long = true)
                    return@authenticateOwner
                }
                val targetDir = dirs.first()
                val nextNum = com.jarvis.assistant.audio.auth.VoiceCryptoStore.getRegisteredCards(this).size + 1
                val (regOk, regMsg) = com.jarvis.assistant.audio.auth.VoiceCryptoStore.registerBackupCard(
                    ctx = this,
                    sdVoiceDir = targetDir,
                    label = "Backup SD #$nextNum",
                    prefs = preferences,
                    nativeAuthenticated = true
                )
                com.jarvis.assistant.ui.popup.HudPopup.toast(this, regMsg, long = true)
                if (regOk) setupUI()
            }
        }

        binding.btnVerifyRestoreSd.setOnClickListener {
            val outcome = com.jarvis.assistant.audio.auth.VoiceCryptoStore.tryRestoreAuthorizedProfile(this, preferences)
            com.jarvis.assistant.ui.popup.HudPopup.toast(this, outcome.message, long = true)
            setupUI()
        }

        binding.tvBackupCardsSummary.setOnClickListener {
            val cards = com.jarvis.assistant.audio.auth.VoiceCryptoStore.getRegisteredCards(this)
            if (cards.isEmpty()) return@setOnClickListener
            val labels = cards.map { "${it.label} (${it.cardId.take(8)})" }.toTypedArray()
            MaterialAlertDialogBuilder(this)
                .setTitle("Manage Registered Backup Cards")
                .setItems(labels) { _, which ->
                    val chosen = cards.getOrNull(which) ?: return@setItems
                    NativeAuthHelper.authenticateOwner(
                        activity = this,
                        title = "Remove Backup SD Card",
                        subtitle = "Confirm device PIN, pattern, or biometric to remove ${chosen.label}",
                        keyguardLauncher = keyguardLauncher,
                        pendingCallbackSlot = { cb -> pendingAuthCallback = cb }
                    ) { ok, msg ->
                        if (!ok) {
                            com.jarvis.assistant.ui.popup.HudPopup.toast(this, msg, long = true)
                            return@authenticateOwner
                        }
                        val (remOk, remMsg) = com.jarvis.assistant.audio.auth.VoiceCryptoStore.removeBackupCard(
                            ctx = this,
                            cardId = chosen.cardId,
                            prefs = preferences,
                            nativeAuthenticated = true
                        )
                        com.jarvis.assistant.ui.popup.HudPopup.toast(this, remMsg, long = true)
                        if (remOk) setupUI()
                    }
                }
                .setNegativeButton("CLOSE", null)
                .show()
        }

        binding.btnClearProfile.setOnClickListener {
            NativeAuthHelper.authenticateOwner(
                activity = this,
                title = "Reset Voice Lock",
                subtitle = "Native PIN, pattern, password, or biometric authentication is required to reset Voice Lock",
                keyguardLauncher = keyguardLauncher,
                pendingCallbackSlot = { cb -> pendingAuthCallback = cb }
            ) { ok, msg ->
                if (!ok) {
                    com.jarvis.assistant.ui.popup.HudPopup.toast(this, msg, long = true)
                    return@authenticateOwner
                }
                com.jarvis.assistant.ui.popup.HudDialogBuilder(this)
                    .setTitle("Confirm Voice Lock Reset")
                    .setMessage("This will revoke encrypted voice keys on this device and any mounted registered SD cards. Voice Auth will remain inactive until re-enrolled.")
                    .setPositiveButton("RESET NOW") { _, _ ->
                        val (resetOk, resetMsg) = com.jarvis.assistant.audio.auth.VoiceCryptoStore.resetVoiceLockWithNativeAuth(
                            ctx = this,
                            prefs = preferences,
                            nativeAuthenticated = true
                        )
                        recordedVectors.clear()
                        currentSampleIndex = 0
                        setupUI()
                        com.jarvis.assistant.ui.popup.HudPopup.toast(this, resetMsg, long = resetOk)
                    }
                    .setNegativeButton("CANCEL", null)
                    .show()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startRecordingSample() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            checkPermissions()
            return
        }

        isRecording = true
        binding.btnRecordSample.text = "STOP & PROCESS"
        binding.btnRecordSample.setBackgroundColor(getColor(R.color.status_amber))
        binding.tvRecordFeedback.text = "Listening... Speak the phrase above now!"

        startAudioCapture { pcmChunk ->
            recordingBuffer.write(pcmChunk)
        }
    }

    private fun stopRecordingSample() {
        isRecording = false
        stopAudioCapture()

        val pcmAudio = recordingBuffer.toByteArray()
        recordingBuffer.reset()

        if (pcmAudio.size < 16000 * 2 * 0.4) {
            binding.btnRecordSample.isEnabled = true
            binding.btnRecordSample.setBackgroundColor(getColor(R.color.primary_cyan))
            binding.tvRecordFeedback.text = "Recording was too short. Please speak the full phrase and tap Stop."
            binding.btnRecordSample.text = "RETRY SAMPLE ${currentSampleIndex + 1}"
            return
        }

        binding.btnRecordSample.isEnabled = false
        binding.tvRecordFeedback.text = "Analyzing vocal acoustic signature..."

        lifecycleScope.launch(Dispatchers.Default) {
            val vector = OwnerVoiceManager.extractSpeakerVector(pcmAudio)
            val spoof = if (pcmAudio.size >= 6400) {
                com.jarvis.assistant.audio.auth.VoiceAntiSpoofingEngine.analyzeLiveAudio(pcmAudio, vector, recordHistory = false)
            } else null

            withContext(Dispatchers.Main) {
                binding.btnRecordSample.isEnabled = true
                binding.btnRecordSample.setBackgroundColor(getColor(R.color.primary_cyan))

                if (spoof != null && !spoof.passed) {
                    binding.tvRecordFeedback.text = "Sample rejected (${spoof.message}). Speak live into the microphone."
                    binding.btnRecordSample.text = "RETRY SAMPLE ${currentSampleIndex + 1}"
                    return@withContext
                }

                if (vector != null && vector.isNotEmpty()) {
                    // Multi-speaker check even in manual UI enrollment: ensure all 3 samples match the same voice
                    if (recordedVectors.isNotEmpty()) {
                        val anchor = OwnerVoiceManager.averageVectors(recordedVectors) ?: recordedVectors.first()
                        val d = OwnerVoiceManager.calculateCosineDistance(vector, anchor)
                        if (d > 0.65f) {
                            binding.tvRecordFeedback.text = "Voice sounded like another person (d=${String.format(Locale.ROOT, "%.2f", d)}). Please keep the same speaker."
                            binding.btnRecordSample.text = "RETRY SAMPLE ${currentSampleIndex + 1}"
                            return@withContext
                        }
                    }

                    recordedVectors.add(vector)
                    currentSampleIndex++

                    if (currentSampleIndex >= samplePrompts.size) {
                        val masterProfile = OwnerVoiceManager.averageVectors(recordedVectors)
                        if (masterProfile != null) {
                            val calibrated = OwnerVoiceManager.calibrate(recordedVectors) ?: OwnerVoiceManager.DEFAULT_THRESHOLD
                            val deviceHash = com.jarvis.assistant.audio.auth.VoiceCryptoStore.computeDeviceBindingHash(this@VoiceEnrollmentActivity)
                            val nextEpoch = maxOf(
                                com.jarvis.assistant.audio.auth.VoiceCryptoStore.activeEpoch(this@VoiceEnrollmentActivity),
                                com.jarvis.assistant.audio.auth.VoiceCryptoStore.revokedEpoch(this@VoiceEnrollmentActivity)
                            ) + 1L
                            val ownerProfile = com.jarvis.assistant.audio.auth.VoiceIdentityProfile(
                                identityId = "owner_primary",
                                displayName = preferences.userName.ifBlank { "My King" },
                                role = com.jarvis.assistant.audio.auth.VoiceRole.PRIMARY_OWNER,
                                permissions = com.jarvis.assistant.audio.auth.VoicePermissionPolicy.PRIMARY_OWNER_PERMISSIONS,
                                anchorEmbedding = masterProfile,
                                adaptedEmbedding = masterProfile.copyOf(),
                                enrolledSamples = recordedVectors.toList(),
                                learnedSamples = emptyList(),
                                calibratedThreshold = calibrated,
                                deviceIdHash = deviceHash,
                                epoch = nextEpoch
                            )
                            val existingCards = com.jarvis.assistant.audio.auth.VoiceCryptoStore.getRegisteredCards(this@VoiceEnrollmentActivity)
                            val vault = com.jarvis.assistant.audio.auth.VoiceIdentityVault(
                                primaryOwner = ownerProfile,
                                authorizedCards = existingCards,
                                epoch = nextEpoch
                            )
                            com.jarvis.assistant.audio.auth.VoiceCryptoStore.saveVault(
                                this@VoiceEnrollmentActivity,
                                vault,
                                preferences,
                                autoRegisterMountedSd = true
                            )
                            com.jarvis.assistant.audio.auth.VoiceSecurityNotifier.notify(
                                this@VoiceEnrollmentActivity,
                                com.jarvis.assistant.audio.auth.VoiceSecurityEvent.VOICE_LOCK_ACTIVATED,
                                "Enrolled manually."
                            )
                            com.jarvis.assistant.ui.popup.HudPopup.toast(this@VoiceEnrollmentActivity, "Encrypted Voice Lock active!", long = true)
                            setupUI()
                        } else {
                            com.jarvis.assistant.ui.popup.HudPopup.toast(this@VoiceEnrollmentActivity, "Failed to average voice vectors. Please retry.")
                        }
                    } else {
                        com.jarvis.assistant.ui.popup.HudPopup.toast(this@VoiceEnrollmentActivity, "Sample $currentSampleIndex saved! Say next phrase.")
                        updateEnrollmentStepUI()
                    }
                } else {
                    binding.tvRecordFeedback.text = "Could not detect clear speech. Please speak louder and retry."
                    binding.btnRecordSample.text = "RETRY SAMPLE ${currentSampleIndex + 1}"
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startTestingVoice() {
        if (!preferences.hasOwnerVoiceProfile()) {
            com.jarvis.assistant.ui.popup.HudPopup.toast(this, "Please enroll your voice samples first!")
            return
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            checkPermissions()
            return
        }

        isTesting = true
        binding.btnTestVoice.text = "STOP & VERIFY NOW"
        val amberColor = ContextCompat.getColor(this, R.color.status_amber)
        binding.btnTestVoice.setTextColor(amberColor)
        binding.btnTestVoice.strokeColor = android.content.res.ColorStateList.valueOf(amberColor)
        binding.layoutTestResult.visibility = View.GONE

        startAudioCapture { pcmChunk ->
            recordingBuffer.write(pcmChunk)
        }
    }

    private fun stopTestingVoice() {
        isTesting = false
        stopAudioCapture()

        val pcmAudio = recordingBuffer.toByteArray()
        recordingBuffer.reset()

        binding.btnTestVoice.text = "TEST VOICE MATCH (SPEAK NOW)"
        val tvAccent = android.util.TypedValue()
        theme.resolveAttribute(R.attr.themeAccent, tvAccent, true)
        val accentColor = if (tvAccent.data != 0) tvAccent.data else ContextCompat.getColor(this, R.color.primary_cyan)
        binding.btnTestVoice.setTextColor(accentColor)
        binding.btnTestVoice.strokeColor = android.content.res.ColorStateList.valueOf(accentColor)

        if (pcmAudio.size < 16000 * 2 * 0.4) {
            binding.layoutTestResult.visibility = View.VISIBLE
            binding.tvTestVerdict.text = "RECORDING TOO SHORT"
            binding.tvTestVerdict.setTextColor(getColor(R.color.status_amber))
            binding.tvTestDetails.text = "Please speak a full sentence (at least 1-2 seconds) to verify voice match."
            return
        }

        binding.btnTestVoice.isEnabled = false

        lifecycleScope.launch(Dispatchers.Default) {
            val result = OwnerVoiceManager.verifySpeakerAudio(pcmAudio, preferences, wake = false, ctx = this@VoiceEnrollmentActivity)

            withContext(Dispatchers.Main) {
                binding.btnTestVoice.isEnabled = true
                binding.layoutTestResult.visibility = View.VISIBLE

                if (result.isMatch) {
                    binding.tvTestVerdict.text = "VERIFIED: OWNER (${result.similarityPercent}% MATCH)"
                    binding.tvTestVerdict.setTextColor(getColor(R.color.status_green))
                    binding.tvTestDetails.text = "Voice matched! ARKITAK will accept commands. (Distance: ${String.format(Locale.ROOT, "%.2f", result.distance)}, Threshold: ${result.threshold})"
                } else {
                    binding.tvTestVerdict.text = if (result.verdict == com.jarvis.assistant.audio.VoiceVerdict.UNSURE) "NOT SURE: BORDERLINE (${result.similarityPercent}% MATCH)" else "REJECTED: UNKNOWN VOICE (${result.similarityPercent}% MATCH)"
                    binding.tvTestVerdict.setTextColor(getColor(R.color.status_red))
                    binding.tvTestDetails.text = "Non-owner voice detected! ARKITAK will ignore. (Distance: ${String.format(Locale.ROOT, "%.2f", result.distance)}, Threshold: ${result.threshold})"
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startAudioCapture(onChunk: (ByteArray) -> Unit) {
        stopAudioCapture()
        recordingBuffer.reset()

        recordingJob = lifecycleScope.launch(Dispatchers.IO) {
            val sampleRate = 16000
            val channelConfig = AudioFormat.CHANNEL_IN_MONO
            val audioFormat = AudioFormat.ENCODING_PCM_16BIT
            val minBufSize = AudioRecord.getMinBufferSize(sampleRate, channelConfig, audioFormat)
            val bufferSize = maxOf(minBufSize * 2, 32000)

            try {
                val record = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    sampleRate,
                    channelConfig,
                    audioFormat,
                    bufferSize
                )

                if (record.state != AudioRecord.STATE_INITIALIZED) {
                    record.release()
                    return@launch
                }

                record.startRecording()
                audioRecord = record

                val chunk = ByteArray(640) // 20ms chunk at 16kHz 16-bit
                while (isActive) {
                    val read = record.read(chunk, 0, chunk.size)
                    if (read > 0) {
                        onChunk(chunk.copyOf(read))
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
            } finally {
                try {
                    audioRecord?.stop()
                    audioRecord?.release()
                } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("VoiceEnrollmentActivity", e) }
                audioRecord = null
            }
        }
    }

    private fun stopAudioCapture() {
        recordingJob?.cancel()
        recordingJob = null
        try {
            audioRecord?.stop()
            audioRecord?.release()
        } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("VoiceEnrollmentActivity", e) }
        audioRecord = null
    }

    override fun onDestroy() {
        stopAudioCapture()
        super.onDestroy()
    }
}
