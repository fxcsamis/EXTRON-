package com.jarvis.assistant.audio.auth

import android.app.Application
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.jarvis.assistant.audio.OwnerVoiceManager
import com.jarvis.assistant.data.memory.SdCardMemory
import com.jarvis.assistant.data.preferences.AppPreferences
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
class VoiceCryptoAndSdCardTest {

    private lateinit var ctx: Application
    private lateinit var prefs: AppPreferences
    private lateinit var sd1: File
    private lateinit var sd2: File
    private lateinit var sd3: File
    private lateinit var sd4: File
    private lateinit var testKey: SecretKey
    private var mountedCards = mutableListOf<File>()
    private var currentFingerprint = "phone-A-unique-hw-id"

    private fun vec(seed: Float): FloatArray {
        val f = FloatArray(128) { i -> ((i + 1) * seed) % 1.3f }
        return OwnerVoiceManager.averageVectors(listOf(f))!!
    }

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        prefs = AppPreferences(ctx)
        prefs.clearOwnerVoiceProfile()
        VoiceSecurityNotifier.clearHistoryForTest()
        VoiceSecurityGate.resetCountersForTest()
        VoiceCryptoStore.resetRuntimeForTesting()
        VoiceTrainingSessionManager.cancelTraining(ctx)

        sd1 = File(ctx.filesDir, "sd1_${System.nanoTime()}").apply { mkdirs() }
        sd2 = File(ctx.filesDir, "sd2_${System.nanoTime()}").apply { mkdirs() }
        sd3 = File(ctx.filesDir, "sd3_${System.nanoTime()}").apply { mkdirs() }
        sd4 = File(ctx.filesDir, "sd4_${System.nanoTime()}").apply { mkdirs() }
        mountedCards = mutableListOf(sd1)

        testKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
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
        VoiceCryptoStore.deviceFingerprintProviderForTesting = { currentFingerprint }
        VoiceCryptoStore.removableSdDirsProviderForTesting = { mountedCards.toList() }
    }

    @After
    fun tearDown() {
        VoiceCryptoStore.resetRuntimeForTesting()
        VoiceSecurityNotifier.clearHistoryForTest()
        listOf(sd1, sd2, sd3, sd4).forEach { it.deleteRecursively() }
    }

    private fun enrollAndLock(): VoiceIdentityVault {
        VoiceTrainingSessionManager.startTraining(ctx)
        val s1 = vec(0.21f)
        val s2 = vec(0.22f)
        val s3 = vec(0.20f)
        VoiceTrainingSessionManager.recordTrainingUtterance(ctx, s1)
        VoiceTrainingSessionManager.recordTrainingUtterance(ctx, s2)
        VoiceTrainingSessionManager.recordTrainingUtterance(ctx, s3)
        val res = VoiceTrainingSessionManager.completeTraining(ctx, prefs)
        assertTrue(res.completed)
        return VoiceCryptoStore.loadVerifiedVault(ctx)!!
    }

    @Test
    fun encryptedSdStorageNeverSavesRawAudioAndBlocksForeignPhone() {
        enrollAndLock()

        val sdVoiceFolder = File(File(sd1, SdCardMemory.FOLDER), "voice_profile")
        val encFile = File(sdVoiceFolder, "voice_profile.enc")
        val manifestFile = File(sdVoiceFolder, "card_manifest.json")
        assertTrue(encFile.exists())
        assertTrue(manifestFile.exists())

        // No raw PCM/WAV saved permanently anywhere in voice_profile
        val rawAudioFiles = sdVoiceFolder.listFiles().orEmpty().filter {
            it.extension.lowercase() in setOf("wav", "pcm", "mp3", "m4a", "aac")
        }
        assertTrue(rawAudioFiles.isEmpty())

        // Simulate inserting this same SD card into a DIFFERENT phone
        currentFingerprint = "foreign-phone-B-attacker"
        ctx.getSharedPreferences("arkitak_voice_auth_meta", android.content.Context.MODE_PRIVATE)
            .edit().clear().commit()
        File(ctx.filesDir, "voice_profile").deleteRecursively()
        prefs.clearOwnerVoiceProfile()

        val foreignRestore = VoiceCryptoStore.tryRestoreAuthorizedProfile(ctx, prefs)
        assertFalse(foreignRestore.restored)
        assertEquals(VoiceStorageHealth.UNAVAILABLE_FOREIGN_DEVICE, foreignRestore.health)
        assertFalse(prefs.hasOwnerVoiceProfile())
    }

    @Test
    fun tamperDetectionRejectsModifiedSdEnvelope() {
        enrollAndLock()
        val sdVoiceFolder = File(File(sd1, SdCardMemory.FOLDER), "voice_profile")
        val encFile = File(sdVoiceFolder, "voice_profile.enc")
        // Corrupt ciphertext inside JSON envelope
        val original = encFile.readText()
        encFile.writeText(original.replace("\"ct\":\"", "\"ct\":\"AA"))

        // Wipe local cache to force SD verification
        File(ctx.filesDir, "voice_profile").deleteRecursively()
        val vault = VoiceCryptoStore.loadVerifiedVault(ctx)
        assertNull(vault)
        assertEquals(VoiceStorageHealth.UNAVAILABLE_CORRUPTED_OR_TAMPERED, VoiceCryptoStore.currentHealth(ctx))
    }

    @Test
    fun reinstallOnSamePhoneAutomaticallyRestoresProfile() {
        enrollAndLock()

        // Wipe app-internal storage (simulating uninstall + fresh install on SAME hardware)
        File(ctx.filesDir, "voice_profile").deleteRecursively()
        ctx.getSharedPreferences("arkitak_voice_auth_meta", android.content.Context.MODE_PRIVATE)
            .edit().clear().commit()
        prefs.clearOwnerVoiceProfile()
        VoiceSecurityNotifier.clearHistoryForTest()

        val health = VoiceCryptoStore.initializeOnStartup(ctx, prefs)
        assertEquals(VoiceStorageHealth.ACTIVE_VERIFIED, health)
        assertTrue(prefs.hasOwnerVoiceProfile())
        assertTrue(prefs.isOwnerVoiceEnabled)
        assertTrue(VoiceCryptoStore.isVoiceAuthUsable(ctx, prefs))
    }

    @Test
    fun supportsUpToThreeAuthorizedBackupSdCardsAndRejectsFourth() {
        enrollAndLock()
        assertEquals(1, VoiceCryptoStore.getRegisteredCards(ctx).size)

        val d2 = File(File(sd2, SdCardMemory.FOLDER), "voice_profile")
        val (ok2, _) = VoiceCryptoStore.registerBackupCard(ctx, d2, "Backup #2", prefs, nativeAuthenticated = true)
        assertTrue(ok2)
        assertEquals(2, VoiceCryptoStore.getRegisteredCards(ctx).size)

        val d3 = File(File(sd3, SdCardMemory.FOLDER), "voice_profile")
        val (ok3, _) = VoiceCryptoStore.registerBackupCard(ctx, d3, "Backup #3", prefs, nativeAuthenticated = true)
        assertTrue(ok3)
        assertEquals(3, VoiceCryptoStore.getRegisteredCards(ctx).size)

        // 4th card exceeds MAX_BACKUP_CARDS (3)
        val d4 = File(File(sd4, SdCardMemory.FOLDER), "voice_profile")
        val (ok4, msg4) = VoiceCryptoStore.registerBackupCard(ctx, d4, "Backup #4", prefs, nativeAuthenticated = true)
        assertFalse(ok4)
        assertTrue(msg4.contains("3"))

        // Without native auth registration is denied
        val (unauth, _) = VoiceCryptoStore.registerBackupCard(ctx, d4, "NoAuth", prefs, nativeAuthenticated = false)
        assertFalse(unauth)
    }

    @Test
    fun sdCardRemovalImmediatelyDeactivatesVoiceLockPreservesBackupsAndReinsertionRestores() {
        enrollAndLock()
        assertTrue(VoiceCryptoStore.isVoiceAuthUsable(ctx, prefs))

        // Eject SD card -> notify exact message, Voice Auth immediately INACTIVE, encrypted SD files untouched
        VoiceSecurityNotifier.clearHistoryForTest()
        mountedCards.clear()
        SdCardStateMonitor.handleMediaAction(ctx, Intent.ACTION_MEDIA_EJECT, prefs)

        assertFalse(VoiceCryptoStore.isVoiceAuthUsable(ctx, prefs))
        assertEquals(VoiceStorageHealth.UNAVAILABLE_SD_REMOVED, VoiceCryptoStore.currentHealth(ctx))
        val alertsAfterEject = VoiceSecurityNotifier.recentHistory()
        assertTrue(alertsAfterEject.any {
            it.event == VoiceSecurityEvent.SD_CARD_REMOVED &&
                it.message == "SD card removed, voice lock inactive."
        })

        // Verify sensitive operation returns exact unavailable message while removed
        val gateWhileRemoved = VoiceSecurityGate.checkAvailability(ctx, prefs)
        assertFalse(gateWhileRemoved.allowed)
        assertEquals(
            "Voice profile unavailable. Please insert your registered SD card or restore your authorized voice profile.",
            gateWhileRemoved.message
        )

        // Backup files on sd1 remain intact for safe recovery
        val encFile = File(File(sd1, SdCardMemory.FOLDER), "voice_profile/voice_profile.enc")
        assertTrue(encFile.exists())

        // Reinsert registered SD card -> verified & restored automatically
        mountedCards.add(sd1)
        SdCardStateMonitor.handleMediaAction(ctx, Intent.ACTION_MEDIA_MOUNTED, prefs)

        assertTrue(VoiceCryptoStore.isVoiceAuthUsable(ctx, prefs))
        assertEquals(VoiceStorageHealth.ACTIVE_VERIFIED, VoiceCryptoStore.currentHealth(ctx))
        assertTrue(VoiceSecurityNotifier.recentHistory().any { it.event == VoiceSecurityEvent.SD_CARD_RESTORED })
    }

    @Test
    fun schemaV3WritesZeroPlaintextDeviceHashAndReevaluatesFailClosedOnColdRestart() {
        enrollAndLock()

        val sdVoiceFolder = File(File(sd1, SdCardMemory.FOLDER), "voice_profile")
        val manifestJson = org.json.JSONObject(File(sdVoiceFolder, "card_manifest.json").readText())
        val encJson = org.json.JSONObject(File(sdVoiceFolder, "voice_profile.enc").readText())
        val deviceHash = VoiceCryptoStore.computeDeviceBindingHash(ctx)

        // Schema v3 fields present
        assertEquals(3, manifestJson.optInt("schema"))
        assertTrue(manifestJson.optString("deviceTag").isNotBlank())
        assertTrue(manifestJson.optString("cardSalt").isNotBlank())
        assertFalse(manifestJson.has("deviceIdHash"))
        assertFalse(manifestJson.toString().contains(deviceHash))

        assertEquals(3, encJson.optInt("schema"))
        assertTrue(encJson.optString("deviceTag").isNotBlank())
        assertTrue(encJson.optString("cardSalt").isNotBlank())
        assertFalse(encJson.has("deviceIdHash"))
        assertFalse(encJson.toString().contains(deviceHash))

        // Simulate cold process restart with in-memory runtimeHealth cleared while SD card is missing
        VoiceCryptoStore.resetRuntimeForTesting()
        VoiceCryptoStore.deviceFingerprintProviderForTesting = { currentFingerprint }
        mountedCards.clear()
        VoiceCryptoStore.removableSdDirsProviderForTesting = { mountedCards.toList() }

        // Fail-closed: must NOT report INACTIVE_NOT_ENROLLED while Voice Lock is expected!
        val coldRemovedHealth = VoiceCryptoStore.currentHealth(ctx)
        assertEquals(VoiceStorageHealth.UNAVAILABLE_SD_REMOVED, coldRemovedHealth)
        assertFalse(VoiceCryptoStore.isVoiceAuthUsable(ctx, prefs))

        // Re-insert card after cold restart -> re-evaluates to ACTIVE_VERIFIED
        mountedCards.add(sd1)
        assertEquals(VoiceStorageHealth.ACTIVE_VERIFIED, SdCardStateMonitor.checkStorageHealth(ctx, prefs))
        assertTrue(VoiceCryptoStore.isVoiceAuthUsable(ctx, prefs))
    }

    @Test
    fun removeBackupCardRequiresNativeAuthAndUpdatesRegisteredCards() {
        enrollAndLock()
        val d2 = File(File(sd2, SdCardMemory.FOLDER), "voice_profile")
        val (ok2, _) = VoiceCryptoStore.registerBackupCard(ctx, d2, "Backup #2", prefs, nativeAuthenticated = true)
        assertTrue(ok2)
        val cards = VoiceCryptoStore.getRegisteredCards(ctx)
        assertEquals(2, cards.size)
        val secondId = cards.last().cardId

        val (denied, _) = VoiceCryptoStore.removeBackupCard(ctx, secondId, prefs, nativeAuthenticated = false)
        assertFalse(denied)
        assertEquals(2, VoiceCryptoStore.getRegisteredCards(ctx).size)

        val (removed, _) = VoiceCryptoStore.removeBackupCard(ctx, secondId, prefs, nativeAuthenticated = true)
        assertTrue(removed)
        assertEquals(1, VoiceCryptoStore.getRegisteredCards(ctx).size)
    }
}

