/*
 * Adapted from AmniShield PasswordHasher (https://github.com/alhaq-studio/amnishield-android)
 * Copyright (C) Alhaq Studio / AmniShield Contributors
 * Licensed under the GNU General Public License v3.0 (GPL-3.0).
 * Modifications for ARKITAK GUARDIAN integrated in com.arkitak.guardian.
 */
package com.arkitak.guardian.security

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * PBKDF2-HMAC-SHA256 PIN/Passcode hashing & constant-time verification for Guardian Strict Mode.
 */
object PasswordHasher {

    private const val PREFIX_V3 = "v3$"
    private const val SALT_BYTES = 16
    private const val ITERATIONS = 10_000
    private const val KEY_LENGTH_BITS = 256
    private const val ALGORITHM = "PBKDF2WithHmacSHA256"

    private fun encodeB64(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private fun decodeB64(str: String): ByteArray = try {
        Base64.getUrlDecoder().decode(str)
    } catch (_: Exception) {
        Base64.getDecoder().decode(str)
    }

    fun hash(password: String): String {
        val salt = ByteArray(SALT_BYTES).also { SecureRandom().nextBytes(it) }
        val hash = pbkdf2(password.toCharArray(), salt, ITERATIONS, KEY_LENGTH_BITS)
        return "$PREFIX_V3$ITERATIONS\$${encodeB64(salt)}\$${encodeB64(hash)}"
    }

    fun verify(input: String, stored: String?): Boolean {
        if (stored.isNullOrEmpty()) return false
        if (!stored.startsWith(PREFIX_V3)) return false
        val parts = stored.removePrefix(PREFIX_V3).split('$')
        if (parts.size != 3) return false
        val iterations = parts[0].toIntOrNull() ?: ITERATIONS
        val salt = runCatching { decodeB64(parts[1]) }.getOrNull() ?: return false
        val expected = runCatching { decodeB64(parts[2]) }.getOrNull() ?: return false
        val actual = pbkdf2(input.toCharArray(), salt, iterations, expected.size * 8)
        return MessageDigest.isEqual(expected, actual)
    }

    private fun pbkdf2(password: CharArray, salt: ByteArray, iterations: Int, keyLengthBits: Int): ByteArray {
        val spec = PBEKeySpec(password, salt, iterations, keyLengthBits)
        return SecretKeyFactory.getInstance(ALGORITHM).generateSecret(spec).encoded
    }
}
