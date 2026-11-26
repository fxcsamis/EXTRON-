package com.jarvis.assistant.terminal.ssh

import java.util.Locale

/**
 * Pure validation & POSIX shell escaping helpers for SSH host definitions and remote commands.
 */
object SshCommandSanitizer {

    sealed class ValidationResult {
        data object Ok : ValidationResult()
        data class Error(val reason: String) : ValidationResult()
    }

    private val ALIAS_REGEX = Regex("^[a-zA-Z0-9][a-zA-Z0-9._-]{0,39}$")
    private val USERNAME_REGEX = Regex("^[a-zA-Z_][a-zA-Z0-9._-]{0,31}$")
    private val HOST_FORBIDDEN_CHARS = Regex("[\\s;&|`$\\\\'\"()<>{}\\[\\]!#*?\\u0000-\\u001F]")
    private val IPV4_REGEX = Regex("^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$")

    fun validateAlias(alias: String): ValidationResult {
        val trimmed = alias.trim()
        if (!ALIAS_REGEX.matches(trimmed)) {
            return ValidationResult.Error("Host alias must be 1-40 chars using letters, digits, '.', '_', or '-'.")
        }
        return ValidationResult.Ok
    }

    fun validateHostname(hostname: String): ValidationResult {
        val trimmed = hostname.trim()
        if (trimmed.isEmpty() || trimmed.length > 253) {
            return ValidationResult.Error("Hostname cannot be empty or longer than 253 chars.")
        }
        if (HOST_FORBIDDEN_CHARS.containsMatchIn(trimmed)) {
            return ValidationResult.Error("Hostname contains forbidden whitespace or shell characters.")
        }
        val ipv4 = IPV4_REGEX.find(trimmed)
        if (ipv4 != null) {
            val octets = ipv4.groupValues.drop(1).mapNotNull { it.toIntOrNull() }
            if (octets.size != 4 || octets.any { it !in 0..255 }) {
                return ValidationResult.Error("Invalid IPv4 address '$trimmed'.")
            }
        }
        return ValidationResult.Ok
    }

    fun validatePort(port: Int): ValidationResult =
        if (port in 1..65535) ValidationResult.Ok
        else ValidationResult.Error("SSH port must be between 1 and 65535.")

    fun validateUsername(username: String): ValidationResult {
        val trimmed = username.trim()
        if (!USERNAME_REGEX.matches(trimmed)) {
            return ValidationResult.Error("Username must be a valid POSIX username (1-32 chars, no spaces/shell chars).")
        }
        return ValidationResult.Ok
    }

    fun validateProfile(profile: SshHostProfile): ValidationResult {
        (validateAlias(profile.alias) as? ValidationResult.Error)?.let { return it }
        (validateHostname(profile.hostname) as? ValidationResult.Error)?.let { return it }
        (validatePort(profile.port) as? ValidationResult.Error)?.let { return it }
        (validateUsername(profile.username) as? ValidationResult.Error)?.let { return it }

        when (profile.authType) {
            SshAuthType.KEY -> {
                if (profile.privateKeyPem.isBlank()) {
                    return ValidationResult.Error("Key-based auth requires an SSH private key.")
                }
                if (!looksLikePrivateKeyPem(profile.privateKeyPem)) {
                    return ValidationResult.Error("Private key does not appear to be a valid PEM or OpenSSH private key.")
                }
            }
            SshAuthType.PASSWORD -> {
                if (profile.password.isEmpty()) {
                    return ValidationResult.Error("Password auth requires a non-empty password.")
                }
            }
        }
        return ValidationResult.Ok
    }

    fun looksLikePrivateKeyPem(pem: String): Boolean {
        val trimmed = pem.trim()
        return trimmed.contains("-----BEGIN ") &&
            trimmed.contains("PRIVATE KEY-----") &&
            trimmed.contains("-----END ")
    }

    fun sanitizeCommand(rawCommand: String): Pair<String?, String?> {
        if (rawCommand.contains('\u0000')) {
            return null to "Command contains invalid NUL byte."
        }
        val trimmed = rawCommand.trim()
        if (trimmed.isEmpty()) {
            return null to "Remote command cannot be empty."
        }
        if (trimmed.length > 4096) {
            return null to "Remote command exceeds 4096-character safety limit."
        }
        return trimmed to null
    }

    /** Standard POSIX single-quote escaping safe against word splitting and shell metacharacters. */
    fun shQuote(arg: String): String {
        if (arg.contains('\u0000')) throw IllegalArgumentException("Argument cannot contain NUL bytes")
        if (arg.isEmpty()) return "''"
        return "'" + arg.replace("'", "'\\''") + "'"
    }

    /** Wraps an arbitrary command cleanly for `/bin/sh -lc <quoted>` when explicit shell environment is needed. */
    fun wrapLoginShellCommand(command: String): String =
        "sh -lc ${shQuote(command)}"

    fun normalizeHostKeyType(rawAlias: String): String =
        rawAlias.trim().lowercase(Locale.ROOT)
}
