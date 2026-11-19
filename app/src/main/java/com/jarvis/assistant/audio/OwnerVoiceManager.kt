package com.jarvis.assistant.audio

import android.util.Log
import com.jarvis.assistant.data.preferences.AppPreferences
import org.json.JSONObject
import org.vosk.Recognizer
import kotlin.math.sqrt

/** OWNER = it is the owner. UNKNOWN = a different person. UNSURE = borderline / too little audio to decide. */
enum class VoiceVerdict { OWNER, UNSURE, UNKNOWN }

data class VoiceMatchResult(
    val isMatch: Boolean,
    val distance: Float,
    val similarityPercent: Int,
    val threshold: Float,
    val hasExtractedVector: Boolean = true,
    val verdict: VoiceVerdict = if (isMatch) VoiceVerdict.OWNER else VoiceVerdict.UNKNOWN,
    /** How many audio windows were scored (1 = the whole utterance only). */
    val windows: Int = 1,
    /** The speaker vector of the whole utterance (used to teach the owner profile). */
    val vector: FloatArray? = null,
    val spoofRejected: Boolean = false,
    val spoofMessage: String? = null
)

object OwnerVoiceManager {
    private const val TAG = "OwnerVoiceManager"

    // Vosk/Kaldi 128-d x-vector cosine distance thresholds.
    // For identical speaker across mobile recordings with varying distance/pitch,
    // cosine distance (1.0 - cosSim) ranges between 0.40 and 0.68.
    // Completely different speakers typically measure 0.85 to 1.30+.
    const val DEFAULT_THRESHOLD = 0.70f   // Balanced default. No voice check is ever 100%: sensitive tools use the stricter gate in the service
    const val STRICT_THRESHOLD = 0.62f    // Strict: high security
    const val RELAXED_THRESHOLD = 0.78f   // Relaxed: tolerant of noisy environments

    /** After the owner spoke, a very short or borderline utterance is still accepted for this long. */
    const val LEASE_MS = 20_000L
    /** Distances up to threshold + this are "borderline" (UNSURE) instead of "stranger". */
    const val UNSURE_MARGIN = 0.07f
    /** The wake word is only ~0.5 s of audio, so its speaker vector is noisier: allow this much extra distance. */
    const val WAKE_RELAX = 0.08f
    /** A voice further than threshold + this is a CONFIDENT stranger (only then ARKITAK says "you are not my owner"). */
    const val CONFIDENT_STRANGER_MARGIN = 0.10f
    private const val MAX_SAMPLES = 16
    @Volatile private var lastAdaptAt = 0L
    private var adaptCursor = 0
    @Volatile private var cachedAppContext: android.content.Context? = null

    fun recordAppContext(ctx: android.content.Context?) {
        if (ctx != null) cachedAppContext = ctx.applicationContext
    }

    internal fun clearAppContextForTest() {
        cachedAppContext = null
    }

    /**
     * Calculates the cosine distance between two speaker embedding vectors:
     * distance = 1.0 - (dot(v1, v2) / (norm(v1) * norm(v2)))
     * Range is [0.0, 2.0]. Lower values indicate identical vocal characteristics.
     */
    fun calculateCosineDistance(v1: FloatArray, v2: FloatArray): Float {
        if (v1.isEmpty() || v2.isEmpty() || v1.size != v2.size) return 1.0f

        var dot = 0.0
        var norm1 = 0.0
        var norm2 = 0.0

        for (i in v1.indices) {
            val a = v1[i].toDouble()
            val b = v2[i].toDouble()
            dot += a * b
            norm1 += a * a
            norm2 += b * b
        }

        if (norm1 <= 0.0 || norm2 <= 0.0) return 1.0f

        val cosSim = (dot / (sqrt(norm1) * sqrt(norm2))).coerceIn(-1.0, 1.0)
        return (1.0 - cosSim).toFloat().coerceIn(0.0f, 2.0f)
    }

    /**
     * Converts a cosine distance to a human-friendly similarity percentage [0..100].
     */
    fun distanceToSimilarityPercent(distance: Float): Int {
        val sim = (1.0f - (distance / 1.35f)) * 100f
        return sim.toInt().coerceIn(0, 100)
    }

    /**
     * Computes the centroid (normalized average) of multiple speaker sample embeddings.
     */
    fun averageVectors(vectors: List<FloatArray>): FloatArray? {
        if (vectors.isEmpty()) return null
        val dim = vectors[0].size
        val avg = FloatArray(dim)

        for (vec in vectors) {
            if (vec.size != dim) continue
            for (i in 0 until dim) {
                avg[i] += vec[i]
            }
        }

        val count = vectors.size.toFloat()
        for (i in 0 until dim) {
            avg[i] /= count
        }

        // Normalize the averaged vector
        var norm = 0.0
        for (v in avg) {
            norm += v.toDouble() * v.toDouble()
        }
        val sqrtNorm = sqrt(norm).toFloat()
        if (sqrtNorm > 0f) {
            for (i in 0 until dim) {
                avg[i] /= sqrtNorm
            }
        }

        return avg
    }

    /**
     * Extracts a speaker embedding vector (x-vector) from a 16kHz mono 16-bit PCM audio buffer.
     */
    @Synchronized
    fun extractSpeakerVector(pcmAudio: ByteArray): FloatArray? {
        val model = VoskModelManager.model
        val spkModel = VoskModelManager.speakerModel

        if (model == null || spkModel == null) {
            Log.w(TAG, "Cannot extract speaker vector: Vosk model or speaker model is not ready")
            return null
        }
        if (pcmAudio.size < 3200) { // Require at least 100ms of audio (16000 * 2 * 0.1)
            Log.w(TAG, "Audio buffer too short for speaker extraction (${pcmAudio.size} bytes)")
            return null
        }

        var rec: Recognizer? = null
        return try {
            rec = Recognizer(model, 16000.0f, spkModel)

            // Feed audio in clean 4096-byte blocks so Kaldi's acoustic and x-vector pipeline processes all frames
            var offset = 0
            val chunkSize = 4096
            while (offset < pcmAudio.size) {
                val len = minOf(chunkSize, pcmAudio.size - offset)
                rec.acceptWaveForm(pcmAudio.copyOfRange(offset, offset + len), len)
                offset += len
            }

            // Feed 400ms of trailing silence padding so Kaldi's nnet3 context window completes pooling on short commands
            val silencePadding = ByteArray(12800)
            rec.acceptWaveForm(silencePadding, silencePadding.size)

            val jsonStr = rec.finalResult
            if (jsonStr.isNullOrBlank()) return null

            val json = JSONObject(jsonStr)
            if (json.has("spk")) {
                val arr = json.getJSONArray("spk")
                val vector = FloatArray(arr.length()) { i -> arr.getDouble(i).toFloat() }
                if (vector.isNotEmpty()) vector else null
            } else {
                Log.d(TAG, "No 'spk' field found in Vosk final result: $jsonStr")
                null
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Error extracting speaker vector from PCM: ${e.message}", e)
            null
        } finally {
            try {
                rec?.close()
            } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("OwnerVoiceManager", e) }
        }
    }

    // ---------------------------------------------------------------- personal threshold

    /**
     * Calibrates the threshold from the owner's OWN enrolment samples (leave-one-out): how far is each sample from the
     * centroid of the others? A person who always sounds the same gets a tight threshold (strangers are rejected
     * harder), a person whose voice varies a lot gets a looser one (the owner is not locked out).
     * Returns null when there are fewer than 3 samples.
     */
    internal fun calibrate(samples: List<FloatArray>): Float? {
        if (samples.size < 3) return null
        val ds = ArrayList<Float>()
        for (i in samples.indices) {
            val others = samples.filterIndexed { j, _ -> j != i }
            val c = averageVectors(others) ?: continue
            ds.add(calculateCosineDistance(samples[i], c))
        }
        if (ds.size < 3) return null
        val mean = ds.average().toFloat()
        val sd = sqrt(ds.map { (it - mean) * (it - mean) }.average()).toFloat()
        val hi = ds.maxOrNull() ?: mean
        return maxOf(mean + 3f * sd, hi + 0.05f).coerceIn(0.55f, 0.78f)
    }

    /** The user's Strict/Balanced/Relaxed choice moves the calibrated value up or down. */
    internal fun combineThreshold(userChoice: Float, calibrated: Float): Float {
        val t = if (calibrated > 0f) calibrated + (userChoice - DEFAULT_THRESHOLD) else userChoice
        return t.coerceIn(0.50f, 0.85f)
    }

    fun effectiveThreshold(prefs: AppPreferences): Float {
        var cal = prefs.ownerVoiceCalibrated
        if (cal <= 0f) {
            // Profiles made by older builds are calibrated once, from the samples they already have.
            val c = calibrate(prefs.getOwnerVoiceSamples())
            if (c != null) { prefs.ownerVoiceCalibrated = c; cal = c }
        }
        return combineThreshold(prefs.ownerVoiceThreshold, cal)
    }

    internal fun decide(distance: Float, threshold: Float, wake: Boolean): VoiceVerdict {
        val t = if (wake) threshold + WAKE_RELAX else threshold
        return when {
            distance <= t -> VoiceVerdict.OWNER
            distance <= t + UNSURE_MARGIN -> VoiceVerdict.UNSURE
            else -> VoiceVerdict.UNKNOWN
        }
    }

    /** True only when it is clearly somebody else (not noise, not a short or borderline sample of the owner). */
    fun isConfidentStranger(r: VoiceMatchResult): Boolean =
        r.hasExtractedVector && r.verdict == VoiceVerdict.UNKNOWN && r.distance > r.threshold + CONFIDENT_STRANGER_MARGIN

    // ---------------------------------------------------------------- verification

    private fun minDistance(vector: FloatArray, prefs: AppPreferences): Float? {
        val master = prefs.getOwnerVoiceProfile()
        val samples = prefs.getOwnerVoiceSamples()
        if ((master == null || master.isEmpty()) && samples.isEmpty()) return null
        var min = 2.0f
        if (master != null && master.isNotEmpty()) min = minOf(min, calculateCosineDistance(vector, master))
        for (sample in samples) min = minOf(min, calculateCosineDistance(vector, sample))
        return min
    }

    private fun build(distance: Float, prefs: AppPreferences, wake: Boolean, windows: Int, vector: FloatArray?): VoiceMatchResult {
        val threshold = effectiveThreshold(prefs)
        val verdict = decide(distance, threshold, wake)
        return VoiceMatchResult(
            isMatch = verdict == VoiceVerdict.OWNER, distance = distance,
            similarityPercent = distanceToSimilarityPercent(distance), threshold = threshold,
            hasExtractedVector = true, verdict = verdict, windows = windows, vector = vector
        )
    }

    /**
     * Verifies an extracted speaker vector against the enrolled owner profile (centroid + every single sample).
     * [wake] = the vector comes from the short wake word, so a little extra distance is tolerated.
     */
    fun verifySpeakerVector(currentVector: FloatArray, prefs: AppPreferences, wake: Boolean = false): VoiceMatchResult {
        val d = minDistance(currentVector, prefs)
            ?: return VoiceMatchResult(true, 0.0f, 100, prefs.ownerVoiceThreshold, verdict = VoiceVerdict.OWNER) // no profile: nobody is blocked
        return build(d, prefs, wake, 1, currentVector)
    }

    /**
     * Verifies raw 16 kHz PCM. The whole utterance is scored first; only when that is borderline (or gives no vector)
     * and the audio is long enough, up to 3 two-second windows are scored too and the median is used. This rescues the
     * owner in noise and still keeps strangers out, without slowing down the normal case.
     */
    fun verifySpeakerAudio(
        pcmAudio: ByteArray,
        prefs: AppPreferences,
        wake: Boolean = false,
        ctx: android.content.Context? = null
    ): VoiceMatchResult {
        val effectiveCtx = ctx ?: cachedAppContext
        if (effectiveCtx != null && com.jarvis.assistant.audio.auth.VoiceCryptoStore.isVoiceLockExpected(effectiveCtx)) {
            val health = com.jarvis.assistant.audio.auth.SdCardStateMonitor.checkStorageHealth(effectiveCtx, prefs, triggeredByRemovalEvent = false)
            if (health != com.jarvis.assistant.audio.auth.VoiceStorageHealth.ACTIVE_VERIFIED) {
                return VoiceMatchResult(
                    isMatch = false,
                    distance = 1.0f,
                    similarityPercent = 0,
                    threshold = effectiveThreshold(prefs),
                    hasExtractedVector = false,
                    verdict = VoiceVerdict.UNKNOWN,
                    spoofRejected = false,
                    spoofMessage = com.jarvis.assistant.audio.auth.VoiceSecurityNotifier.MSG_PROFILE_UNAVAILABLE
                )
            }
        }
        if (!prefs.isOwnerVoiceEnabled || !prefs.hasOwnerVoiceProfile()) {
            return VoiceMatchResult(true, 0.0f, 100, prefs.ownerVoiceThreshold, verdict = VoiceVerdict.OWNER)
        }
        val whole = extractSpeakerVector(pcmAudio)
        if (!wake && pcmAudio.size >= 6400) {
            val spoof = com.jarvis.assistant.audio.auth.VoiceAntiSpoofingEngine.analyzeLiveAudio(pcmAudio, whole, recordHistory = true)
            if (!spoof.passed) {
                if (effectiveCtx != null) {
                    com.jarvis.assistant.audio.auth.VoiceSecurityNotifier.notify(
                        effectiveCtx,
                        com.jarvis.assistant.audio.auth.VoiceSecurityEvent.SUSPICIOUS_OR_REPLAY_DETECTED,
                        spoof.message
                    )
                }
                return VoiceMatchResult(
                    isMatch = false,
                    distance = 1.0f,
                    similarityPercent = 0,
                    threshold = effectiveThreshold(prefs),
                    hasExtractedVector = whole != null,
                    verdict = VoiceVerdict.UNKNOWN,
                    vector = whole,
                    spoofRejected = true,
                    spoofMessage = spoof.message
                )
            }
        }
        var result: VoiceMatchResult = if (whole != null) {
            verifySpeakerVector(whole, prefs, wake)
        } else {
            Log.w(TAG, "Could not extract speaker vector from audio; insufficient voiced frames")
            VoiceMatchResult(false, 1.0f, 0, effectiveThreshold(prefs), hasExtractedVector = false, verdict = VoiceVerdict.UNSURE)
        }

        val longEnough = pcmAudio.size >= 76_800 // 2.4 s
        val borderline = whole == null || (result.verdict != VoiceVerdict.OWNER && result.distance <= result.threshold + 0.20f)
        if (longEnough && borderline) {
            val win = 64_000   // 2 s
            val hop = 32_000   // 1 s
            val ds = ArrayList<Float>()
            var start = 0
            while (start + win <= pcmAudio.size && ds.size < 3) {
                val v = extractSpeakerVector(pcmAudio.copyOfRange(start, start + win))
                if (v != null) minDistance(v, prefs)?.let { ds.add(it) }
                start += hop
            }
            if (ds.isNotEmpty()) {
                val median = ds.sorted()[ds.size / 2]
                if (whole == null || median < result.distance) result = build(median, prefs, wake, ds.size, whole)
            }
        }
        com.jarvis.assistant.util.DebugLog.add(
            "voice",
            "${result.verdict} d=${"%.2f".format(java.util.Locale.ROOT, result.distance)} T=${"%.2f".format(java.util.Locale.ROOT, result.threshold)} " +
                "win=${result.windows} audio=${pcmAudio.size / 32}ms${if (wake) " wake" else ""}${if (!result.hasExtractedVector) " no-vector" else ""}"
        )
        return result
    }

    const val SENSITIVE_ANCHOR_MAX_DISTANCE = 0.68f
    const val MAX_DRIFT_FROM_ANCHOR = 0.58f

    /**
     * After a very confident, liveness-verified match the new sample is added to the rolling learned slots
     * (total <= 16; the original enrollment samples and immutable anchorEmbedding are NEVER overwritten).
     * Drift adaptation is rate-limited, gated behind strict distance (< 0.72 * threshold), and blocked if
     * updating would shift adaptedEmbedding beyond [MAX_DRIFT_FROM_ANCHOR] from the original anchor.
     */
    fun adaptIfConfident(
        prefs: AppPreferences,
        vector: FloatArray,
        distance: Float,
        threshold: Float,
        ctx: android.content.Context? = null,
        spoofCheckedPassed: Boolean = true
    ): Boolean {
        if (!spoofCheckedPassed) return false
        val now = System.currentTimeMillis()
        if (distance > threshold * 0.72f || now - lastAdaptAt < 30_000L) return false
        synchronized(this) {
            if (ctx != null && com.jarvis.assistant.audio.auth.VoiceCryptoStore.isVoiceLockExpected(ctx)) {
                val vault = com.jarvis.assistant.audio.auth.VoiceCryptoStore.loadVerifiedVault(ctx) ?: return false
                val owner = vault.primaryOwner ?: return false
                val anchorDist = calculateCosineDistance(vector, owner.anchorEmbedding)
                if (anchorDist > MAX_DRIFT_FROM_ANCHOR) {
                    Log.w(TAG, "Blocked drift adaptation: sample exceeds anchor bound (dist=$anchorDist)")
                    return false
                }
                val learned = owner.learnedSamples.toMutableList()
                val maxLearned = (MAX_SAMPLES - owner.enrolledSamples.size).coerceAtLeast(1)
                if (learned.size < maxLearned) {
                    learned.add(vector)
                } else {
                    val slot = (adaptCursor++ % maxLearned)
                    learned[slot] = vector
                }
                val combined = owner.enrolledSamples + learned
                val newAdapted = averageVectors(combined) ?: return false
                if (calculateCosineDistance(newAdapted, owner.anchorEmbedding) > MAX_DRIFT_FROM_ANCHOR) {
                    Log.w(TAG, "Blocked drift adaptation: new centroid would exceed anchor bound")
                    return false
                }
                val updatedOwner = owner.copy(
                    adaptedEmbedding = newAdapted,
                    learnedSamples = learned,
                    driftCount = owner.driftCount + 1,
                    updatedAt = now
                )
                com.jarvis.assistant.audio.auth.VoiceCryptoStore.saveVault(
                    ctx,
                    vault.copy(primaryOwner = updatedOwner),
                    prefs,
                    autoRegisterMountedSd = false
                )
                lastAdaptAt = now
                return true
            }

            // Legacy pre-vault fallback (keeps original enrolled prefix untouched)
            val samples = prefs.getOwnerVoiceSamples().toMutableList()
            if (samples.isEmpty()) return false
            val enrolled = prefs.ownerVoiceEnrollCount.takeIf { it > 0 } ?: samples.size
            val enrolledAnchor = averageVectors(samples.take(enrolled))
            if (enrolledAnchor != null && calculateCosineDistance(vector, enrolledAnchor) > MAX_DRIFT_FROM_ANCHOR) {
                return false
            }
            if (samples.size < MAX_SAMPLES) {
                samples.add(vector)
            } else {
                val slots = (MAX_SAMPLES - enrolled).coerceAtLeast(1)
                val slot = enrolled + (adaptCursor++ % slots)
                if (slot >= samples.size) return false
                samples[slot] = vector
            }
            val master = averageVectors(samples) ?: return false
            prefs.saveAdaptedOwnerVoice(master, samples)
            lastAdaptAt = now
            return true
        }
    }
}
