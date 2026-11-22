package com.jarvis.assistant.shizuku.adb

import android.annotation.SuppressLint
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.Key
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.RSAKeyGenParameterSpec
import java.security.spec.RSAPublicKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509ExtendedTrustManager

interface AdbKeyStore {
    fun put(bytes: ByteArray)
    fun get(): ByteArray?
}

class PreferenceAdbKeyStore(private val preference: SharedPreferences) : AdbKeyStore {
    private val preferenceKey = "adbkey"
    override fun put(bytes: ByteArray) {
        preference.edit().putString(preferenceKey, String(Base64.encode(bytes, Base64.NO_WRAP))).apply()
    }

    override fun get(): ByteArray? {
        if (!preference.contains(preferenceKey)) return null
        val raw = preference.getString(preferenceKey, null) ?: return null
        return runCatching { Base64.decode(raw, Base64.NO_WRAP) }.getOrNull()
    }
}

class InMemoryAdbKeyStore : AdbKeyStore {
    private var bytes: ByteArray? = null
    override fun put(bytes: ByteArray) {
        this.bytes = bytes.copyOf()
    }

    override fun get(): ByteArray? = bytes?.copyOf()
}

/**
 * Manages the RSA-2048 ADB keypair, AndroidKeyStore encrypted persistence,
 * ADB-format RSAPublicKey serialization, and TLSv1.3 mutual-auth SSLContext.
 * Uses pure Java DER X.509 certificate encoding (zero BouncyCastle dependency).
 */
class AdbKey(private val adbKeyStore: AdbKeyStore, name: String = "ARKITAK") {

    companion object {
        private const val TAG = "AdbKey"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val ENCRYPTION_KEY_ALIAS = "_arkitak_adbkey_encryption_key_"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_SIZE_IN_BYTES = 12
        private const val TAG_SIZE_IN_BYTES = 16

        private const val ANDROID_PUBKEY_MODULUS_SIZE = 2048 / 8
        private const val ANDROID_PUBKEY_MODULUS_SIZE_WORDS = ANDROID_PUBKEY_MODULUS_SIZE / 4
        private const val RSA_PUBLIC_KEY_SIZE = 524

        private val PADDING = byteArrayOf(
            0x00, 0x01, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, 0x00,
            0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a, 0x05, 0x00,
            0x04, 0x14
        )

        @Volatile
        private var cachedKey: Pair<String, AdbKey>? = null

        fun getOrCreate(adbKeyStore: AdbKeyStore, name: String = "ARKITAK"): AdbKey {
            if (adbKeyStore !is PreferenceAdbKeyStore) {
                return AdbKey(adbKeyStore, name)
            }
            val current = cachedKey
            if (current != null && current.first == name) {
                return current.second
            }
            synchronized(this) {
                val again = cachedKey
                if (again != null && again.first == name) return again.second
                return AdbKey(adbKeyStore, name).also { cachedKey = name to it }
            }
        }
    }

    private val encryptionKey: Key? = getOrCreateEncryptionKey()
    private val privateKey: RSAPrivateKey = getOrCreatePrivateKey()
    private val publicKey: RSAPublicKey = KeyFactory.getInstance("RSA")
        .generatePublic(RSAPublicKeySpec(privateKey.modulus, RSAKeyGenParameterSpec.F4)) as RSAPublicKey
    val certificate: X509Certificate = buildSelfSignedCertificate(privateKey, publicKey)

    val adbPublicKey: ByteArray by lazy { publicKey.adbEncoded(name) }

    private fun getOrCreateEncryptionKey(): Key? {
        return try {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE)
            keyStore.load(null)
            keyStore.getKey(ENCRYPTION_KEY_ALIAS, null) ?: run {
                val parameterSpec = KeyGenParameterSpec.Builder(
                    ENCRYPTION_KEY_ALIAS,
                    KeyProperties.PURPOSE_DECRYPT or KeyProperties.PURPOSE_ENCRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
                val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
                keyGenerator.init(parameterSpec)
                keyGenerator.generateKey()
            }
        } catch (t: Throwable) {
            // Robolectric / non-AndroidKeyStore JVM test fallback
            runCatching { Log.w(TAG, "AndroidKeyStore unavailable, using unencrypted key fallback: ${t.message}") }
            null
        }
    }

    private fun encrypt(plaintext: ByteArray, aad: ByteArray): ByteArray? {
        val key = encryptionKey ?: return plaintext
        if (plaintext.size > Int.MAX_VALUE - IV_SIZE_IN_BYTES - TAG_SIZE_IN_BYTES) return null
        val ciphertext = ByteArray(IV_SIZE_IN_BYTES + plaintext.size + TAG_SIZE_IN_BYTES)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(aad)
        cipher.doFinal(plaintext, 0, plaintext.size, ciphertext, IV_SIZE_IN_BYTES)
        System.arraycopy(cipher.iv, 0, ciphertext, 0, IV_SIZE_IN_BYTES)
        return ciphertext
    }

    private fun decrypt(ciphertext: ByteArray, aad: ByteArray): ByteArray? {
        val key = encryptionKey ?: return ciphertext
        if (ciphertext.size < IV_SIZE_IN_BYTES + TAG_SIZE_IN_BYTES) return null
        val params = GCMParameterSpec(8 * TAG_SIZE_IN_BYTES, ciphertext, 0, IV_SIZE_IN_BYTES)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, params)
        cipher.updateAAD(aad)
        return cipher.doFinal(ciphertext, IV_SIZE_IN_BYTES, ciphertext.size - IV_SIZE_IN_BYTES)
    }

    private fun getOrCreatePrivateKey(): RSAPrivateKey {
        var key: RSAPrivateKey? = null
        val aad = ByteArray(16)
        "adbkey".toByteArray().copyInto(aad)
        val existing = adbKeyStore.get()
        if (existing != null) {
            try {
                val plaintext = decrypt(existing, aad)
                if (plaintext != null) {
                    key = KeyFactory.getInstance("RSA")
                        .generatePrivate(PKCS8EncodedKeySpec(plaintext)) as RSAPrivateKey
                }
            } catch (_: Exception) {
            }
        }
        if (key == null) {
            val kpg = KeyPairGenerator.getInstance("RSA")
            kpg.initialize(RSAKeyGenParameterSpec(2048, RSAKeyGenParameterSpec.F4))
            val pair = kpg.generateKeyPair()
            key = pair.private as RSAPrivateKey
            encrypt(key.encoded, aad)?.let { adbKeyStore.put(it) }
        }
        return key
    }

    fun sign(data: ByteArray?): ByteArray {
        val cipher = Cipher.getInstance("RSA/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, privateKey)
        cipher.update(PADDING)
        return cipher.doFinal(data)
    }

    private val keyManager
        get() = object : X509ExtendedKeyManager() {
            private val alias = "key"
            override fun chooseClientAlias(keyTypes: Array<out String>, issuers: Array<out Principal>?, socket: Socket?): String? {
                for (keyType in keyTypes) {
                    if (keyType == "RSA") return alias
                }
                return null
            }

            override fun getCertificateChain(alias: String?): Array<X509Certificate>? =
                if (alias == this.alias) arrayOf(certificate) else null

            override fun getPrivateKey(alias: String?): PrivateKey? =
                if (alias == this.alias) privateKey else null

            override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
            override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
            override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String? = null
        }

    private val trustManager
        get() = object : X509ExtendedTrustManager() {
            @SuppressLint("TrustAllX509TrustManager")
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) {}
            @SuppressLint("TrustAllX509TrustManager")
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) {}
            @SuppressLint("TrustAllX509TrustManager")
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            @SuppressLint("TrustAllX509TrustManager")
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) {}
            @SuppressLint("TrustAllX509TrustManager")
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) {}
            @SuppressLint("TrustAllX509TrustManager")
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }

    val sslContext: SSLContext by lazy {
        val conscryptProvider = runCatching { org.conscrypt.Conscrypt.newProvider() }.getOrNull()
        val ctx = if (conscryptProvider != null) {
            runCatching { SSLContext.getInstance("TLSv1.3", conscryptProvider) }
                .getOrElse { SSLContext.getInstance("TLS", conscryptProvider) }
        } else {
            runCatching { SSLContext.getInstance("TLSv1.3") }
                .getOrElse { SSLContext.getInstance("TLS") }
        }
        ctx.init(arrayOf(keyManager), arrayOf(trustManager), SecureRandom())
        ctx
    }

    private fun BigInteger.toAdbEncoded(): IntArray {
        val encoded = IntArray(ANDROID_PUBKEY_MODULUS_SIZE_WORDS)
        val r32 = BigInteger.ZERO.setBit(32)
        var tmp = this
        for (i in 0 until ANDROID_PUBKEY_MODULUS_SIZE_WORDS) {
            val out = tmp.divideAndRemainder(r32)
            tmp = out[0]
            encoded[i] = out[1].toInt()
        }
        return encoded
    }

    private fun RSAPublicKey.adbEncoded(name: String): ByteArray {
        val r32 = BigInteger.ZERO.setBit(32)
        val n0inv = modulus.remainder(r32).modInverse(r32).negate()
        val r = BigInteger.ZERO.setBit(ANDROID_PUBKEY_MODULUS_SIZE * 8)
        val rr = r.modPow(BigInteger.valueOf(2), modulus)
        val buffer = ByteBuffer.allocate(RSA_PUBLIC_KEY_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(ANDROID_PUBKEY_MODULUS_SIZE_WORDS)
        buffer.putInt(n0inv.toInt())
        modulus.toAdbEncoded().forEach { buffer.putInt(it) }
        rr.toAdbEncoded().forEach { buffer.putInt(it) }
        buffer.putInt(publicExponent.toInt())
        val base64Bytes = Base64.encode(buffer.array(), Base64.NO_WRAP)
        val nameBytes = " $name\u0000".toByteArray()
        val bytes = ByteArray(base64Bytes.size + nameBytes.size)
        base64Bytes.copyInto(bytes)
        nameBytes.copyInto(bytes, base64Bytes.size)
        return bytes
    }

    // Minimal RFC 5280 DER X.509v3 certificate builder for SHA256withRSA (CN=00)
    private fun buildSelfSignedCertificate(priv: RSAPrivateKey, pub: RSAPublicKey): X509Certificate {
        val sha256WithRsaAlgId = derSeq(
            byteArrayOf(0x06, 0x09, 0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x01, 0x0B), // 1.2.840.113549.1.1.11
            byteArrayOf(0x05, 0x00) // NULL
        )
        // CN=00
        val cnAttr = derSet(
            derSeq(
                byteArrayOf(0x06, 0x03, 0x55, 0x04, 0x03), // 2.5.4.3
                derTlv(0x0C, "00".toByteArray(Charsets.UTF_8)) // UTF8String "00"
            )
        )
        val nameCn00 = derSeq(cnAttr)
        val validity = derSeq(
            derTlv(0x17, "700101000000Z".toByteArray(Charsets.US_ASCII)), // UTCTime 1970-01-01
            derTlv(0x17, "480101000000Z".toByteArray(Charsets.US_ASCII)) // UTCTime 2048-01-01
        )
        val version = derTlv(0xA0, byteArrayOf(0x02, 0x01, 0x02)) // v3 (2)
        val serial = byteArrayOf(0x02, 0x01, 0x01) // 1
        val spki = pub.encoded

        val tbsCert = derSeq(
            version,
            serial,
            sha256WithRsaAlgId,
            nameCn00,
            validity,
            nameCn00,
            spki
        )

        val sig = Signature.getInstance("SHA256withRSA").apply {
            initSign(priv)
            update(tbsCert)
        }.sign()

        val bitStringSig = ByteArrayOutputStream().apply {
            write(0x00) // unused bits = 0
            write(sig)
        }.toByteArray()

        val certDer = derSeq(
            tbsCert,
            sha256WithRsaAlgId,
            derTlv(0x03, bitStringSig)
        )
        return CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(certDer)) as X509Certificate
    }

    private fun derSeq(vararg items: ByteArray): ByteArray {
        val body = ByteArrayOutputStream()
        for (item in items) body.write(item)
        return derTlv(0x30, body.toByteArray())
    }

    private fun derSet(vararg items: ByteArray): ByteArray {
        val body = ByteArrayOutputStream()
        for (item in items) body.write(item)
        return derTlv(0x31, body.toByteArray())
    }

    private fun derTlv(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        val len = content.size
        when {
            len < 0x80 -> out.write(len)
            len <= 0xFF -> {
                out.write(0x81)
                out.write(len)
            }
            len <= 0xFFFF -> {
                out.write(0x82)
                out.write((len ushr 8) and 0xFF)
                out.write(len and 0xFF)
            }
            else -> {
                out.write(0x83)
                out.write((len ushr 16) and 0xFF)
                out.write((len ushr 8) and 0xFF)
                out.write(len and 0xFF)
            }
        }
        out.write(content)
        return out.toByteArray()
    }
}
