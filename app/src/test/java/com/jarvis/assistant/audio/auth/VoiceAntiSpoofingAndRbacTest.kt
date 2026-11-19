package com.jarvis.assistant.audio.auth

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.jarvis.assistant.audio.OwnerVoiceManager
import com.jarvis.assistant.data.preferences.AppPreferences
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.math.PI
import kotlin.math.sin

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class VoiceAntiSpoofingAndRbacTest {

    private lateinit var ctx: Application
    private lateinit var prefs: AppPreferences
    private lateinit var sdDir: File
    private lateinit var testKey: SecretKey

    private fun makePcmWithDynamics(durationMs: Int, amplitude: Short, variedModulation: Boolean): ByteArray {
        val sampleCount = (16_000L * durationMs / 1000L).toInt()
        val buf = ByteBuffer.allocate(sampleCount * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until sampleCount) {
            val t = i / 16000.0
            val mod = if (variedModulation) (0.35 + 0.65 * kotlin.math.abs(sin(2.0 * PI * 3.7 * t))) else 1.0
            val carrier = sin(2.0 * PI * 210.0 * t) + 0.35 * sin(2.0 * PI * 425.0 * t)
            val s = (amplitude * mod * (carrier / 1.35)).toInt().coerceIn(-32767, 32767)
            buf.putShort(s.toShort())
        }
        return buf.array()
    }

    private fun unitVec(x: Float, y: Float, z: Float): FloatArray {
        val base = FloatArray(128)
        base[0] = x; base[1] = y; base[2] = z
        return OwnerVoiceManager.averageVectors(listOf(base))!!
    }

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        prefs = AppPreferences(ctx)
        prefs.clearOwnerVoiceProfile()
        VoiceSecurityGate.resetCountersForTest()
        VoiceSecurityNotifier.clearHistoryForTest()
        VoiceCryptoStore.resetRuntimeForTesting()
        sdDir = File(ctx.filesDir, "sd_spoof_${System.nanoTime()}").apply { mkdirs() }
        testKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        VoiceCryptoStore.cryptoProviderForTesting = object : VoiceCryptoProvider {
            override fun encryptLocal(aad: ByteArray, plaintext: ByteArray): ByteArray {
                val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
                val c = Cipher.getInstance("AES/GCM/NoPadding")
                c.init(Cipher.ENCRYPT_MODE, testKey, GCMParameterSpec(128, iv))
                c.updateAAD(aad)
                val ct = c.doFinal(plaintext)
                return ByteArray(1 + 12 + ct.size).apply {
                    this[0] = 12; System.arraycopy(iv, 0, this, 1, 12); System.arraycopy(ct, 0, this, 13, ct.size)
                }
            }
            override fun decryptLocal(aad: ByteArray, encryptedBlob: ByteArray): ByteArray {
                val iv = encryptedBlob.copyOfRange(1, 13)
                val ct = encryptedBlob.copyOfRange(13, encryptedBlob.size)
                val c = Cipher.getInstance("AES/GCM/NoPadding")
                c.init(Cipher.DECRYPT_MODE, testKey, GCMParameterSpec(128, iv))
                c.updateAAD(aad)
                return c.doFinal(ct)
            }
        }
        VoiceCryptoStore.deviceFingerprintProviderForTesting = { "owner-hw" }
        VoiceCryptoStore.removableSdDirsProviderForTesting = { listOf(sdDir) }
    }

    @After
    fun tearDown() {
        VoiceSecurityGate.resetCountersForTest()
        VoiceCryptoStore.resetRuntimeForTesting()
        sdDir.deleteRecursively()
    }

    @Test
    fun singleUseChallengesIssueDistinctCodesConsumeOnceAndAcceptMultilingualDigits() {
        val ch1 = VoiceAntiSpoofingEngine.issueChallenge("send_sms")
        assertTrue(ch1.promptText.startsWith("Please say: "))
        assertEquals(4, ch1.canonicalExpected.length)

        // Verify exact challenge response succeeds once
        val ok = VoiceAntiSpoofingEngine.verifyAndConsumeChallenge(ch1.canonicalExpected, ch1.challengeId)
        assertTrue(ok.passed)

        // Replay of the same challenge response fails
        val replay = VoiceAntiSpoofingEngine.verifyAndConsumeChallenge(ch1.canonicalExpected, ch1.challengeId)
        assertFalse(replay.passed)

        // Bengali digit normalization works cleanly
        val ch2 = VoiceAntiSpoofingEngine.issueChallenge("unlock_phone")
        assertNotEquals(ch1.canonicalExpected, ch2.canonicalExpected)
        val banglaMap = mapOf('0' to '০', '1' to '১', '2' to '২', '3' to '৩', '4' to '৪', '5' to '৫', '6' to '৬', '7' to '৭', '8' to '৮', '9' to '৯')
        val banglaTranscript = ch2.canonicalExpected.map { banglaMap[it] ?: it }.joinToString(" ")
        val okBn = VoiceAntiSpoofingEngine.verifyAndConsumeChallenge(banglaTranscript, ch2.challengeId)
        assertTrue(okBn.passed)
    }

    @Test
    fun replayAttackAndSyntheticUniformCadenceAreDetectedAndRequireNativeFallback() {
        val naturalAudio = makePcmWithDynamics(durationMs = 1200, amplitude = 12000, variedModulation = true)
        val vec = unitVec(1f, 0.2f, 0.1f)

        val first = VoiceAntiSpoofingEngine.analyzeLiveAudio(naturalAudio, vec, recordHistory = true)
        assertTrue(first.passed)

        // Exact same recorded PCM replayed -> rejected immediately
        val exactReplay = VoiceAntiSpoofingEngine.analyzeLiveAudio(naturalAudio, vec, recordHistory = false)
        assertFalse(exactReplay.passed)
        assertEquals(SpoofFailureReason.REPLAY_IDENTICAL_AUDIO, exactReplay.reason)
        assertTrue(exactReplay.requiresNativeFallback)

        // Slightly trimmed audio with near-identical clone embedding vector -> rejected as clone replay
        val cloneAudio = makePcmWithDynamics(durationMs = 1350, amplitude = 11500, variedModulation = true)
        val vectorClone = VoiceAntiSpoofingEngine.analyzeLiveAudio(cloneAudio, vec, recordHistory = false)
        assertFalse(vectorClone.passed)
        assertEquals(SpoofFailureReason.REPLAY_IDENTICAL_VECTOR, vectorClone.reason)

        // Flat synthetic constant-amplitude sine TTS waveform -> flagged
        val flatSynthetic = makePcmWithDynamics(durationMs = 1200, amplitude = 9000, variedModulation = false)
        val synCheck = VoiceAntiSpoofingEngine.analyzeLiveAudio(flatSynthetic, unitVec(0f, 1f, 0f), recordHistory = false)
        assertFalse(synCheck.passed)
        assertEquals(SpoofFailureReason.SYNTHETIC_UNIFORM_CADENCE, synCheck.reason)
        assertTrue(synCheck.requiresNativeFallback)
    }

    @Test
    fun driftAdaptationNeverOverwritesAnchorAndBlocksPoisoningBeyondCap() {
        val anchor = unitVec(1f, 0f, 0f)
        val owner = VoiceIdentityProfile(
            identityId = "owner_primary",
            displayName = "King",
            role = VoiceRole.PRIMARY_OWNER,
            permissions = VoicePermissionPolicy.PRIMARY_OWNER_PERMISSIONS,
            anchorEmbedding = anchor,
            adaptedEmbedding = anchor.copyOf(),
            enrolledSamples = listOf(anchor, unitVec(0.99f, 0.14f, 0f), unitVec(0.99f, -0.14f, 0f)),
            learnedSamples = emptyList(),
            calibratedThreshold = 0.70f,
            deviceIdHash = VoiceCryptoStore.computeDeviceBindingHash(ctx),
            epoch = 1L
        )
        VoiceCryptoStore.saveVault(ctx, VoiceIdentityVault(primaryOwner = owner, epoch = 1L), prefs, autoRegisterMountedSd = true)

        // Attempt to poison profile with a far vector (> MAX_DRIFT_FROM_ANCHOR) even if force-passed threshold
        val farDriftVec = unitVec(0.1f, 0.99f, 0f)
        val blocked = OwnerVoiceManager.adaptIfConfident(prefs, farDriftVec, distance = 0.05f, threshold = 0.70f, ctx = ctx, spoofCheckedPassed = true)
        assertFalse(blocked)

        // Original anchor and enrolledSamples remain completely untouched
        val reloaded = VoiceCryptoStore.loadVerifiedVault(ctx)!!.primaryOwner!!
        assertEquals(0f, OwnerVoiceManager.calculateCosineDistance(reloaded.anchorEmbedding, anchor), 1e-5f)
        assertEquals(3, reloaded.enrolledSamples.size)
    }

    @Test
    fun rbacEnforcesPrimaryOwnerVsTrustedSecondaryLimits() {
        assertTrue(VoicePermissionPolicy.isAllowed(VoiceRole.PRIMARY_OWNER, VoicePermissionPolicy.PRIMARY_OWNER_PERMISSIONS, VoicePermission.PANIC_CONTROL))
        assertTrue(VoicePermissionPolicy.isAllowed(VoiceRole.PRIMARY_OWNER, VoicePermissionPolicy.PRIMARY_OWNER_PERMISSIONS, VoicePermission.VOICE_AUTH_ADMIN))
        assertTrue(VoicePermissionPolicy.isAllowed(VoiceRole.PRIMARY_OWNER, VoicePermissionPolicy.PRIMARY_OWNER_PERMISSIONS, VoicePermission.SENSITIVE_UNLOCK))

        // Trusted secondary allowed conversation & benign tools, strictly blocked from admin/panic/unlock/backup (even if passed in held set)
        val attemptedSecondaryPerms = VoicePermissionPolicy.SECONDARY_MAX_PERMISSIONS + VoicePermission.PANIC_CONTROL + VoicePermission.SENSITIVE_UNLOCK
        assertTrue(VoicePermissionPolicy.isAllowed(VoiceRole.TRUSTED_SECONDARY, attemptedSecondaryPerms, VoicePermission.CONVERSATION))
        assertFalse(VoicePermissionPolicy.isAllowed(VoiceRole.TRUSTED_SECONDARY, attemptedSecondaryPerms, VoicePermission.PANIC_CONTROL))
        assertFalse(VoicePermissionPolicy.isAllowed(VoiceRole.TRUSTED_SECONDARY, attemptedSecondaryPerms, VoicePermission.VOICE_AUTH_ADMIN))
        assertFalse(VoicePermissionPolicy.isAllowed(VoiceRole.TRUSTED_SECONDARY, attemptedSecondaryPerms, VoicePermission.BACKUP_CARD_ADMIN))
        assertFalse(VoicePermissionPolicy.isAllowed(VoiceRole.TRUSTED_SECONDARY, attemptedSecondaryPerms, VoicePermission.SENSITIVE_UNLOCK))
        assertFalse(VoicePermissionPolicy.isAllowed(VoiceRole.UNTRUSTED, VoicePermissionPolicy.PRIMARY_OWNER_PERMISSIONS, VoicePermission.CONVERSATION))
    }

    @Test
    fun gainScaledEnvelopeReplayAndBoxySpeakerPlaybackAreDetected() {
        // Live modulated utterance with varying envelope across 16 bins
        val n = 16_000 // 1000ms at 16kHz
        fun makeShapedPcm(gain: Float, shiftSamples: Int): ByteArray {
            val buf = ByteBuffer.allocate(n * 2).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until n) {
                val t = ((i + shiftSamples).coerceAtLeast(0)) / 16000.0
                val shape = kotlin.math.abs(sin(2.0 * PI * 1.4 * t)) * kotlin.math.exp(-1.5 * ((t % 0.5) - 0.25) * ((t % 0.5) - 0.25))
                val carrier = sin(2.0 * PI * 220.0 * t) + 0.4 * sin(2.0 * PI * 510.0 * t)
                val v = (18000.0 * gain * shape * (carrier / 1.4)).toInt().coerceIn(-32767, 32767)
                buf.putShort(v.toShort())
            }
            return buf.array()
        }

        val liveAudio = makeShapedPcm(gain = 1.0f, shiftSamples = 0)
        val liveVec = unitVec(1f, 0.2f, 0.1f)
        val liveRes = VoiceAntiSpoofingEngine.analyzeLiveAudio(liveAudio, liveVec, recordHistory = true)
        assertTrue(liveRes.passed)

        // Gain-scaled + slightly shifted replay where vector distance is ~0.062 (above 0.032 identical threshold, below 0.12)
        val scaledReplayAudio = makeShapedPcm(gain = 0.55f, shiftSamples = 160)
        val vecDelta = FloatArray(128).apply {
            this[0] = 0.96f; this[1] = 0.25f; this[2] = 0.14f; this[3] = 0.36f
        }.let { OwnerVoiceManager.averageVectors(listOf(it))!! }
        val dist = OwnerVoiceManager.calculateCosineDistance(liveVec, vecDelta)
        assertTrue("Expected distance in (0.032, 0.12), was $dist", dist in 0.032f..0.119f)

        val replayRes = VoiceAntiSpoofingEngine.analyzeLiveAudio(scaledReplayAudio, vecDelta, recordHistory = false)
        assertFalse(replayRes.passed)
        assertEquals(SpoofFailureReason.REPLAY_IDENTICAL_VECTOR, replayRes.reason)
        assertTrue(replayRes.requiresNativeFallback)

        // Boxy mid-band dominated clipped playback (~2200 Hz resonant tiny speaker overdriving mic)
        val boxySamples = 16_000
        val boxyBuf = ByteBuffer.allocate(boxySamples * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until boxySamples) {
            val t = i / 16000.0
            val mod = 0.55 + 0.45 * sin(2.0 * PI * 3.1 * t)
            val s = (42000.0 * mod * sin(2.0 * PI * 2100.0 * t)).toInt().coerceIn(-32767, 32767)
            boxyBuf.putShort(s.toShort())
        }
        val boxyRes = VoiceAntiSpoofingEngine.analyzeLiveAudio(boxyBuf.array(), unitVec(0f, 0f, 1f), recordHistory = false)
        assertFalse(boxyRes.passed)
        assertEquals(SpoofFailureReason.REPLAY_PLAYBACK_ARTIFACTS, boxyRes.reason)
        assertTrue(boxyRes.requiresNativeFallback)
    }
}

