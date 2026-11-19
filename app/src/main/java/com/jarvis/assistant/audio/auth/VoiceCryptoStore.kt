package com.jarvis.assistant.audio.auth

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.provider.Settings
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import com.jarvis.assistant.data.memory.SdCardMemory
import com.jarvis.assistant.data.preferences.AppPreferences
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

interface VoiceCryptoProvider {
    fun encryptLocal(aad: ByteArray, plaintext: ByteArray): ByteArray
    fun decryptLocal(aad: ByteArray, encryptedBlob: ByteArray): ByteArray
}

enum class VoiceStorageHealth {
    INACTIVE_NOT_ENROLLED,
    ACTIVE_VERIFIED,
    UNAVAILABLE_SD_REMOVED,
    UNAVAILABLE_CORRUPTED_OR_TAMPERED,
    UNAVAILABLE_FOREIGN_DEVICE
}

data class SdRestoreOutcome(
    val restored: Boolean,
    val health: VoiceStorageHealth,
    val message: String,
    val restoredCardId: String? = null
)

/**
 * Encrypts and stores ARKITAK's Voice Identity Vault permanently in Android Keystore-protected
 * storage and registered SD card folders, bound cryptographically to this device & signed card
 * manifests (up to 3 authorized backup cards). Never persists raw audio PCM/WAV.
 */
object VoiceCryptoStore {
    private const val TAG = "VoiceCryptoStore"
    private const val PREF_META = "arkitak_voice_auth_meta"
    private const val KEYSTORE_ALIAS = "arkitak_owner_voice_master_v1"
    private const val VOICE_FOLDER = "voice_profile"
    private const val PROFILE_ENC_FILE = "voice_profile.enc"
    private const val LOCAL_VAULT_FILE = "owner_voice_vault.enc"
    private const val CARD_MANIFEST_FILE = "card_manifest.json"
    private const val GCM_IV_LEN = 12
    private const val GCM_TAG_BITS = 128

    const val MAX_BACKUP_CARDS = 3

    private const val K_EXPECTED_LOCKED = "voice_lock_expected"
    private const val K_SD_REQUIRED = "voice_sd_required"
    private const val K_ACTIVE_EPOCH = "voice_active_epoch"
    private const val K_REVOKED_EPOCH = "voice_revoked_epoch"
    private const val K_BOUND_DEVICE_HASH = "voice_bound_device_hash"
    private const val K_PRIMARY_CARD_ID = "voice_primary_card_id"
    private const val K_REGISTERED_CARDS_JSON = "voice_registered_cards"
    private const val K_LAST_HEALTH = "voice_last_health"
    private const val PBKDF2_ITERATIONS = 20_000

    @Volatile var cryptoProviderForTesting: VoiceCryptoProvider? = null
    @Volatile var deviceFingerprintProviderForTesting: ((Context) -> String)? = null
    @Volatile var removableSdDirsProviderForTesting: ((Context) -> List<File>)? = null

    private fun metaPrefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(PREF_META, Context.MODE_PRIVATE)

    // ------------------------------------------------------------------ runtime health tracking

    @Volatile private var runtimeHealth: VoiceStorageHealth = VoiceStorageHealth.INACTIVE_NOT_ENROLLED
    @Volatile private var runtimeStatusNote: String = ""

    private fun setRuntimeHealth(ctx: Context, health: VoiceStorageHealth, note: String) {
        runtimeHealth = health
        runtimeStatusNote = note
        metaPrefs(ctx).edit().putString(K_LAST_HEALTH, health.name).apply()
    }

    fun currentHealth(ctx: Context): VoiceStorageHealth {
        val app = ctx.applicationContext
        com.jarvis.assistant.audio.OwnerVoiceManager.recordAppContext(app)
        if (!isVoiceLockExpected(app)) return VoiceStorageHealth.INACTIVE_NOT_ENROLLED
        val current = runtimeHealth
        if (current != VoiceStorageHealth.INACTIVE_NOT_ENROLLED) return current
        // Cold process restart while locked: re-verify immediately fail-closed instead of reporting stale INACTIVE
        return SdCardStateMonitor.checkStorageHealth(app, AppPreferences(app), triggeredByRemovalEvent = false)
    }

    fun currentStatusNote(): String = runtimeStatusNote

    fun isVoiceAuthUsable(ctx: Context, prefs: AppPreferences): Boolean {
        val app = ctx.applicationContext
        com.jarvis.assistant.audio.OwnerVoiceManager.recordAppContext(app)
        if (!isVoiceLockExpected(app) || !prefs.isOwnerVoiceEnabled || !prefs.hasOwnerVoiceProfile()) return false
        return currentHealth(app) == VoiceStorageHealth.ACTIVE_VERIFIED
    }

    fun isVoiceLockExpected(ctx: Context): Boolean {
        com.jarvis.assistant.audio.OwnerVoiceManager.recordAppContext(ctx.applicationContext)
        return metaPrefs(ctx).getBoolean(K_EXPECTED_LOCKED, false)
    }

    fun activeEpoch(ctx: Context): Long =
        metaPrefs(ctx).getLong(K_ACTIVE_EPOCH, 0L)

    fun revokedEpoch(ctx: Context): Long =
        metaPrefs(ctx).getLong(K_REVOKED_EPOCH, 0L)

    // ------------------------------------------------------------------ Android Keystore + HKDF binding

    private fun getProvider(): VoiceCryptoProvider = cryptoProviderForTesting ?: AndroidKeystoreCryptoProvider

    private object AndroidKeystoreCryptoProvider : VoiceCryptoProvider {
        private fun getOrCreateKey(): SecretKey {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val existing = ks.getKey(KEYSTORE_ALIAS, null) as? SecretKey
            if (existing != null) return existing
            val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            val spec = KeyGenParameterSpec.Builder(
                KEYSTORE_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            gen.init(spec)
            return gen.generateKey()
        }

        override fun encryptLocal(aad: ByteArray, plaintext: ByteArray): ByteArray {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            cipher.updateAAD(aad)
            val iv = cipher.iv
            val ct = cipher.doFinal(plaintext)
            return ByteArray(1 + iv.size + ct.size).apply {
                this[0] = iv.size.toByte()
                System.arraycopy(iv, 0, this, 1, iv.size)
                System.arraycopy(ct, 0, this, 1 + iv.size, ct.size)
            }
        }

        override fun decryptLocal(aad: ByteArray, encryptedBlob: ByteArray): ByteArray {
            require(encryptedBlob.size > 2) { "Corrupted local encrypted vault" }
            val ivLen = encryptedBlob[0].toInt() and 0xFF
            require(ivLen in 8..32 && encryptedBlob.size > 1 + ivLen) { "Invalid GCM IV header" }
            val iv = encryptedBlob.copyOfRange(1, 1 + ivLen)
            val ct = encryptedBlob.copyOfRange(1 + ivLen, encryptedBlob.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(aad)
            return cipher.doFinal(ct)
        }
    }

    /**
     * Computes a stable device-bound fingerprint hash specific to THIS phone + signing cert.
     * Any other physical phone has a different ANDROID_ID / hardware signature, preventing
     * cross-device SD cloning or unauthorized swap-in.
     */
    fun computeDeviceBindingHash(ctx: Context): String {
        val override = deviceFingerprintProviderForTesting?.invoke(ctx)
        if (!override.isNullOrBlank()) return sha256Hex(override.toByteArray(Charsets.UTF_8))

        val app = ctx.applicationContext
        val androidId = try {
            Settings.Secure.getString(app.contentResolver, Settings.Secure.ANDROID_ID).orEmpty()
        } catch (_: Exception) { "" }
        val certDigest = try {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
                    .signingInfo?.apkContentsSigners?.firstOrNull()?.toByteArray()
            } else {
                @Suppress("DEPRECATION")
                app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_SIGNATURES)
                    .signatures?.firstOrNull()?.toByteArray()
            }
            if (info != null) sha256Hex(info) else "unsigned"
        } catch (_: Exception) { "no-cert" }
        val hw = "${Build.BOARD}|${Build.BRAND}|${Build.HARDWARE}|${Build.MODEL}|$androidId|$certDigest"
        return sha256Hex(hw.toByteArray(Charsets.UTF_8))
    }

    private fun generateCardSalt(): String {
        val bytes = ByteArray(24)
        SecureRandom().nextBytes(bytes)
        return Base64.encodeToString(bytes, Base64.NO_WRAP)
    }

    /** Salted device binding tag written to SD instead of plaintext [deviceHash]. */
    internal fun computeDeviceTag(deviceHash: String, cardId: String, cardSalt: String): String =
        sha256Hex("TAG-v3|$deviceHash|$cardId|$cardSalt".toByteArray(Charsets.UTF_8))

    /** Schema v3 PBKDF2-HMAC-SHA256 512-bit key derivation split into AES-256 + HMAC-SHA256 keys. */
    private fun deriveCardKeysV3(deviceHash: String, cardId: String, cardSalt: String): Pair<SecretKey, ByteArray> {
        val salt = sha256Raw("ARKITAK-VOICE-v3|$cardId|$cardSalt".toByteArray(Charsets.UTF_8))
        val spec = PBEKeySpec(deviceHash.toCharArray(), salt, PBKDF2_ITERATIONS, 512)
        val raw = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        val aesMaterial = raw.copyOfRange(0, 32)
        val macMaterial = raw.copyOfRange(32, 64)
        return SecretKeySpec(aesMaterial, "AES") to macMaterial
    }

    /** Legacy v2 key derivation kept solely for backward-compatible vault migration/reading. */
    private fun deriveCardKeysV2(deviceHash: String, cardId: String): Pair<SecretKey, ByteArray> {
        val encMaterial = sha256Raw("ARKITAK-VOICE-ENC-v2|$deviceHash|$cardId".toByteArray(Charsets.UTF_8))
        val macMaterial = sha256Raw("ARKITAK-VOICE-MAC-v2|$deviceHash|$cardId".toByteArray(Charsets.UTF_8))
        return SecretKeySpec(encMaterial, "AES") to macMaterial
    }

    private fun computeCardManifestHmacV3(
        deviceHash: String,
        cardId: String,
        cardSalt: String,
        deviceTag: String,
        epoch: Long
    ): String {
        val (_, macKey) = deriveCardKeysV3(deviceHash, cardId, cardSalt)
        val payload = "MANIFEST-v3|$cardId|$deviceTag|$epoch".toByteArray(Charsets.UTF_8)
        return Base64.encodeToString(hmacSha256(macKey, payload), Base64.NO_WRAP)
    }

    private fun computeCardManifestHmacV2(deviceHash: String, cardId: String, epoch: Long): String {
        val (_, macKey) = deriveCardKeysV2(deviceHash, cardId)
        val payload = "MANIFEST|$cardId|$deviceHash|$epoch".toByteArray(Charsets.UTF_8)
        return Base64.encodeToString(hmacSha256(macKey, payload), Base64.NO_WRAP)
    }

    // ------------------------------------------------------------------ storage / SD card discovery

    /**
     * Discovers removable SD card ARKITAK voice directories, deduplicated per physical SD volume
     * so a single physical SD card never double-counts or splits across two roots.
     * In tests, [removableSdDirsProviderForTesting] can point directly at Robolectric shadow mounts.
     */
    fun discoverRemovableSdVoiceDirs(ctx: Context): List<File> {
        val injected = removableSdDirsProviderForTesting?.invoke(ctx)
        if (injected != null) {
            return injected.distinctBy { it.absolutePath }.map { File(File(it, SdCardMemory.FOLDER), VOICE_FOLDER) }
        }
        val app = ctx.applicationContext
        val granted = SdCardMemory.allFilesGranted(app)
        val byVolume = LinkedHashMap<String, File>()
        val dirs = try { app.getExternalFilesDirs(null) } catch (_: Exception) { emptyArray<File?>() }
        for (d in dirs) {
            if (d == null) continue
            val removable = try { Environment.isExternalStorageRemovable(d) } catch (_: Exception) { false }
            val mounted = try { Environment.getExternalStorageState(d) == Environment.MEDIA_MOUNTED } catch (_: Exception) { false }
            if (removable && mounted) {
                val volRoot = d.absolutePath.substringBefore("/Android/").ifBlank { d.absolutePath }
                val primaryDir = if (granted) {
                    File(File(volRoot, SdCardMemory.FOLDER), VOICE_FOLDER)
                } else {
                    File(File(d, SdCardMemory.FOLDER), VOICE_FOLDER)
                }
                // Pick the canonical persistent directory per removable physical SD volume
                if (!byVolume.containsKey(volRoot)) {
                    byVolume[volRoot] = primaryDir
                }
            }
        }
        return byVolume.values.toList()
    }

    /** All storage voice dirs (removable SD cards first, then fallback app-local vault mirror when no SD present). */
    internal fun discoverAllBackupVoiceDirs(ctx: Context): List<File> {
        val out = LinkedHashSet<File>()
        out.addAll(discoverRemovableSdVoiceDirs(ctx))
        // Note: if removable SD card(s) exist, use only those for SD backup; only use shared storage mirror when granted
        return out.toList()
    }

    private fun localVaultFile(ctx: Context): File {
        val dir = File(ctx.applicationContext.filesDir, VOICE_FOLDER).apply { mkdirs() }
        return File(dir, LOCAL_VAULT_FILE)
    }

    // ------------------------------------------------------------------ save & encrypt

    /**
     * Persists the VoiceIdentityVault encrypted into local Keystore vault AND onto all registered
     * (or currently mounted primary) SD cards. Never saves raw audio samples.
     */
    @Synchronized
    fun saveVault(
        ctx: Context,
        vault: VoiceIdentityVault,
        prefs: AppPreferences,
        autoRegisterMountedSd: Boolean = true
    ): Boolean {
        val app = ctx.applicationContext
        val deviceHash = computeDeviceBindingHash(app)
        val existingEpoch = maxOf(activeEpoch(app), vault.epoch).coerceAtLeast(revokedEpoch(app) + 1L)
        val updatedOwner = vault.primaryOwner?.copy(deviceIdHash = deviceHash, epoch = existingEpoch)
            ?: return false

        // Register currently mounted SD card if none registered yet & autoRegister enabled
        val cards = vault.authorizedCards.toMutableList()
        val mountedSdDirs = discoverRemovableSdVoiceDirs(app)
        val existingDirsByCardId = HashMap<String, File>()
        for (dir in mountedSdDirs) {
            val manifest = readCardManifest(dir)
            if (manifest != null) existingDirsByCardId[manifest.optString("cardId")] = dir
        }

        if (autoRegisterMountedSd && cards.isEmpty() && mountedSdDirs.isNotEmpty()) {
            val firstDir = mountedSdDirs.first()
            val reg = buildNewCardRecord(app, firstDir, "Primary SD Card", existingEpoch, deviceHash)
            if (reg != null) {
                cards.add(reg)
                existingDirsByCardId[reg.cardId] = firstDir
            }
        }

        val normalizedCards = cards.distinctBy { it.cardId }.take(MAX_BACKUP_CARDS).map { card ->
            if (card.cardSalt.isBlank()) card.copy(cardSalt = generateCardSalt()) else card
        }

        val finalVault = vault.copy(
            schemaVersion = 3,
            primaryOwner = updatedOwner,
            authorizedCards = normalizedCards,
            epoch = existingEpoch,
            updatedAt = System.currentTimeMillis()
        )
        val jsonBytes = finalVault.toJson().toString().toByteArray(Charsets.UTF_8)

        // 1. Save local Keystore-encrypted copy
        val localOk = try {
            val aad = "LOCAL|$deviceHash|$existingEpoch".toByteArray(Charsets.UTF_8)
            val blob = getProvider().encryptLocal(aad, jsonBytes)
            writeBytesAtomic(localVaultFile(app), blob)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed writing local encrypted voice vault: ${e.message}", e)
            false
        }

        // 2. Write encrypted copy + HMAC envelope to every mounted registered SD card
        var sdWrittenCount = 0
        for (card in finalVault.authorizedCards) {
            val dir = existingDirsByCardId[card.cardId]
                ?: mountedSdDirs.firstOrNull { it.absolutePath == card.pathHint }
                ?: continue
            if (writeEncryptedToCardDir(dir, card, deviceHash, existingEpoch, jsonBytes)) {
                sdWrittenCount++
            }
        }

        // Sync runtime preferences centroid for fast cosine scoring (no plaintext archive stored on SD)
        prefs.saveOwnerVoiceProfile(updatedOwner.adaptedEmbedding, updatedOwner.allSamples())
        prefs.ownerVoiceEnrollCount = updatedOwner.enrolledSamples.size
        prefs.ownerVoiceCalibrated = updatedOwner.calibratedThreshold
        prefs.isOwnerVoiceEnabled = true

        val requiresSd = finalVault.authorizedCards.isNotEmpty()
        metaPrefs(app).edit()
            .putBoolean(K_EXPECTED_LOCKED, true)
            .putBoolean(K_SD_REQUIRED, requiresSd)
            .putLong(K_ACTIVE_EPOCH, existingEpoch)
            .putString(K_BOUND_DEVICE_HASH, deviceHash)
            .putString(K_PRIMARY_CARD_ID, finalVault.authorizedCards.firstOrNull()?.cardId.orEmpty())
            .putString(K_REGISTERED_CARDS_JSON, cardsToJsonString(finalVault.authorizedCards))
            .apply()

        val targetHealth = if (!requiresSd || sdWrittenCount > 0) {
            VoiceStorageHealth.ACTIVE_VERIFIED
        } else {
            VoiceStorageHealth.UNAVAILABLE_SD_REMOVED
        }
        val targetNote = if (targetHealth == VoiceStorageHealth.ACTIVE_VERIFIED) {
            "Encrypted profile verified ($sdWrittenCount SD card(s) synced)."
        } else {
            VoiceSecurityNotifier.MSG_PROFILE_UNAVAILABLE
        }
        setRuntimeHealth(app, targetHealth, targetNote)
        return localOk || sdWrittenCount > 0
    }

    private fun buildNewCardRecord(
        ctx: Context,
        dir: File,
        label: String,
        epoch: Long,
        deviceHash: String
    ): AuthorizedBackupCard? {
        return try {
            if (!dir.exists() && !dir.mkdirs()) return null
            val existingManifest = readCardManifest(dir)
            val cardId = existingManifest?.optString("cardId")?.takeIf { it.isNotBlank() }
                ?: UUID.randomUUID().toString()
            val cardSalt = existingManifest?.optString("cardSalt")?.takeIf { it.isNotBlank() }
                ?: generateCardSalt()
            val deviceTag = computeDeviceTag(deviceHash, cardId, cardSalt)
            val hmac = computeCardManifestHmacV3(deviceHash, cardId, cardSalt, deviceTag, epoch)
            val registeredAt = System.currentTimeMillis()
            val manifest = JSONObject()
                .put("schema", 3)
                .put("cardId", cardId)
                .put("label", label)
                .put("cardSalt", cardSalt)
                .put("deviceTag", deviceTag)
                .put("epoch", epoch)
                .put("registeredAt", registeredAt)
                .put("revoked", false)
                .put("cardAuthHmac", hmac)
            writeTextAtomic(File(dir, CARD_MANIFEST_FILE), manifest.toString(2))
            AuthorizedBackupCard(
                cardId = cardId,
                label = label,
                pathHint = dir.absolutePath,
                deviceIdHash = deviceHash,
                epoch = epoch,
                registeredAt = registeredAt,
                cardHmac = hmac,
                cardSalt = cardSalt
            )
        } catch (e: Exception) {
            Log.e(TAG, "Card registration failed at ${dir.path}: ${e.message}", e)
            null
        }
    }

    private fun writeEncryptedToCardDir(
        dir: File,
        card: AuthorizedBackupCard,
        deviceHash: String,
        epoch: Long,
        plaintextJson: ByteArray
    ): Boolean {
        return try {
            if (!dir.exists() && !dir.mkdirs()) return false
            val salt = card.cardSalt.ifBlank { generateCardSalt() }
            val deviceTag = computeDeviceTag(deviceHash, card.cardId, salt)
            val hmacManifest = computeCardManifestHmacV3(deviceHash, card.cardId, salt, deviceTag, epoch)
            val manifest = JSONObject()
                .put("schema", 3)
                .put("cardId", card.cardId)
                .put("label", card.label)
                .put("cardSalt", salt)
                .put("deviceTag", deviceTag)
                .put("epoch", epoch)
                .put("registeredAt", card.registeredAt)
                .put("revoked", false)
                .put("cardAuthHmac", hmacManifest)
            writeTextAtomic(File(dir, CARD_MANIFEST_FILE), manifest.toString(2))

            val (aesKey, macKey) = deriveCardKeysV3(deviceHash, card.cardId, salt)
            val iv = ByteArray(GCM_IV_LEN).apply { SecureRandom().nextBytes(this) }
            val aad = "SD_CARD_v3|${card.cardId}|$deviceTag|$epoch".toByteArray(Charsets.UTF_8)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, aesKey, GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(aad)
            val ct = cipher.doFinal(plaintextJson)

            val macInput = aad + iv + ct
            val envelopeHmac = hmacSha256(macKey, macInput)

            val env = JSONObject()
                .put("schema", 3)
                .put("cardId", card.cardId)
                .put("cardSalt", salt)
                .put("deviceTag", deviceTag)
                .put("epoch", epoch)
                .put("iv", Base64.encodeToString(iv, Base64.NO_WRAP))
                .put("ct", Base64.encodeToString(ct, Base64.NO_WRAP))
                .put("hmac", Base64.encodeToString(envelopeHmac, Base64.NO_WRAP))
            writeTextAtomic(File(dir, PROFILE_ENC_FILE), env.toString())
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed writing encrypted profile to SD card ${dir.path}: ${e.message}", e)
            false
        }
    }

    // ------------------------------------------------------------------ load & verify

    fun loadVerifiedVault(ctx: Context): VoiceIdentityVault? {
        val app = ctx.applicationContext
        val deviceHash = computeDeviceBindingHash(app)
        val minEpoch = revokedEpoch(app)
        val registeredCards = getRegisteredCards(app)
        val mountedSdDirs = discoverRemovableSdVoiceDirs(app)

        // Check registered SD card requirement first
        if (metaPrefs(app).getBoolean(K_SD_REQUIRED, false) && registeredCards.isNotEmpty()) {
            val verifiedFromSd = loadFromRegisteredSdDirs(app, deviceHash, minEpoch, registeredCards, mountedSdDirs)
            if (verifiedFromSd != null) {
                setRuntimeHealth(app, VoiceStorageHealth.ACTIVE_VERIFIED, "SD card verified.")
                return verifiedFromSd
            }
            // If SD card dirs are mounted yet none verified -> determine corruption vs foreign vs missing
            val anyCandidateFiles = mountedSdDirs.any { File(it, PROFILE_ENC_FILE).exists() }
            if (anyCandidateFiles) {
                return null
            }
            setRuntimeHealth(app, VoiceStorageHealth.UNAVAILABLE_SD_REMOVED, VoiceSecurityNotifier.MSG_PROFILE_UNAVAILABLE)
            return null
        }

        // Fall back to local Keystore-encrypted vault when no SD card was bound
        val epoch = activeEpoch(app).coerceAtLeast(1L)
        val localFile = localVaultFile(app)
        if (!localFile.exists()) return null
        return try {
            val aad = "LOCAL|$deviceHash|$epoch".toByteArray(Charsets.UTF_8)
            val plain = getProvider().decryptLocal(aad, localFile.readBytes())
            val vault = VoiceIdentityVault.fromJson(JSONObject(String(plain, Charsets.UTF_8)))
            if (vault.epoch <= minEpoch || vault.primaryOwner?.deviceIdHash != deviceHash) {
                setRuntimeHealth(app, VoiceStorageHealth.UNAVAILABLE_CORRUPTED_OR_TAMPERED, VoiceSecurityNotifier.MSG_PROFILE_UNAVAILABLE)
                null
            } else {
                setRuntimeHealth(app, VoiceStorageHealth.ACTIVE_VERIFIED, "Local Keystore vault verified.")
                vault
            }
        } catch (e: Exception) {
            Log.w(TAG, "Local voice vault verification failed: ${e.message}")
            setRuntimeHealth(app, VoiceStorageHealth.UNAVAILABLE_CORRUPTED_OR_TAMPERED, VoiceSecurityNotifier.MSG_PROFILE_UNAVAILABLE)
            null
        }
    }

    /**
     * Restores the encrypted Owner Voice Profile on fresh install or after SD card reinsertion.
     * Enforces cryptographic device binding, HMAC integrity, Keystore/card key verification,
     * registered card validation, and reset-epoch revocation checks.
     */
    @Synchronized
    fun tryRestoreAuthorizedProfile(ctx: Context, prefs: AppPreferences): SdRestoreOutcome {
        val app = ctx.applicationContext
        val deviceHash = computeDeviceBindingHash(app)
        val minEpoch = revokedEpoch(app)
        val registeredCards = getRegisteredCards(app)
        val mountedSdDirs = discoverRemovableSdVoiceDirs(app)

        if (mountedSdDirs.isEmpty()) {
            if (isVoiceLockExpected(app) && metaPrefs(app).getBoolean(K_SD_REQUIRED, false)) {
                setRuntimeHealth(app, VoiceStorageHealth.UNAVAILABLE_SD_REMOVED, VoiceSecurityNotifier.MSG_PROFILE_UNAVAILABLE)
                return SdRestoreOutcome(false, VoiceStorageHealth.UNAVAILABLE_SD_REMOVED, VoiceSecurityNotifier.MSG_PROFILE_UNAVAILABLE)
            }
            return SdRestoreOutcome(false, VoiceStorageHealth.INACTIVE_NOT_ENROLLED, "No SD card mounted.")
        }

        var sawTamperOrCorrupt = false
        var sawForeignDevice = false

        for (dir in mountedSdDirs) {
            val profileFile = File(dir, PROFILE_ENC_FILE)
            val manifest = readCardManifest(dir)
            if (!profileFile.exists() || manifest == null) continue

            if (manifest.optBoolean("revoked", false)) continue
            val cardId = manifest.optString("cardId", "")
            val manifestEpoch = manifest.optLong("epoch", 0L)
            val manifestHmac = manifest.optString("cardAuthHmac", "")
            val schema = manifest.optInt("schema", if (manifest.has("deviceTag")) 3 else 2)

            if (manifestEpoch <= minEpoch) continue

            if (schema >= 3 || manifest.has("deviceTag")) {
                val cardSalt = manifest.optString("cardSalt", "")
                val manifestTag = manifest.optString("deviceTag", "")
                val expectedTag = computeDeviceTag(deviceHash, cardId, cardSalt)
                if (!constantTimeEquals(manifestTag, expectedTag)) {
                    sawForeignDevice = true
                    continue
                }
                val expectedHmac = computeCardManifestHmacV3(deviceHash, cardId, cardSalt, expectedTag, manifestEpoch)
                if (!constantTimeEquals(manifestHmac, expectedHmac)) {
                    sawTamperOrCorrupt = true
                    continue
                }
            } else {
                val manifestDeviceHash = manifest.optString("deviceIdHash", "")
                if (manifestDeviceHash != deviceHash) {
                    sawForeignDevice = true
                    continue
                }
                val expectedManifestHmac = computeCardManifestHmacV2(deviceHash, cardId, manifestEpoch)
                if (!constantTimeEquals(manifestHmac, expectedManifestHmac)) {
                    sawTamperOrCorrupt = true
                    continue
                }
            }

            // If we already have a registered card list locally, enforce membership
            if (registeredCards.isNotEmpty() && registeredCards.none { it.cardId == cardId }) {
                sawTamperOrCorrupt = true
                continue
            }

            val decrypted = decryptCardEnvelope(profileFile, cardId, deviceHash, minEpoch)
            if (decrypted == null) {
                sawTamperOrCorrupt = true
                continue
            }
            val owner = decrypted.primaryOwner ?: continue
            if (owner.deviceIdHash != deviceHash) {
                sawForeignDevice = true
                continue
            }

            // Validated cleanly: restore runtime profile & local Keystore mirror
            prefs.saveOwnerVoiceProfile(owner.adaptedEmbedding, owner.allSamples())
            prefs.ownerVoiceEnrollCount = owner.enrolledSamples.size
            prefs.ownerVoiceCalibrated = owner.calibratedThreshold
            prefs.isOwnerVoiceEnabled = true

            metaPrefs(app).edit()
                .putBoolean(K_EXPECTED_LOCKED, true)
                .putBoolean(K_SD_REQUIRED, true)
                .putLong(K_ACTIVE_EPOCH, decrypted.epoch)
                .putString(K_BOUND_DEVICE_HASH, deviceHash)
                .putString(K_PRIMARY_CARD_ID, cardId)
                .putString(K_REGISTERED_CARDS_JSON, cardsToJsonString(decrypted.authorizedCards))
                .apply()

            // Mirror local encrypted vault
            try {
                val aad = "LOCAL|$deviceHash|${decrypted.epoch}".toByteArray(Charsets.UTF_8)
                val blob = getProvider().encryptLocal(aad, decrypted.toJson().toString().toByteArray(Charsets.UTF_8))
                writeBytesAtomic(localVaultFile(app), blob)
            } catch (_: Exception) {}

            val restoredNote = "Voice profile restored securely from card $cardId."
            setRuntimeHealth(app, VoiceStorageHealth.ACTIVE_VERIFIED, restoredNote)
            return SdRestoreOutcome(true, VoiceStorageHealth.ACTIVE_VERIFIED, restoredNote, cardId)
        }

        val health = when {
            sawForeignDevice -> VoiceStorageHealth.UNAVAILABLE_FOREIGN_DEVICE
            sawTamperOrCorrupt -> VoiceStorageHealth.UNAVAILABLE_CORRUPTED_OR_TAMPERED
            else -> VoiceStorageHealth.UNAVAILABLE_SD_REMOVED
        }
        setRuntimeHealth(app, health, VoiceSecurityNotifier.MSG_PROFILE_UNAVAILABLE)
        return SdRestoreOutcome(false, health, VoiceSecurityNotifier.MSG_PROFILE_UNAVAILABLE)
    }

    private fun loadFromRegisteredSdDirs(
        ctx: Context,
        deviceHash: String,
        minEpoch: Long,
        registeredCards: List<AuthorizedBackupCard>,
        mountedSdDirs: List<File>
    ): VoiceIdentityVault? {
        for (dir in mountedSdDirs) {
            val manifest = readCardManifest(dir) ?: continue
            if (manifest.optBoolean("revoked", false)) continue
            val cardId = manifest.optString("cardId", "")
            val reg = registeredCards.firstOrNull { it.cardId == cardId } ?: continue
            val manifestEpoch = manifest.optLong("epoch", 0L)
            if (manifestEpoch <= minEpoch) continue
            if (reg.deviceIdHash.isNotEmpty() && reg.deviceIdHash != deviceHash) {
                setRuntimeHealth(ctx, VoiceStorageHealth.UNAVAILABLE_FOREIGN_DEVICE, VoiceSecurityNotifier.MSG_PROFILE_UNAVAILABLE)
                return null
            }

            val schema = manifest.optInt("schema", if (manifest.has("deviceTag")) 3 else 2)
            if (schema >= 3 || manifest.has("deviceTag")) {
                val cardSalt = manifest.optString("cardSalt", "")
                val deviceTag = manifest.optString("deviceTag", "")
                val expectedTag = computeDeviceTag(deviceHash, cardId, cardSalt)
                if (!constantTimeEquals(deviceTag, expectedTag)) {
                    setRuntimeHealth(ctx, VoiceStorageHealth.UNAVAILABLE_FOREIGN_DEVICE, VoiceSecurityNotifier.MSG_PROFILE_UNAVAILABLE)
                    return null
                }
                val expectedHmac = computeCardManifestHmacV3(deviceHash, cardId, cardSalt, expectedTag, manifestEpoch)
                if (!constantTimeEquals(manifest.optString("cardAuthHmac", ""), expectedHmac)) {
                    setRuntimeHealth(ctx, VoiceStorageHealth.UNAVAILABLE_CORRUPTED_OR_TAMPERED, VoiceSecurityNotifier.MSG_PROFILE_UNAVAILABLE)
                    return null
                }
            } else {
                if (manifest.optString("deviceIdHash", "") != deviceHash) {
                    setRuntimeHealth(ctx, VoiceStorageHealth.UNAVAILABLE_FOREIGN_DEVICE, VoiceSecurityNotifier.MSG_PROFILE_UNAVAILABLE)
                    return null
                }
                val expectedHmac = computeCardManifestHmacV2(deviceHash, cardId, manifestEpoch)
                if (!constantTimeEquals(manifest.optString("cardAuthHmac", ""), expectedHmac)) {
                    setRuntimeHealth(ctx, VoiceStorageHealth.UNAVAILABLE_CORRUPTED_OR_TAMPERED, VoiceSecurityNotifier.MSG_PROFILE_UNAVAILABLE)
                    return null
                }
            }

            val vault = decryptCardEnvelope(File(dir, PROFILE_ENC_FILE), cardId, deviceHash, minEpoch)
            if (vault != null) return vault
            setRuntimeHealth(ctx, VoiceStorageHealth.UNAVAILABLE_CORRUPTED_OR_TAMPERED, VoiceSecurityNotifier.MSG_PROFILE_UNAVAILABLE)
        }
        return null
    }

    private fun decryptCardEnvelope(
        file: File,
        expectedCardId: String,
        expectedDeviceHash: String,
        minEpoch: Long
    ): VoiceIdentityVault? {
        if (!file.exists()) return null
        return try {
            val env = JSONObject(file.readText(Charsets.UTF_8))
            val schema = env.optInt("schema", if (env.has("deviceTag")) 3 else 2)
            val cardId = env.optString("cardId", "")
            val epoch = env.optLong("epoch", 0L)
            if (cardId != expectedCardId || epoch <= minEpoch) return null

            val iv = Base64.decode(env.getString("iv"), Base64.NO_WRAP)
            val ct = Base64.decode(env.getString("ct"), Base64.NO_WRAP)
            val hmac = Base64.decode(env.getString("hmac"), Base64.NO_WRAP)

            val aesKey: SecretKey
            val macKey: ByteArray
            val aad: ByteArray

            if (schema >= 3 || env.has("deviceTag")) {
                val cardSalt = env.optString("cardSalt", "")
                val deviceTag = env.optString("deviceTag", "")
                val expectedTag = computeDeviceTag(expectedDeviceHash, cardId, cardSalt)
                if (!constantTimeEquals(deviceTag, expectedTag)) return null
                val keys = deriveCardKeysV3(expectedDeviceHash, cardId, cardSalt)
                aesKey = keys.first
                macKey = keys.second
                aad = "SD_CARD_v3|$cardId|$deviceTag|$epoch".toByteArray(Charsets.UTF_8)
            } else {
                val deviceHash = env.optString("deviceIdHash", "")
                if (deviceHash != expectedDeviceHash) return null
                val keys = deriveCardKeysV2(deviceHash, cardId)
                aesKey = keys.first
                macKey = keys.second
                aad = "SD_CARD|$cardId|$deviceHash|$epoch".toByteArray(Charsets.UTF_8)
            }

            val expectedMac = hmacSha256(macKey, aad + iv + ct)
            if (!MessageDigest.isEqual(hmac, expectedMac)) {
                Log.e(TAG, "HMAC tampering detected on $cardId!")
                return null
            }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, aesKey, GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(aad)
            val plain = cipher.doFinal(ct)
            VoiceIdentityVault.fromJson(JSONObject(String(plain, Charsets.UTF_8)))
        } catch (e: Exception) {
            Log.e(TAG, "Card decryption/integrity check failed: ${e.message}")
            null
        }
    }

    // ------------------------------------------------------------------ backup card management (up to 3 cards)

    fun getRegisteredCards(ctx: Context): List<AuthorizedBackupCard> {
        val raw = metaPrefs(ctx).getString(K_REGISTERED_CARDS_JSON, null).orEmpty()
        if (raw.isBlank()) return emptyList()
        return try {
            val arr = org.json.JSONArray(raw)
            ArrayList<AuthorizedBackupCard>(arr.length()).apply {
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { AuthorizedBackupCard.fromJson(it) }?.let(::add)
                }
            }
        } catch (_: Exception) { emptyList() }
    }

    /**
     * Registers a new SD card (up to [MAX_BACKUP_CARDS]) — MUST only be called after
     * native PIN/biometric owner authentication!
     */
    @Synchronized
    fun registerBackupCard(
        ctx: Context,
        sdVoiceDir: File,
        label: String,
        prefs: AppPreferences,
        nativeAuthenticated: Boolean
    ): Pair<Boolean, String> {
        if (!nativeAuthenticated) return false to "Native owner authentication is required to register a backup SD card."
        val app = ctx.applicationContext
        val vault = loadVerifiedVault(app) ?: return false to "No verified Owner Voice Profile loaded to back up."
        val existing = vault.authorizedCards.toMutableList()
        val existingManifest = readCardManifest(sdVoiceDir)
        val manifestCardId = existingManifest?.optString("cardId", "")
        if (manifestCardId != null && existing.any { it.cardId == manifestCardId }) {
            return true to "This SD card is already registered (${existingManifest.optString("label", label)})."
        }
        if (existing.size >= MAX_BACKUP_CARDS) {
            return false to "Maximum of $MAX_BACKUP_CARDS authorized SD cards already registered. Remove one before adding another."
        }

        val deviceHash = computeDeviceBindingHash(app)
        val newEpoch = maxOf(activeEpoch(app), vault.epoch).coerceAtLeast(1L)
        val newCard = buildNewCardRecord(app, sdVoiceDir, label, newEpoch, deviceHash)
            ?: return false to "Could not write signed card manifest to ${sdVoiceDir.path}."

        existing.add(newCard)
        val updatedVault = vault.copy(authorizedCards = existing, epoch = newEpoch, updatedAt = System.currentTimeMillis())
        val jsonBytes = updatedVault.toJson().toString().toByteArray(Charsets.UTF_8)
        if (!writeEncryptedToCardDir(sdVoiceDir, newCard, deviceHash, newEpoch, jsonBytes)) {
            return false to "Failed writing encrypted voice profile to backup card."
        }
        val saved = saveVault(app, updatedVault, prefs, autoRegisterMountedSd = false)
        if (saved) {
            VoiceSecurityNotifier.notify(app, VoiceSecurityEvent.BACKUP_CARD_REGISTERED, newCard.label)
        }
        return if (saved) true to "Backup SD card '${newCard.label}' registered (${existing.size}/$MAX_BACKUP_CARDS)." else false to "Failed updating local vault."
    }

    @Synchronized
    fun removeBackupCard(ctx: Context, cardId: String, prefs: AppPreferences, nativeAuthenticated: Boolean): Pair<Boolean, String> {
        if (!nativeAuthenticated) return false to "Native owner authentication required."
        val app = ctx.applicationContext
        val vault = loadVerifiedVault(app) ?: return false to "No verified vault active."
        val remaining = vault.authorizedCards.filterNot { it.cardId == cardId }
        if (remaining.size == vault.authorizedCards.size) return false to "Card not found."
        val updated = vault.copy(authorizedCards = remaining, updatedAt = System.currentTimeMillis())
        saveVault(app, updated, prefs, autoRegisterMountedSd = false)
        return true to "Backup card removed (${remaining.size}/$MAX_BACKUP_CARDS remaining)."
    }

    // ------------------------------------------------------------------ authenticated reset

    /**
     * Permanently invalidates & clears the Owner Voice Profile — ONLY callable via Settings after
     * native Android PIN/Pattern/Password/Biometric verification! Voice/chat calls NEVER invoke this.
     */
    @Synchronized
    fun resetVoiceLockWithNativeAuth(
        ctx: Context,
        prefs: AppPreferences,
        nativeAuthenticated: Boolean
    ): Pair<Boolean, String> {
        if (!nativeAuthenticated) {
            return false to "Voice Lock reset denied: native PIN, password, or biometric authentication is required."
        }
        val app = ctx.applicationContext
        val nextRevoked = maxOf(revokedEpoch(app), activeEpoch(app)) + 1L

        // Revoke any mounted SD card profile/manifests cleanly so old backups cannot auto-restore
        for (dir in discoverRemovableSdVoiceDirs(app)) {
            try {
                File(dir, PROFILE_ENC_FILE).delete()
                val mf = File(dir, CARD_MANIFEST_FILE)
                if (mf.exists()) {
                    val j = JSONObject(mf.readText(Charsets.UTF_8))
                    j.put("revoked", true).put("revokedEpoch", nextRevoked)
                    writeTextAtomic(mf, j.toString(2))
                }
            } catch (_: Exception) {}
        }

        try { localVaultFile(app).delete() } catch (_: Exception) {}
        prefs.clearOwnerVoiceProfile()
        metaPrefs(app).edit()
            .putBoolean(K_EXPECTED_LOCKED, false)
            .putBoolean(K_SD_REQUIRED, false)
            .putLong(K_ACTIVE_EPOCH, 0L)
            .putLong(K_REVOKED_EPOCH, nextRevoked)
            .remove(K_PRIMARY_CARD_ID)
            .remove(K_REGISTERED_CARDS_JSON)
            .remove(K_LAST_HEALTH)
            .apply()

        VoiceAntiSpoofingEngine.resetStateForTest()
        setRuntimeHealth(app, VoiceStorageHealth.INACTIVE_NOT_ENROLLED, "Voice Lock reset by owner.")
        VoiceSecurityNotifier.notify(app, VoiceSecurityEvent.VOICE_LOCK_RESET)
        return true to "Voice Lock has been reset. Voice Authentication is now inactive until new training completes."
    }

    // ------------------------------------------------------------------ runtime SD removal handling

    @Synchronized
    fun markSdCardRemovedState(ctx: Context) {
        val app = ctx.applicationContext
        if (!isVoiceLockExpected(app)) return
        val wasVerified = runtimeHealth == VoiceStorageHealth.ACTIVE_VERIFIED
        setRuntimeHealth(app, VoiceStorageHealth.UNAVAILABLE_SD_REMOVED, VoiceSecurityNotifier.MSG_PROFILE_UNAVAILABLE)
        if (wasVerified) {
            VoiceSecurityNotifier.notify(app, VoiceSecurityEvent.SD_CARD_REMOVED, useChatLlmPolish = false)
        }
    }

    /**
     * Initializes runtime health on app startup / service wake / reinstall / boot:
     * verifies local vault or restores from a registered encrypted SD card on the same device.
     */
    @Synchronized
    fun initializeOnStartup(ctx: Context, prefs: AppPreferences): VoiceStorageHealth {
        val app = ctx.applicationContext
        if (isVoiceLockExpected(app)) {
            val existing = loadVerifiedVault(app)
            if (existing != null) return VoiceStorageHealth.ACTIVE_VERIFIED
            val outcome = tryRestoreAuthorizedProfile(app, prefs)
            if (!outcome.restored) {
                VoiceSecurityNotifier.notify(app, VoiceSecurityEvent.VOICE_PROFILE_UNAVAILABLE)
            }
            return outcome.health
        }
        // Fresh install without local metaPrefs: attempt seamless reinstall recovery from registered SD card
        val restore = tryRestoreAuthorizedProfile(app, prefs)
        return if (restore.restored) {
            VoiceSecurityNotifier.notify(app, VoiceSecurityEvent.SD_CARD_RESTORED, restore.restoredCardId.orEmpty())
            VoiceStorageHealth.ACTIVE_VERIFIED
        } else {
            runtimeHealth = VoiceStorageHealth.INACTIVE_NOT_ENROLLED
            VoiceStorageHealth.INACTIVE_NOT_ENROLLED
        }
    }

    /**
     * Explicitly recalibrates the Owner Voice Profile after native authentication or challenge-verified check.
     * Refreshes adapted embedding cleanly without exceeding safety caps.
     */
    @Synchronized
    fun recalibrateWithAuth(
        ctx: Context,
        prefs: AppPreferences,
        freshSamples: List<FloatArray>,
        authenticated: Boolean
    ): Pair<Boolean, String> {
        if (!authenticated) return false to "Authentication required to recalibrate voice profile."
        if (freshSamples.size < VoiceTrainingSessionManager.MIN_SAMPLES_TO_LOCK) {
            return false to "At least ${VoiceTrainingSessionManager.MIN_SAMPLES_TO_LOCK} clean voice samples are required."
        }
        val app = ctx.applicationContext
        val current = loadVerifiedVault(app) ?: return false to VoiceSecurityNotifier.MSG_PROFILE_UNAVAILABLE
        val owner = current.primaryOwner ?: return false to VoiceSecurityNotifier.MSG_PROFILE_UNAVAILABLE
        val newCentroid = com.jarvis.assistant.audio.OwnerVoiceManager.averageVectors(freshSamples)
            ?: return false to "Could not compute recalibrated centroid."
        val newCalibrated = com.jarvis.assistant.audio.OwnerVoiceManager.calibrate(freshSamples) ?: owner.calibratedThreshold
        val updatedOwner = owner.copy(
            anchorEmbedding = newCentroid,
            adaptedEmbedding = newCentroid.copyOf(),
            enrolledSamples = freshSamples,
            learnedSamples = emptyList(),
            calibratedThreshold = newCalibrated,
            driftCount = 0,
            updatedAt = System.currentTimeMillis()
        )
        val ok = saveVault(app, current.copy(primaryOwner = updatedOwner), prefs, autoRegisterMountedSd = false)
        return if (ok) true to "Voice profile recalibrated and secured." else false to "Failed saving recalibrated profile."
    }

    fun resetRuntimeForTesting() {
        runtimeHealth = VoiceStorageHealth.INACTIVE_NOT_ENROLLED
        runtimeStatusNote = ""
        cryptoProviderForTesting = null
        deviceFingerprintProviderForTesting = null
        removableSdDirsProviderForTesting = null
        com.jarvis.assistant.audio.OwnerVoiceManager.clearAppContextForTest()
    }

    // ------------------------------------------------------------------ utilities

    private fun readCardManifest(dir: File): JSONObject? = try {
        val f = File(dir, CARD_MANIFEST_FILE)
        if (!f.exists()) null else JSONObject(f.readText(Charsets.UTF_8))
    } catch (_: Exception) { null }

    private fun cardsToJsonString(cards: List<AuthorizedBackupCard>): String =
        org.json.JSONArray().apply { cards.forEach { put(it.toJson()) } }.toString()

    private fun writeTextAtomic(file: File, text: String) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(text, Charsets.UTF_8)
        if (!tmp.renameTo(file)) {
            file.writeText(text, Charsets.UTF_8)
            tmp.delete()
        }
    }

    private fun writeBytesAtomic(file: File, data: ByteArray) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeBytes(data)
        if (!tmp.renameTo(file)) {
            file.writeBytes(data)
            tmp.delete()
        }
    }

    private fun sha256Raw(data: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(data)

    private fun sha256Hex(data: ByteArray): String =
        sha256Raw(data).joinToString("") { "%02x".format(it) }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    private fun constantTimeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
}
