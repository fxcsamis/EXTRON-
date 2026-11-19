package com.jarvis.assistant.audio.auth

import com.jarvis.assistant.audio.OwnerVoiceManager
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Collections
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt

enum class SpoofFailureReason {
    NONE,
    REPLAY_IDENTICAL_AUDIO,
    REPLAY_IDENTICAL_VECTOR,
    REPLAY_PLAYBACK_ARTIFACTS,
    SYNTHETIC_UNIFORM_CADENCE,
    SYNTHETIC_SPECTRAL_ANOMALY,
    CHALLENGE_MISSING_OR_EXPIRED,
    CHALLENGE_MISMATCH,
    CHALLENGE_REUSED
}

data class AcousticFeatures(
    val durationMs: Long,
    val rmsEnergy: Float,
    val peakAmplitude: Float,
    val crestFactor: Float,
    val clippingRatio: Float,
    val zcrMean: Float,
    val zcrVariance: Float,
    val energyCoeffVar: Float,
    val highFreqRatio: Float,
    val isLikelyPlayback: Boolean,
    val isLikelySynthetic: Boolean,
    val midBandRatio: Float = 0f,
    val envelope16: FloatArray? = null
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AcousticFeatures) return false
        return durationMs == other.durationMs &&
            rmsEnergy == other.rmsEnergy &&
            peakAmplitude == other.peakAmplitude &&
            crestFactor == other.crestFactor &&
            clippingRatio == other.clippingRatio &&
            zcrMean == other.zcrMean &&
            zcrVariance == other.zcrVariance &&
            energyCoeffVar == other.energyCoeffVar &&
            highFreqRatio == other.highFreqRatio &&
            isLikelyPlayback == other.isLikelyPlayback &&
            isLikelySynthetic == other.isLikelySynthetic &&
            midBandRatio == other.midBandRatio &&
            (envelope16?.contentEquals(other.envelope16) ?: (other.envelope16 == null))
    }

    override fun hashCode(): Int = durationMs.hashCode()
}

data class SpoofCheckResult(
    val passed: Boolean,
    val reason: SpoofFailureReason,
    val message: String,
    val requiresNativeFallback: Boolean = false,
    val features: AcousticFeatures? = null
)

data class ActiveChallenge(
    val challengeId: String,
    val actionLabel: String,
    val promptText: String,
    val canonicalExpected: String,
    val isDigitChallenge: Boolean,
    val issuedAtMs: Long,
    val expiresAtMs: Long,
    val toolName: String? = null,
    val toolArgsJson: String? = null
)

/**
 * Multi-layer anti-spoofing engine combining:
 * 1. Fresh single-use random challenge-response (4-digit PINs or challenge words, never reused).
 * 2. Playback/replay detection (byte hash deduplication, near-zero cosine vector clones,
 *    shift/gain-invariant normalized acoustic envelope matching, loudspeaker band/clipping checks).
 * 3. Synthetic / TTS / deepfake heuristics (unnaturally uniform frame cadence and robotic zero-variance modulation).
 */
object VoiceAntiSpoofingEngine {

    private const val CHALLENGE_TTL_MS = 45_000L
    private const val IDENTICAL_VECTOR_DIST_THRESHOLD = 0.032f
    private const val SCALED_REPLAY_ENV_CORR_THRESHOLD = 0.975f
    private const val SCALED_REPLAY_VEC_DIST_THRESHOLD = 0.12f
    private const val RECENT_VECTOR_WINDOW_MS = 120_000L
    private const val MAX_RECENT_VECTORS = 12
    private const val MAX_USED_CHALLENGES = 128

    private val random = SecureRandom()

    private val challengeWords = listOf(
        "crimson", "falcon", "silver", "horizon", "thunder", "emerald", "glacier",
        "citadel", "phoenix", "sentinel", "compass", "obsidian", "valiant", "aurora",
        "granite", "tempest", "vertex", "monarch", "beacon", "cobalt"
    )

    private data class RecentUtterance(
        val pcmSha256: String,
        val vector: FloatArray?,
        val envelope16: FloatArray?,
        val timestampMs: Long
    )

    private val recentLock = Any()
    private val recentUtterances = ArrayDeque<RecentUtterance>()

    private val challengeLock = Any()
    @Volatile var currentChallenge: ActiveChallenge? = null
        private set
    private val usedNonces: MutableSet<String> = Collections.synchronizedSet(
        object : LinkedHashSet<String>() {
            override fun add(element: String): Boolean {
                val added = super.add(element)
                if (size > MAX_USED_CHALLENGES) {
                    val it = iterator()
                    if (it.hasNext()) {
                        it.next()
                        it.remove()
                    }
                }
                return added
            }
        }
    )
    private var lastIssuedDigits: String = ""
    private var lastIssuedWord: String = ""

    @Volatile private var verifiedChallengeAction: Pair<String, Long>? = null

    fun resetStateForTest() {
        synchronized(recentLock) { recentUtterances.clear() }
        synchronized(challengeLock) {
            currentChallenge = null
            usedNonces.clear()
            lastIssuedDigits = ""
            lastIssuedWord = ""
            verifiedChallengeAction = null
        }
    }

    /**
     * Generates a single-use random challenge (never duplicates consecutive codes/words or reuses completed nonces).
     */
    fun issueChallenge(
        actionLabel: String,
        toolName: String? = null,
        toolArgsJson: String? = null,
        preferWord: Boolean = false,
        nowMs: Long = System.currentTimeMillis()
    ): ActiveChallenge = synchronized(challengeLock) {
        val useWord = preferWord
        val canonical: String
        val prompt: String
        if (!useWord) {
            var code: String
            var guard = 0
            do {
                val d1 = random.nextInt(10)
                val d2 = random.nextInt(10)
                val d3 = random.nextInt(10)
                val d4 = random.nextInt(10)
                code = "$d1$d2$d3$d4"
                val allSame = (d1 == d2 && d2 == d3 && d3 == d4)
                guard++
            } while ((allSame || code == lastIssuedDigits || "d:$code" in usedNonces) && guard < 30)
            lastIssuedDigits = code
            canonical = code
            prompt = "Please say: ${code.toCharArray().joinToString(" ")}."
        } else {
            var word: String
            var guard = 0
            do {
                word = challengeWords[random.nextInt(challengeWords.size)]
                guard++
            } while ((word == lastIssuedWord || "w:$word" in usedNonces) && guard < 30)
            lastIssuedWord = word
            canonical = word
            prompt = "Please say: $word."
        }

        val nonce = java.util.UUID.randomUUID().toString()
        val ch = ActiveChallenge(
            challengeId = nonce,
            actionLabel = actionLabel,
            promptText = prompt,
            canonicalExpected = canonical,
            isDigitChallenge = !useWord,
            issuedAtMs = nowMs,
            expiresAtMs = nowMs + CHALLENGE_TTL_MS,
            toolName = toolName,
            toolArgsJson = toolArgsJson
        )
        currentChallenge = ch
        ch
    }

    fun clearActiveChallenge() {
        synchronized(challengeLock) { currentChallenge = null }
    }

    /**
     * Validates a spoken transcript against the active single-use challenge.
     * Enforces expiration and single-use consumption (prevents challenge replay).
     */
    fun verifyAndConsumeChallenge(
        transcript: String,
        challengeId: String? = null,
        nowMs: Long = System.currentTimeMillis()
    ): SpoofCheckResult = synchronized(challengeLock) {
        val ch = currentChallenge ?: return SpoofCheckResult(
            passed = false,
            reason = SpoofFailureReason.CHALLENGE_MISSING_OR_EXPIRED,
            message = "No active voice security challenge. Requesting a fresh code.",
            requiresNativeFallback = false
        )
        if (challengeId != null && ch.challengeId != challengeId) {
            return SpoofCheckResult(
                passed = false,
                reason = SpoofFailureReason.CHALLENGE_REUSED,
                message = "Challenge token mismatch or already used.",
                requiresNativeFallback = true
            )
        }
        if ("id:${ch.challengeId}" in usedNonces) {
            return SpoofCheckResult(
                passed = false,
                reason = SpoofFailureReason.CHALLENGE_REUSED,
                message = "This security challenge has already been consumed.",
                requiresNativeFallback = true
            )
        }
        if (nowMs > ch.expiresAtMs) {
            usedNonces.add("id:${ch.challengeId}")
            currentChallenge = null
            return SpoofCheckResult(
                passed = false,
                reason = SpoofFailureReason.CHALLENGE_MISSING_OR_EXPIRED,
                message = "Security challenge expired. Please try again with a new code.",
                requiresNativeFallback = false
            )
        }

        val matched = if (ch.isDigitChallenge) {
            val spokenDigits = extractNormalizedDigits(transcript)
            spokenDigits.contains(ch.canonicalExpected)
        } else {
            val normalizedWords = transcript.lowercase(Locale.ROOT)
                .replace(Regex("[^a-z\\s]"), " ")
                .trim()
                .split(Regex("\\s+"))
            ch.canonicalExpected in normalizedWords
        }

        if (!matched) {
            return SpoofCheckResult(
                passed = false,
                reason = SpoofFailureReason.CHALLENGE_MISMATCH,
                message = "Challenge response did not match '${ch.promptText}'.",
                requiresNativeFallback = false
            )
        }

        // Single-use consume
        usedNonces.add("id:${ch.challengeId}")
        usedNonces.add((if (ch.isDigitChallenge) "d:" else "w:") + ch.canonicalExpected)
        currentChallenge = null
        verifiedChallengeAction = (ch.toolName ?: ch.actionLabel) to nowMs
        SpoofCheckResult(passed = true, reason = SpoofFailureReason.NONE, message = "Challenge verified.")
    }

    fun consumeVerifiedGrant(toolName: String, nowMs: Long = System.currentTimeMillis()): Boolean = synchronized(challengeLock) {
        val entry = verifiedChallengeAction ?: return false
        val valid = entry.first == toolName && (nowMs - entry.second) <= CHALLENGE_TTL_MS
        if (valid) verifiedChallengeAction = null
        valid
    }

    internal fun extractNormalizedDigits(text: String): String {
        val tokens = text.lowercase(Locale.ROOT)
            .replace("০", "0").replace("১", "1").replace("২", "2").replace("৩", "3").replace("৪", "4")
            .replace("৫", "5").replace("৬", "6").replace("৭", "7").replace("৮", "8").replace("৯", "9")
            .replace(Regex("([0-9])"), " $1 ")
            .trim()
            .split(Regex("[\\s,.;:!?-]+"))
        val sb = StringBuilder()
        for (tok in tokens) {
            when (tok) {
                "0", "zero", "oh", "o", "shunno", "shoonya" -> sb.append('0')
                "1", "one", "won", "ek" -> sb.append('1')
                "2", "two", "too", "to", "dui", "do" -> sb.append('2')
                "3", "three", "tree", "tin", "teen" -> sb.append('3')
                "4", "four", "for", "char", "chaar" -> sb.append('4')
                "5", "five", "pach", "paanch" -> sb.append('5')
                "6", "six", "choy", "chhe" -> sb.append('6')
                "7", "seven", "sat", "saat" -> sb.append('7')
                "8", "eight", "ate", "at", "aath" -> sb.append('8')
                "9", "nine", "noy", "nau" -> sb.append('9')
                else -> {
                    for (c in tok) if (c in '0'..'9') sb.append(c)
                }
            }
        }
        return sb.toString()
    }

    /**
     * Evaluates raw 16kHz 16-bit mono PCM + optional extracted speaker vector for replay & synthetic spoofing.
     */
    fun analyzeLiveAudio(
        pcmAudio: ByteArray,
        vector: FloatArray?,
        recordHistory: Boolean = true,
        nowMs: Long = System.currentTimeMillis()
    ): SpoofCheckResult {
        val features = extractAcousticFeatures(pcmAudio)
        val pcmHash = sha256Hex(pcmAudio)

        synchronized(recentLock) {
            while (recentUtterances.isNotEmpty() && nowMs - recentUtterances.first().timestampMs > RECENT_VECTOR_WINDOW_MS) {
                recentUtterances.removeFirst()
            }
            for (prev in recentUtterances) {
                if (prev.pcmSha256 == pcmHash) {
                    return SpoofCheckResult(
                        passed = false,
                        reason = SpoofFailureReason.REPLAY_IDENTICAL_AUDIO,
                        message = "Digital audio replay detected (identical waveform hash).",
                        requiresNativeFallback = true,
                        features = features
                    )
                }
                if (vector != null && prev.vector != null) {
                    val dist = OwnerVoiceManager.calculateCosineDistance(vector, prev.vector)
                    if (dist < IDENTICAL_VECTOR_DIST_THRESHOLD) {
                        return SpoofCheckResult(
                            passed = false,
                            reason = SpoofFailureReason.REPLAY_IDENTICAL_VECTOR,
                            message = "Possible recorded playback detected (suspiciously identical vocal fingerprint, d=${"%.3f".format(Locale.ROOT, dist)}).",
                            requiresNativeFallback = true,
                            features = features
                        )
                    }
                    // Shift/gain-invariant acoustic envelope correlation catches gain-scaled or trimmed replays
                    val envA = features.envelope16
                    val envB = prev.envelope16
                    if (dist < SCALED_REPLAY_VEC_DIST_THRESHOLD && envA != null && envB != null &&
                        maxShiftCorrelation(envA, envB) >= SCALED_REPLAY_ENV_CORR_THRESHOLD
                    ) {
                        return SpoofCheckResult(
                            passed = false,
                            reason = SpoofFailureReason.REPLAY_IDENTICAL_VECTOR,
                            message = "Gain-scaled or cropped recorded playback detected.",
                            requiresNativeFallback = true,
                            features = features
                        )
                    }
                }
            }
            if (recordHistory) {
                if (recentUtterances.size >= MAX_RECENT_VECTORS) recentUtterances.removeFirst()
                recentUtterances.addLast(RecentUtterance(pcmHash, vector?.copyOf(), features.envelope16?.copyOf(), nowMs))
            }
        }

        if (features.isLikelyPlayback) {
            return SpoofCheckResult(
                passed = false,
                reason = SpoofFailureReason.REPLAY_PLAYBACK_ARTIFACTS,
                message = "Suspicious loudspeaker playback or clipping artifacts detected.",
                requiresNativeFallback = true,
                features = features
            )
        }

        if (features.isLikelySynthetic) {
            return SpoofCheckResult(
                passed = false,
                reason = SpoofFailureReason.SYNTHETIC_UNIFORM_CADENCE,
                message = "Synthetic or artificially uniform vocal modulation detected.",
                requiresNativeFallback = true,
                features = features
            )
        }

        return SpoofCheckResult(
            passed = true,
            reason = SpoofFailureReason.NONE,
            message = "Acoustic liveness check passed.",
            features = features
        )
    }

    /**
     * On-device DSP telemetry over 16kHz 16-bit signed PCM frames.
     * Detects loudspeaker cutoff / boxy speaker overload + heavy clipping (replay),
     * zero-variance synthetic tones/TTS cadences, and extracts a normalized 16-bin energy envelope.
     */
    fun extractAcousticFeatures(pcmAudio: ByteArray): AcousticFeatures {
        val sampleCount = pcmAudio.size / 2
        if (sampleCount < 320) {
            return AcousticFeatures(0L, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, isLikelyPlayback = false, isLikelySynthetic = false)
        }

        val samples = FloatArray(sampleCount)
        var sumSq = 0.0
        var peak = 0f
        var clipped = 0
        for (i in 0 until sampleCount) {
            val lo = pcmAudio[i * 2].toInt() and 0xFF
            val hi = pcmAudio[i * 2 + 1].toInt()
            val s = ((hi shl 8) or lo).toFloat() / 32768f
            samples[i] = s
            sumSq += s * s
            val absS = abs(s)
            if (absS > peak) peak = absS
            if (absS >= 0.985f) clipped++
        }

        val rms = sqrt(sumSq / sampleCount).toFloat().coerceAtLeast(1e-6f)
        val crestFactor = peak / rms
        val clippingRatio = clipped.toFloat() / sampleCount.toFloat()

        // 20ms windows (320 samples at 16kHz)
        val frameSize = 320
        val frameEnergies = ArrayList<Float>()
        val allFrameEnergies = ArrayList<Float>()
        val frameZcrs = ArrayList<Float>()
        var idx = 0
        while (idx + frameSize <= sampleCount) {
            var e = 0.0
            var crossings = 0
            for (k in 1 until frameSize) {
                val cur = samples[idx + k]
                val prev = samples[idx + k - 1]
                e += cur * cur
                if ((cur >= 0f && prev < 0f) || (cur < 0f && prev >= 0f)) crossings++
            }
            val frameRms = sqrt(e / frameSize).toFloat()
            allFrameEnergies.add(frameRms)
            if (frameRms > 0.005f) {
                frameEnergies.add(frameRms)
                frameZcrs.add(crossings.toFloat() / frameSize)
            }
            idx += frameSize
        }

        val zcrMean = if (frameZcrs.isEmpty()) 0f else frameZcrs.average().toFloat()
        val zcrVariance = if (frameZcrs.size < 2) 0f else {
            val m = zcrMean
            frameZcrs.map { (it - m) * (it - m) }.average().toFloat()
        }
        val energyCoeffVar = if (frameEnergies.size < 3) 0f else {
            val m = frameEnergies.average().toFloat().coerceAtLeast(1e-6f)
            val sd = sqrt(frameEnergies.map { (it - m) * (it - m) }.average()).toFloat()
            sd / m
        }

        // Multi-band spectral check via Goertzel DFT estimates
        val lowEnergy = goertzelPower(samples, 450f) + goertzelPower(samples, 950f)
        val midEnergy = goertzelPower(samples, 1900f) + goertzelPower(samples, 2800f)
        val highEnergy = goertzelPower(samples, 5200f) + goertzelPower(samples, 6400f)
        val totalBand = lowEnergy + midEnergy + highEnergy + 1e-9
        val highFreqRatio = (highEnergy / (lowEnergy + highEnergy + 1e-9)).toFloat()
        val midBandRatio = (midEnergy / totalBand).toFloat()

        // Envelope quantization into 16 L2-normalized bins for gain/shift-invariant replay matching
        val env16 = if (allFrameEnergies.size >= 8) {
            val bins = FloatArray(16)
            val step = allFrameEnergies.size.toFloat() / 16f
            var normSq = 0.0
            for (b in 0 until 16) {
                val start = (b * step).toInt().coerceIn(0, allFrameEnergies.size - 1)
                val end = (((b + 1) * step).toInt()).coerceIn(start + 1, allFrameEnergies.size)
                var sum = 0f
                for (j in start until end) sum += allFrameEnergies[j]
                val avg = sum / (end - start)
                bins[b] = avg
                normSq += avg * avg
            }
            val norm = sqrt(normSq).toFloat()
            if (norm > 1e-6f) {
                for (b in 0 until 16) bins[b] /= norm
                bins
            } else null
        } else null

        // Heavy digital clipping paired with squashed dynamic range indicates loudspeaker-to-mic overload,
        // OR severe small-speaker boxy mid concentration (>82%) with dead HF (<0.2%) + low dynamic crest + clipping.
        val heavyClippingReplay = clippingRatio > 0.08f && crestFactor < 2.2f
        val boxySpeakerReplay = frameEnergies.size >= 8 &&
            midBandRatio > 0.82f &&
            highFreqRatio < 0.002f &&
            crestFactor < 2.6f &&
            clippingRatio > 0.02f
        val playbackSignal = heavyClippingReplay || boxySpeakerReplay

        // Synthetic pure oscillators or unnaturally flat TTS envelopes with zero cadence jitter
        val syntheticSignal = (frameEnergies.size >= 6 && energyCoeffVar < 0.04f && zcrVariance < 0.0001f) ||
            (frameEnergies.size >= 10 && energyCoeffVar < 0.055f && zcrVariance < 0.00004f)

        return AcousticFeatures(
            durationMs = (sampleCount * 1000L) / 16000L,
            rmsEnergy = rms,
            peakAmplitude = peak,
            crestFactor = crestFactor,
            clippingRatio = clippingRatio,
            zcrMean = zcrMean,
            zcrVariance = zcrVariance,
            energyCoeffVar = energyCoeffVar,
            highFreqRatio = highFreqRatio,
            isLikelyPlayback = playbackSignal,
            isLikelySynthetic = syntheticSignal,
            midBandRatio = midBandRatio,
            envelope16 = env16
        )
    }

    private fun maxShiftCorrelation(a: FloatArray, b: FloatArray): Float {
        if (a.size != 16 || b.size != 16) return 0f
        var best = 0f
        for (shift in -2..2) {
            var dot = 0f
            var na = 0f
            var nb = 0f
            for (i in 0 until 16) {
                val j = i + shift
                if (j in 0 until 16) {
                    dot += a[i] * b[j]
                    na += a[i] * a[i]
                    nb += b[j] * b[j]
                }
            }
            val denom = sqrt(na * nb)
            if (denom > 1e-6f) {
                best = maxOf(best, dot / denom)
            }
        }
        return best
    }

    private fun goertzelPower(samples: FloatArray, targetFreqHz: Float): Double {
        val n = minOf(samples.size, 4096)
        val omega = (2.0 * PI * targetFreqHz) / 16000.0
        val coeff = 2.0 * cos(omega)
        var q1 = 0.0
        var q2 = 0.0
        for (i in 0 until n) {
            val q0 = coeff * q1 - q2 + samples[i]
            q2 = q1
            q1 = q0
        }
        return (q1 * q1 + q2 * q2 - q1 * q2 * coeff).coerceAtLeast(0.0)
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val dig = MessageDigest.getInstance("SHA-256").digest(bytes)
        return dig.joinToString("") { "%02x".format(it) }
    }
}
