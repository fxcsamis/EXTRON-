package com.jarvis.assistant.audio.auth

import android.content.Context
import android.util.Log
import com.jarvis.assistant.audio.OwnerVoiceManager
import com.jarvis.assistant.data.preferences.AppPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

data class TrainingSampleOutcome(
    val acceptedForOwner: Boolean,
    val ownerSampleCount: Int,
    val separatedOtherSpeakerCount: Int,
    val statusMessage: String
)

data class TrainingCompletionResult(
    val completed: Boolean,
    val announcement: String,
    val ownerSampleCount: Int,
    val separatedSpeakerCount: Int
)

/**
 * Persistent voice-controlled enrollment state machine:
 * - Started by "Voice training on"
 * - Survives app close, backgrounding, and phone reboots (stored in SharedPreferences + JSON snapshot)
 * - Isolates secondary / bystander voices during enrollment so ONLY the consistent primary owner cluster
 *   becomes the Owner Voice Profile
 * - Locked on "Voice training done" or "Lock my voice in" with announcement "Voice training complete, My King."
 * - Never allows voice/chat commands to reset or disable Voice Lock (Settings + native auth only)
 */
object VoiceTrainingSessionManager {
    private const val TAG = "VoiceTrainingMgr"
    private const val PREFS = "arkitak_voice_training"
    private const val STATE_FILE = "arkitak_voice_training_state.json"

    private const val K_ACTIVE = "training_active"
    private const val K_STARTED_AT = "training_started_at"
    private const val K_OWNER_SAMPLES = "training_owner_samples"
    private const val K_OTHER_COUNT = "training_other_speaker_count"
    private const val K_OTHER_CENTROIDS = "training_other_centroids"

    const val MIN_SAMPLES_TO_LOCK = 3
    private const val MAX_TRAINING_SAMPLES = 12
    /** Maximum cosine distance from current training owner cluster centroid to still count as owner. */
    private const val INTRA_OWNER_MAX_DISTANCE = 0.58f
    /** Beyond this distance, utterance is unambiguously treated as another speaker & isolated. */
    private const val OTHER_SPEAKER_ISOLATION_DISTANCE = 0.62f

    private fun prefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun stateFile(ctx: Context): File =
        File(ctx.applicationContext.filesDir, STATE_FILE)

    // ------------------------------------------------------------------ Voice Command Matchers

    fun isTrainingStartCommand(rawText: String): Boolean {
        val norm = normalize(rawText)
        return norm in setOf(
            "voice training on",
            "start voice training",
            "turn on voice training",
            "enable voice training",
            "begin voice training",
            "ভয়েস ট্রেনিং অন",
            "ভয়েস ট্রেনিং শুরু করো"
        ) || norm.contains("voice training on") || norm.contains("start voice training")
    }

    fun isTrainingCompleteCommand(rawText: String): Boolean {
        val norm = normalize(rawText)
        return norm.contains("voice training done") ||
            norm.contains("lock my voice in") ||
            norm.contains("complete voice training") ||
            norm.contains("finish voice training") ||
            norm.contains("ভয়েস ট্রেনিং ডান") ||
            norm.contains("ভয়েস লক করে দাও")
    }

    fun isTrainingCancelCommand(rawText: String): Boolean {
        val norm = normalize(rawText)
        return norm.contains("cancel voice training") ||
            norm.contains("stop voice training") ||
            norm.contains("abort voice training") ||
            norm.contains("ভয়েস ট্রেনিং বাতিল")
    }

    /**
     * Strictly matches any spoken/text attempt to reset, remove, or turn off Voice Lock.
     * Always rejected by the voice/chat plane — reset is permitted ONLY inside Settings with OS auth.
     */
    fun isForbiddenResetCommand(rawText: String): Boolean {
        val norm = normalize(rawText)
        val hasTarget = norm.contains("voice lock") || norm.contains("voice profile") ||
            norm.contains("voice auth") || norm.contains("owner voice")
        if (!hasTarget) return false
        return listOf(
            "reset", "disable", "turn off", "off ", "remove", "delete", "clear", "wipe", "unlock", "deactivate"
        ).any { norm.contains(it) } || norm.endsWith(" off")
    }

    // ------------------------------------------------------------------ Lifecycle State

    @Synchronized
    fun isTrainingActive(ctx: Context): Boolean {
        restoreFromBackupFileIfNeeded(ctx)
        return prefs(ctx).getBoolean(K_ACTIVE, false)
    }

    @Synchronized
    fun ownerSampleCount(ctx: Context): Int = loadOwnerSamples(ctx).size

    @Synchronized
    fun separatedOtherSpeakerCount(ctx: Context): Int = prefs(ctx).getInt(K_OTHER_COUNT, 0)

    @Synchronized
    fun startTraining(ctx: Context): String {
        val app = ctx.applicationContext
        val already = isTrainingActive(app)
        if (!already) {
            prefs(app).edit()
                .putBoolean(K_ACTIVE, true)
                .putLong(K_STARTED_AT, System.currentTimeMillis())
                .putString(K_OWNER_SAMPLES, "[]")
                .putInt(K_OTHER_COUNT, 0)
                .putString(K_OTHER_CENTROIDS, "[]")
                .commit()
            persistMirrorFile(app)
            VoiceSecurityNotifier.notify(app, VoiceSecurityEvent.VOICE_TRAINING_STARTED)
        }
        val count = ownerSampleCount(app)
        return if (already) {
            "Voice training mode is already active ($count/$MIN_SAMPLES_TO_LOCK samples collected). Keep speaking naturally, then say \"Voice training done\" or \"Lock my voice in\"."
        } else {
            "Voice training is active. Speak naturally so I can learn your voice. When finished, say \"Voice training done\" or \"Lock my voice in\"."
        }
    }

    @Synchronized
    fun cancelTraining(ctx: Context): String {
        val app = ctx.applicationContext
        clearState(app)
        return "Voice training cancelled. No changes were made to your active Voice Lock profile."
    }

    /**
     * Evaluates an utterance vector + PCM audio while Training Mode is active.
     * Consistent utterances matching the primary training speaker are added to the Owner cluster.
     * Distinct voices (friends, TV, background chatter) are tracked separately and NEVER mixed into
     * the Owner Voice Profile.
     */
    @Synchronized
    fun recordTrainingUtterance(
        ctx: Context,
        vector: FloatArray,
        pcmAudio: ByteArray? = null
    ): TrainingSampleOutcome {
        val app = ctx.applicationContext
        if (!isTrainingActive(app)) {
            return TrainingSampleOutcome(false, 0, 0, "Voice training is not active.")
        }

        if (pcmAudio != null) {
            val features = VoiceAntiSpoofingEngine.extractAcousticFeatures(pcmAudio)
            if (features.rmsEnergy < 0.012f || features.durationMs < 250L) {
                return TrainingSampleOutcome(
                    acceptedForOwner = false,
                    ownerSampleCount = ownerSampleCount(app),
                    separatedOtherSpeakerCount = separatedOtherSpeakerCount(app),
                    statusMessage = "Ignored quiet ambient noise during training; speak clearly near the microphone."
                )
            }
            val spoof = VoiceAntiSpoofingEngine.analyzeLiveAudio(pcmAudio, vector, recordHistory = false)
            if (!spoof.passed) {
                return TrainingSampleOutcome(
                    acceptedForOwner = false,
                    ownerSampleCount = ownerSampleCount(app),
                    separatedOtherSpeakerCount = separatedOtherSpeakerCount(app),
                    statusMessage = "Rejected suspicious or playback audio during training: ${spoof.message}"
                )
            }
        }

        val samples = loadOwnerSamples(app).toMutableList()
        val otherCentroids = loadOtherSpeakerCentroids(app).toMutableList()
        var otherCount = prefs(app).getInt(K_OTHER_COUNT, 0)

        if (samples.isEmpty()) {
            samples.add(vector)
            saveTrainingState(app, samples, otherCount, otherCentroids)
            return TrainingSampleOutcome(
                acceptedForOwner = true,
                ownerSampleCount = samples.size,
                separatedOtherSpeakerCount = otherCount,
                statusMessage = "Captured sample 1 of $MIN_SAMPLES_TO_LOCK."
            )
        }

        val ownerCentroid = OwnerVoiceManager.averageVectors(samples) ?: samples.first()
        val distToOwner = OwnerVoiceManager.calculateCosineDistance(vector, ownerCentroid)
        val closestOtherDist = otherCentroids.minOfOrNull {
            OwnerVoiceManager.calculateCosineDistance(vector, it)
        } ?: 2.0f

        // Strict multi-speaker separation: never allow another voice into the owner buffer
        if (distToOwner > OTHER_SPEAKER_ISOLATION_DISTANCE ||
            (closestOtherDist < distToOwner - 0.08f && distToOwner > 0.45f)
        ) {
            otherCount++
            if (otherCentroids.size < 8 && closestOtherDist > 0.45f) {
                otherCentroids.add(vector)
            }
            saveTrainingState(app, samples, otherCount, otherCentroids)
            Log.w(TAG, "Isolated non-owner speaker sample during training (distToOwner=$distToOwner, count=$otherCount)")
            return TrainingSampleOutcome(
                acceptedForOwner = false,
                ownerSampleCount = samples.size,
                separatedOtherSpeakerCount = otherCount,
                statusMessage = "Detected another voice during training; isolated and kept out of your owner profile."
            )
        }

        if (distToOwner > INTRA_OWNER_MAX_DISTANCE) {
            return TrainingSampleOutcome(
                acceptedForOwner = false,
                ownerSampleCount = samples.size,
                separatedOtherSpeakerCount = otherCount,
                statusMessage = "Sample was borderline (d=${"%.2f".format(Locale.ROOT, distToOwner)}); please speak clearly."
            )
        }

        if (samples.size < MAX_TRAINING_SAMPLES) {
            samples.add(vector)
        } else {
            // Keep first 3 original enrollment anchors untouched; refresh rolling slot
            val slot = MIN_SAMPLES_TO_LOCK + (samples.size % (MAX_TRAINING_SAMPLES - MIN_SAMPLES_TO_LOCK))
            if (slot < samples.size) samples[slot] = vector
        }
        saveTrainingState(app, samples, otherCount, otherCentroids)
        return TrainingSampleOutcome(
            acceptedForOwner = true,
            ownerSampleCount = samples.size,
            separatedOtherSpeakerCount = otherCount,
            statusMessage = "Accepted owner voice sample (${samples.size}/$MIN_SAMPLES_TO_LOCK)."
        )
    }

    /**
     * Completes training on "Voice training done" or "Lock my voice in", creates the immutable
     * original anchor embedding + encrypted SD vault, activates Strict Voice Lock Mode,
     * sends Telegram notifications, and returns "Voice training complete, My King."
     */
    @Synchronized
    fun completeTraining(ctx: Context, appPrefs: AppPreferences): TrainingCompletionResult {
        val app = ctx.applicationContext
        if (!isTrainingActive(app)) {
            return TrainingCompletionResult(
                completed = false,
                announcement = "Voice training mode is not active. Say \"Voice training on\" to begin.",
                ownerSampleCount = 0,
                separatedSpeakerCount = 0
            )
        }

        val samples = loadOwnerSamples(app)
        val otherCount = separatedOtherSpeakerCount(app)
        if (samples.size < MIN_SAMPLES_TO_LOCK) {
            val remaining = MIN_SAMPLES_TO_LOCK - samples.size
            return TrainingCompletionResult(
                completed = false,
                announcement = "Need $remaining more clear voice sample(s) before locking your voice. Keep speaking naturally, My King.",
                ownerSampleCount = samples.size,
                separatedSpeakerCount = otherCount
            )
        }

        val anchor = OwnerVoiceManager.averageVectors(samples)
            ?: return TrainingCompletionResult(false, "Unable to compute voice centroid. Please speak again.", samples.size, otherCount)
        val calibrated = OwnerVoiceManager.calibrate(samples) ?: OwnerVoiceManager.DEFAULT_THRESHOLD
        val deviceHash = VoiceCryptoStore.computeDeviceBindingHash(app)
        val nextEpoch = maxOf(VoiceCryptoStore.activeEpoch(app), VoiceCryptoStore.revokedEpoch(app)) + 1L

        val ownerIdentity = VoiceIdentityProfile(
            identityId = "owner_primary",
            displayName = appPrefs.userName.ifBlank { "My King" },
            role = VoiceRole.PRIMARY_OWNER,
            permissions = VoicePermissionPolicy.PRIMARY_OWNER_PERMISSIONS,
            anchorEmbedding = anchor,
            adaptedEmbedding = anchor.copyOf(),
            enrolledSamples = samples,
            learnedSamples = emptyList(),
            calibratedThreshold = calibrated,
            deviceIdHash = deviceHash,
            epoch = nextEpoch
        )

        val existingCards = VoiceCryptoStore.loadVerifiedVault(app)?.authorizedCards ?: VoiceCryptoStore.getRegisteredCards(app)
        val vault = VoiceIdentityVault(
            primaryOwner = ownerIdentity,
            authorizedCards = existingCards,
            epoch = nextEpoch
        )
        VoiceCryptoStore.saveVault(app, vault, appPrefs, autoRegisterMountedSd = true)
        clearState(app)

        VoiceSecurityNotifier.notify(app, VoiceSecurityEvent.VOICE_TRAINING_COMPLETE)
        VoiceSecurityNotifier.notify(app, VoiceSecurityEvent.VOICE_LOCK_ACTIVATED, "Strict Owner Voice Lock active.")
        return TrainingCompletionResult(
            completed = true,
            announcement = VoiceSecurityNotifier.MSG_TRAINING_COMPLETE,
            ownerSampleCount = samples.size,
            separatedSpeakerCount = otherCount
        )
    }

    // ------------------------------------------------------------------ persistence helpers

    private fun loadOwnerSamples(ctx: Context): List<FloatArray> =
        VoiceIdentityProfile.jsonToVectorList(
            runCatching { JSONArray(prefs(ctx).getString(K_OWNER_SAMPLES, "[]")) }.getOrNull()
        )

    private fun loadOtherSpeakerCentroids(ctx: Context): List<FloatArray> =
        VoiceIdentityProfile.jsonToVectorList(
            runCatching { JSONArray(prefs(ctx).getString(K_OTHER_CENTROIDS, "[]")) }.getOrNull()
        )

    private fun saveTrainingState(
        ctx: Context,
        ownerSamples: List<FloatArray>,
        otherCount: Int,
        otherCentroids: List<FloatArray>
    ) {
        prefs(ctx).edit()
            .putString(K_OWNER_SAMPLES, VoiceIdentityProfile.vectorListToJson(ownerSamples).toString())
            .putInt(K_OTHER_COUNT, otherCount)
            .putString(K_OTHER_CENTROIDS, VoiceIdentityProfile.vectorListToJson(otherCentroids).toString())
            .commit()
        persistMirrorFile(ctx)
    }

    private fun persistMirrorFile(ctx: Context) {
        try {
            val p = prefs(ctx)
            val obj = JSONObject()
                .put("active", p.getBoolean(K_ACTIVE, false))
                .put("startedAt", p.getLong(K_STARTED_AT, 0L))
                .put("ownerSamples", JSONArray(p.getString(K_OWNER_SAMPLES, "[]")))
                .put("otherCount", p.getInt(K_OTHER_COUNT, 0))
                .put("otherCentroids", JSONArray(p.getString(K_OTHER_CENTROIDS, "[]")))
            stateFile(ctx).writeText(obj.toString(), Charsets.UTF_8)
        } catch (e: Exception) {
            Log.w(TAG, "Failed writing training state mirror: ${e.message}")
        }
    }

    private fun restoreFromBackupFileIfNeeded(ctx: Context) {
        val p = prefs(ctx)
        if (p.contains(K_ACTIVE)) return
        val f = stateFile(ctx)
        if (!f.exists()) return
        try {
            val obj = JSONObject(f.readText(Charsets.UTF_8))
            p.edit()
                .putBoolean(K_ACTIVE, obj.optBoolean("active", false))
                .putLong(K_STARTED_AT, obj.optLong("startedAt", 0L))
                .putString(K_OWNER_SAMPLES, obj.optJSONArray("ownerSamples")?.toString() ?: "[]")
                .putInt(K_OTHER_COUNT, obj.optInt("otherCount", 0))
                .putString(K_OTHER_CENTROIDS, obj.optJSONArray("otherCentroids")?.toString() ?: "[]")
                .commit()
        } catch (_: Exception) {}
    }

    private fun clearState(ctx: Context) {
        prefs(ctx).edit()
            .putBoolean(K_ACTIVE, false)
            .remove(K_STARTED_AT)
            .remove(K_OWNER_SAMPLES)
            .remove(K_OTHER_COUNT)
            .remove(K_OTHER_CENTROIDS)
            .commit()
        try { stateFile(ctx).delete() } catch (_: Exception) {}
    }

    private fun normalize(raw: String): String =
        raw.lowercase(Locale.ROOT).replace(Regex("[.,!?\"'`]+"), " ").replace(Regex("\\s+"), " ").trim()
}
