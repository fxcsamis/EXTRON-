package com.jarvis.assistant.audio.auth

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.jarvis.assistant.audio.OwnerVoiceManager
import com.jarvis.assistant.data.preferences.AppPreferences
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class VoiceTrainingAndIsolationTest {

    private lateinit var ctx: Application
    private lateinit var prefs: AppPreferences
    private lateinit var sdDir: File
    private lateinit var testKey: SecretKey

    private fun makeVec(seed: FloatArray): FloatArray {
        val out = FloatArray(128)
        for (i in out.indices) {
            out[i] = seed[i % seed.size]
        }
        return OwnerVoiceManager.averageVectors(listOf(out))!!
    }

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        prefs = AppPreferences(ctx)
        prefs.clearOwnerVoiceProfile()
        VoiceSecurityNotifier.clearHistoryForTest()
        VoiceSecurityGate.resetCountersForTest()
        VoiceCryptoStore.resetRuntimeForTesting()
        sdDir = File(ctx.filesDir, "test_sd_training_${System.nanoTime()}").apply { mkdirs() }
        val gen = KeyGenerator.getInstance("AES").apply { init(256) }
        testKey = gen.generateKey()
        VoiceCryptoStore.cryptoProviderForTesting = object : VoiceCryptoProvider {
            override fun encryptLocal(aad: ByteArray, plaintext: ByteArray): ByteArray {
                val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
                val c = Cipher.getInstance("AES/GCM/NoPadding")
                c.init(Cipher.ENCRYPT_MODE, testKey, GCMParameterSpec(128, iv))
                c.updateAAD(aad)
                val ct = c.doFinal(plaintext)
                return ByteArray(1 + 12 + ct.size).apply {
                    this[0] = 12
                    System.arraycopy(iv, 0, this, 1, 12)
                    System.arraycopy(ct, 0, this, 13, ct.size)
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
        VoiceCryptoStore.deviceFingerprintProviderForTesting = { "device-pixel-owner-01" }
        VoiceCryptoStore.removableSdDirsProviderForTesting = { listOf(sdDir) }
        VoiceTrainingSessionManager.cancelTraining(ctx)
    }

    @After
    fun tearDown() {
        VoiceTrainingSessionManager.cancelTraining(ctx)
        VoiceCryptoStore.resetRuntimeForTesting()
        VoiceSecurityNotifier.clearHistoryForTest()
        sdDir.deleteRecursively()
    }

    @Test
    fun trainingLifecycleStartsIsolatesOtherSpeakersAndLocksWithExactMessage() {
        assertTrue(VoiceTrainingSessionManager.isTrainingStartCommand("Voice training on"))
        assertTrue(VoiceTrainingSessionManager.isTrainingCompleteCommand("Voice training done"))
        assertTrue(VoiceTrainingSessionManager.isTrainingCompleteCommand("Lock my voice in"))

        val startMsg = VoiceTrainingSessionManager.startTraining(ctx)
        assertTrue(VoiceTrainingSessionManager.isTrainingActive(ctx))
        assertTrue(startMsg.contains("Voice training", ignoreCase = true))

        val ownerVec1 = makeVec(floatArrayOf(1f, 0.2f, -0.1f, 0.4f))
        val ownerVec2 = makeVec(floatArrayOf(0.98f, 0.22f, -0.09f, 0.41f))
        val ownerVec3 = makeVec(floatArrayOf(0.97f, 0.19f, -0.12f, 0.39f))
        val strangerVec1 = makeVec(floatArrayOf(-0.9f, -0.5f, 0.8f, -0.3f))
        val strangerVec2 = makeVec(floatArrayOf(-0.88f, -0.52f, 0.78f, -0.28f))

        // Capture sample 1 (owner)
        val r1 = VoiceTrainingSessionManager.recordTrainingUtterance(ctx, ownerVec1)
        assertTrue(r1.acceptedForOwner)
        assertEquals(1, r1.ownerSampleCount)

        // Stranger talks twice during active training -> isolated & rejected
        val s1 = VoiceTrainingSessionManager.recordTrainingUtterance(ctx, strangerVec1)
        assertFalse(s1.acceptedForOwner)
        assertEquals(1, s1.separatedOtherSpeakerCount)

        val s2 = VoiceTrainingSessionManager.recordTrainingUtterance(ctx, strangerVec2)
        assertFalse(s2.acceptedForOwner)
        assertEquals(2, s2.separatedOtherSpeakerCount)

        // Owner completes sample 2 and 3
        val r2 = VoiceTrainingSessionManager.recordTrainingUtterance(ctx, ownerVec2)
        assertTrue(r2.acceptedForOwner)
        val r3 = VoiceTrainingSessionManager.recordTrainingUtterance(ctx, ownerVec3)
        assertTrue(r3.acceptedForOwner)
        assertEquals(3, r3.ownerSampleCount)

        // Too few cannot lock
        val doneRes = VoiceTrainingSessionManager.completeTraining(ctx, prefs)
        assertTrue(doneRes.completed)
        assertEquals("Voice training complete, My King.", doneRes.announcement)
        assertEquals(2, doneRes.separatedSpeakerCount)
        assertFalse(VoiceTrainingSessionManager.isTrainingActive(ctx))

        // Verify vault saved & encrypted without any stranger vector contamination
        val vault = VoiceCryptoStore.loadVerifiedVault(ctx)
        assertNotNull(vault)
        val primary = vault!!.primaryOwner!!
        assertEquals(3, primary.enrolledSamples.size)
        for (sample in primary.enrolledSamples) {
            assertTrue(OwnerVoiceManager.calculateCosineDistance(sample, ownerVec1) < 0.15f)
            assertTrue(OwnerVoiceManager.calculateCosineDistance(sample, strangerVec1) > 0.70f)
        }

        // Verify Telegram notifications fired for training start, completion, and lock activation
        val events = VoiceSecurityNotifier.recentHistory().map { it.event }
        assertTrue(VoiceSecurityEvent.VOICE_TRAINING_STARTED in events)
        assertTrue(VoiceSecurityEvent.VOICE_TRAINING_COMPLETE in events)
        assertTrue(VoiceSecurityEvent.VOICE_LOCK_ACTIVATED in events)
    }

    @Test
    fun trainingStatePersistsAcrossAppRestartAndRebootMirror() {
        VoiceTrainingSessionManager.startTraining(ctx)
        val ownerVec1 = makeVec(floatArrayOf(0.8f, 0.5f, 0.1f, -0.2f))
        VoiceTrainingSessionManager.recordTrainingUtterance(ctx, ownerVec1)

        // Simulate clearing SharedPreferences in memory / fresh boot needing mirror JSON file recovery
        ctx.getSharedPreferences("arkitak_voice_training", android.content.Context.MODE_PRIVATE)
            .edit().clear().commit()

        assertTrue(VoiceTrainingSessionManager.isTrainingActive(ctx))
        assertEquals(1, VoiceTrainingSessionManager.ownerSampleCount(ctx))
    }

    @Test
    fun forbiddenResetCommandsByVoiceOrChatAreAlwaysMatchedAndBlocked() {
        assertTrue(VoiceTrainingSessionManager.isForbiddenResetCommand("ARKITAK reset my voice lock"))
        assertTrue(VoiceTrainingSessionManager.isForbiddenResetCommand("Disable voice profile now"))
        assertTrue(VoiceTrainingSessionManager.isForbiddenResetCommand("Turn off owner voice lock"))
        assertTrue(VoiceTrainingSessionManager.isForbiddenResetCommand("Delete my voice auth"))
        assertFalse(VoiceTrainingSessionManager.isForbiddenResetCommand("Voice training on"))
        assertFalse(VoiceTrainingSessionManager.isForbiddenResetCommand("What is the weather"))
    }

    @Test
    fun trainingIgnoresQuietAmbientNoiseAndShortBumpsBeforeSeedingOwnerAnchor() {
        VoiceTrainingSessionManager.startTraining(ctx)
        val noiseVec = makeVec(floatArrayOf(-0.6f, 0.7f, -0.3f, 0.2f))
        val ownerVec = makeVec(floatArrayOf(0.95f, 0.15f, -0.1f, 0.3f))

        // Quiet low-RMS ambient noise (rms ~ 0.002 < 0.012) must be rejected without seeding samples[0]
        val quietPcm = ByteArray(16_000) { i -> (if (i % 2 == 0) 40 else 0).toByte() }
        val quietOutcome = VoiceTrainingSessionManager.recordTrainingUtterance(ctx, noiseVec, quietPcm)
        assertFalse(quietOutcome.acceptedForOwner)
        assertEquals(0, VoiceTrainingSessionManager.ownerSampleCount(ctx))

        // Very short bump (< 250ms = 8000 bytes at 16kHz 16-bit) must also be rejected
        val shortBumpPcm = ByteArray(3200) { 0x20 }
        val shortOutcome = VoiceTrainingSessionManager.recordTrainingUtterance(ctx, noiseVec, shortBumpPcm)
        assertFalse(shortOutcome.acceptedForOwner)
        assertEquals(0, VoiceTrainingSessionManager.ownerSampleCount(ctx))

        // Clear owner speech seeds sample #1 cleanly
        val buf = java.nio.ByteBuffer.allocate(16_000 * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until 16_000) {
            val t = i / 16000.0
            val mod = 0.35 + 0.65 * kotlin.math.abs(kotlin.math.sin(2.0 * kotlin.math.PI * 3.8 * t))
            val s = (11000.0 * mod * kotlin.math.sin(2.0 * kotlin.math.PI * 215.0 * t)).toInt().coerceIn(-32767, 32767)
            buf.putShort(s.toShort())
        }
        val accepted = VoiceTrainingSessionManager.recordTrainingUtterance(ctx, ownerVec, buf.array())
        assertTrue(accepted.acceptedForOwner)
        assertEquals(1, VoiceTrainingSessionManager.ownerSampleCount(ctx))
    }
}

