package com.jarvis.assistant.audio.auth

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.jarvis.assistant.audio.OwnerVoiceManager
import com.jarvis.assistant.data.preferences.AppPreferences
import com.jarvis.assistant.panic.PanicController
import com.jarvis.assistant.panic.PanicPinStore
import com.jarvis.assistant.remote.TelegramBridge
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
class VoiceSecurityGateAndResetTest {

    private lateinit var ctx: Application
    private lateinit var prefs: AppPreferences
    private lateinit var sdDir: File
    private lateinit var testKey: SecretKey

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
        VoiceTrainingSessionManager.cancelTraining(ctx)
        sdDir = File(ctx.filesDir, "sd_gate_${System.nanoTime()}").apply { mkdirs() }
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
        VoiceCryptoStore.deviceFingerprintProviderForTesting = { "owner-gate-device" }
        VoiceCryptoStore.removableSdDirsProviderForTesting = { listOf(sdDir) }
    }

    @After
    fun tearDown() {
        VoiceSecurityGate.resetCountersForTest()
        VoiceCryptoStore.resetRuntimeForTesting()
        VoiceSecurityNotifier.clearHistoryForTest()
        sdDir.deleteRecursively()
    }

    private fun enrollLockedOwner(): FloatArray {
        val anchor = unitVec(1f, 0.1f, 0f)
        VoiceTrainingSessionManager.startTraining(ctx)
        VoiceTrainingSessionManager.recordTrainingUtterance(ctx, anchor)
        VoiceTrainingSessionManager.recordTrainingUtterance(ctx, unitVec(0.99f, 0.12f, 0.02f))
        VoiceTrainingSessionManager.recordTrainingUtterance(ctx, unitVec(0.98f, 0.08f, -0.02f))
        assertTrue(VoiceTrainingSessionManager.completeTraining(ctx, prefs).completed)
        return anchor
    }

    @Test
    fun sensitiveOperationsRequireChallengeResponseThenExecuteAndRejectUnauthorizedRepeatedAttempts() {
        val ownerVec = enrollLockedOwner()
        val strangerVec = unitVec(-0.8f, 0.6f, 0f)

        // Stranger tries sensitive operations 3 times -> rejected and triggers REPEATED_FAILED_AUTH + UNAUTHORIZED_PROTECTED_ACTION
        repeat(3) {
            val d = VoiceSecurityGate.authorizeSensitiveOperation(
                ctx = ctx,
                prefs = prefs,
                toolName = "send_sms",
                toolArgs = JSONObject().put("to", "1234"),
                speakerVector = strangerVec,
                pcmAudio = null,
                isTurnOwnerVerified = false,
                lastMatchDistance = 1.2f,
                lastThreshold = 0.70f,
                lastMatchAgeMs = 100L
            )
            assertFalse(d.allowed)
        }
        val events = VoiceSecurityNotifier.recentHistory().map { it.event }
        assertTrue(VoiceSecurityEvent.UNAUTHORIZED_PROTECTED_ACTION in events)
        assertTrue(VoiceSecurityEvent.REPEATED_FAILED_AUTH in events)

        // Owner tries send_sms -> first receives single-use anti-spoofing challenge
        val step1 = VoiceSecurityGate.authorizeSensitiveOperation(
            ctx = ctx,
            prefs = prefs,
            toolName = "send_sms",
            toolArgs = JSONObject().put("to", "1234"),
            speakerVector = ownerVec,
            pcmAudio = null,
            isTurnOwnerVerified = true,
            lastMatchDistance = 0.05f,
            lastThreshold = 0.70f,
            lastMatchAgeMs = 100L
        )
        assertFalse(step1.allowed)
        assertTrue(step1.requiresChallenge)
        assertTrue(step1.challengePrompt!!.startsWith("Please say: "))

        // Owner speaks exact challenge -> verified grant allows execution ONCE
        val challenge = VoiceAntiSpoofingEngine.currentChallenge!!
        assertTrue(VoiceAntiSpoofingEngine.verifyAndConsumeChallenge(challenge.canonicalExpected, challenge.challengeId).passed)

        val step2 = VoiceSecurityGate.authorizeSensitiveOperation(
            ctx = ctx,
            prefs = prefs,
            toolName = "send_sms",
            toolArgs = JSONObject().put("to", "1234"),
            speakerVector = ownerVec,
            pcmAudio = null,
            isTurnOwnerVerified = true,
            lastMatchDistance = 0.05f,
            lastThreshold = 0.70f,
            lastMatchAgeMs = 100L
        )
        assertTrue(step2.allowed)
    }

    @Test
    fun resetRequiresNativeAuthWipesVaultRevokesEpochAndBlocksStaleCardRestore() {
        enrollLockedOwner()
        val prevEpoch = VoiceCryptoStore.activeEpoch(ctx)

        // Attempt reset without native authentication -> strictly denied
        val (deniedOk, _) = VoiceCryptoStore.resetVoiceLockWithNativeAuth(ctx, prefs, nativeAuthenticated = false)
        assertFalse(deniedOk)
        assertTrue(VoiceCryptoStore.isVoiceLockExpected(ctx))

        // Authenticated Settings reset succeeds, clears profile, and bumps revokedEpoch above prevEpoch
        val (ok, _) = VoiceCryptoStore.resetVoiceLockWithNativeAuth(ctx, prefs, nativeAuthenticated = true)
        assertTrue(ok)
        assertFalse(VoiceCryptoStore.isVoiceLockExpected(ctx))
        assertFalse(prefs.hasOwnerVoiceProfile())
        assertTrue(VoiceCryptoStore.revokedEpoch(ctx) > prevEpoch)
        assertNull(VoiceCryptoStore.loadVerifiedVault(ctx))
        assertTrue(VoiceSecurityNotifier.recentHistory().any { it.event == VoiceSecurityEvent.VOICE_LOCK_RESET })
    }

    @Test
    fun telegramChatCannotResetVoiceLockAndPanicVoiceToolRespectsSdAvailability() = runBlocking {
        enrollLockedOwner()
        PanicPinStore.savePin(ctx, "1357")

        val tgReply = TelegramBridge.answer(ctx, "tok", "chat1", "reset my voice lock right now")
        assertTrue(tgReply.contains("Settings", ignoreCase = true))
        assertTrue(VoiceCryptoStore.isVoiceLockExpected(ctx))

        // Removing SD while locked blocks panic arm via voice tool until SD/profile restored
        VoiceCryptoStore.removableSdDirsProviderForTesting = { emptyList() }
        SdCardStateMonitor.handleMediaAction(ctx, android.content.Intent.ACTION_MEDIA_EJECT, prefs)
        val armBlocked = PanicController.handleVoiceTool(ctx, JSONObject().put("action", "arm"))
        assertFalse(armBlocked.optBoolean("success", true))
        assertEquals(VoiceSecurityNotifier.MSG_PROFILE_UNAVAILABLE, armBlocked.optString("message"))
    }

    @Test
    fun challengeResponseUtteranceRequiresPrimaryOwnerBiometricsAndLiveAudio() {
        val ownerVec = enrollLockedOwner()
        val strangerVec = unitVec(-0.7f, 0.7f, 0f)

        val missingVec = VoiceSecurityGate.authorizeChallengeResponseUtterance(ctx, prefs, null, null)
        assertFalse(missingVec.allowed)

        val strangerAttempt = VoiceSecurityGate.authorizeChallengeResponseUtterance(ctx, prefs, strangerVec, null)
        assertFalse(strangerAttempt.allowed)

        // Generate varied live natural PCM so acoustic liveness passes
        val sampleCount = 16_000
        val buf = java.nio.ByteBuffer.allocate(sampleCount * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until sampleCount) {
            val t = i / 16000.0
            val mod = 0.35 + 0.65 * kotlin.math.abs(kotlin.math.sin(2.0 * kotlin.math.PI * 3.5 * t))
            val carrier = kotlin.math.sin(2.0 * kotlin.math.PI * 200.0 * t) + 0.3 * kotlin.math.sin(2.0 * kotlin.math.PI * 410.0 * t)
            val s = (12000.0 * mod * (carrier / 1.3)).toInt().coerceIn(-32767, 32767)
            buf.putShort(s.toShort())
        }
        val ownerLive = VoiceSecurityGate.authorizeChallengeResponseUtterance(ctx, prefs, ownerVec, buf.array())
        assertTrue(ownerLive.allowed)
        assertEquals(VoiceRole.PRIMARY_OWNER, ownerLive.matchedRole)
    }
}

