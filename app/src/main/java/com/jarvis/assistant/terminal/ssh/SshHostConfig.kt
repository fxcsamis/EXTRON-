package com.jarvis.assistant.terminal.ssh

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.interfaces.RSAPublicKey
import java.util.Base64

enum class SshAuthType {
    KEY,
    PASSWORD
}

data class SshHostProfile(
    val alias: String,
    val hostname: String,
    val port: Int = 22,
    val username: String,
    val authType: SshAuthType = SshAuthType.KEY,
    val privateKeyPem: String = "",
    val passphrase: String = "",
    val password: String = "",
    val publicKeyOpenSsh: String = "",
    val knownHostFingerprint: String = "",
    val trustOnFirstUse: Boolean = true,
    val createdAtMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = System.currentTimeMillis()
) {
    /** Safe representation that NEVER exposes private keys, passphrases, or passwords. */
    fun toSafeSummaryJson(): JSONObject = JSONObject().apply {
        put("alias", alias)
        put("hostname", hostname)
        put("port", port)
        put("username", username)
        put("auth_type", authType.name.lowercase())
        put("has_private_key", privateKeyPem.isNotBlank())
        put("has_password", password.isNotBlank())
        put("has_passphrase", passphrase.isNotBlank())
        put("has_pinned_fingerprint", knownHostFingerprint.isNotBlank())
        if (knownHostFingerprint.isNotBlank()) put("fingerprint", knownHostFingerprint)
        if (publicKeyOpenSsh.isNotBlank()) put("public_key", publicKeyOpenSsh)
        put("trust_on_first_use", trustOnFirstUse)
    }

    fun shortLabel(): String = "$alias ($username@$hostname:$port • ${authType.name.lowercase()})"

    internal fun toEncryptedStorageJson(): JSONObject = JSONObject().apply {
        put("alias", alias)
        put("hostname", hostname)
        put("port", port)
        put("username", username)
        put("authType", authType.name)
        put("privateKeyPem", privateKeyPem)
        put("passphrase", passphrase)
        put("password", password)
        put("publicKeyOpenSsh", publicKeyOpenSsh)
        put("knownHostFingerprint", knownHostFingerprint)
        put("trustOnFirstUse", trustOnFirstUse)
        put("createdAtMs", createdAtMs)
        put("updatedAtMs", updatedAtMs)
    }

    companion object {
        fun fromEncryptedStorageJson(obj: JSONObject): SshHostProfile? {
            val alias = obj.optString("alias", "").trim()
            val hostname = obj.optString("hostname", "").trim()
            val username = obj.optString("username", "").trim()
            if (alias.isEmpty() || hostname.isEmpty() || username.isEmpty()) return null
            val authType = runCatching {
                SshAuthType.valueOf(obj.optString("authType", SshAuthType.KEY.name))
            }.getOrDefault(SshAuthType.KEY)
            return SshHostProfile(
                alias = alias,
                hostname = hostname,
                port = obj.optInt("port", 22).coerceIn(1, 65535),
                username = username,
                authType = authType,
                privateKeyPem = obj.optString("privateKeyPem", ""),
                passphrase = obj.optString("passphrase", ""),
                password = obj.optString("password", ""),
                publicKeyOpenSsh = obj.optString("publicKeyOpenSsh", ""),
                knownHostFingerprint = obj.optString("knownHostFingerprint", ""),
                trustOnFirstUse = obj.optBoolean("trustOnFirstUse", true),
                createdAtMs = obj.optLong("createdAtMs", 0L),
                updatedAtMs = obj.optLong("updatedAtMs", 0L)
            )
        }
    }
}

data class GeneratedSshKeyPair(
    val privateKeyPem: String,
    val publicKeyOpenSsh: String,
    val sha256Fingerprint: String
)

/** Generates standard 2048-bit RSA SSH keys locally on-device (PKCS#8 PEM + OpenSSH ssh-rsa public key). */
object SshKeyGenerator {

    fun generateRsaKeyPair(comment: String = "arkitak@android", bits: Int = 2048): GeneratedSshKeyPair {
        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(bits)
        val kp = kpg.generateKeyPair()

        val pkcs8B64 = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(kp.private.encoded)
        val pem = "-----BEGIN PRIVATE KEY-----\n$pkcs8B64\n-----END PRIVATE KEY-----\n"

        val rsaPub = kp.public as RSAPublicKey
        val wire = encodeRsaOpenSshWire(rsaPub.publicExponent, rsaPub.modulus)
        val pubB64 = Base64.getEncoder().encodeToString(wire)
        val cleanComment = comment.trim().replace(Regex("\\s+"), "_")
        val openSshPub = if (cleanComment.isEmpty()) "ssh-rsa $pubB64" else "ssh-rsa $pubB64 $cleanComment"

        val digest = MessageDigest.getInstance("SHA-256").digest(wire)
        val fp = "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest)

        return GeneratedSshKeyPair(
            privateKeyPem = pem,
            publicKeyOpenSsh = openSshPub,
            sha256Fingerprint = fp
        )
    }

    private fun encodeRsaOpenSshWire(exponent: BigInteger, modulus: BigInteger): ByteArray {
        val out = ByteArrayOutputStream()
        writeSshBytes(out, "ssh-rsa".toByteArray(Charsets.US_ASCII))
        writeSshBytes(out, exponent.toByteArray())
        writeSshBytes(out, modulus.toByteArray())
        return out.toByteArray()
    }

    private fun writeSshBytes(out: ByteArrayOutputStream, bytes: ByteArray) {
        val len = bytes.size
        out.write((len ushr 24) and 0xFF)
        out.write((len ushr 16) and 0xFF)
        out.write((len ushr 8) and 0xFF)
        out.write(len and 0xFF)
        out.write(bytes)
    }
}
