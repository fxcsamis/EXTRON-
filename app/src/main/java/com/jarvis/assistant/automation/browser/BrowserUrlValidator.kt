package com.jarvis.assistant.automation.browser

import java.net.URI
import java.util.Locale

/**
 * Pure URL validator and sanitizer for ARKITAK browser automation.
 * Ported in spirit from Hermes `tools/browser_url_policy.py`: rejects non-web/dangerous
 * schemes (javascript:, file:, content:, intent:, data:, chrome:), strips control characters,
 * blocks embedded credentials (user:pass@), and normalizes bare hostnames cleanly.
 */
object BrowserUrlValidator {

    sealed class UrlValidationResult {
        data class Valid(
            val normalizedUrl: String,
            val scheme: String,
            val host: String,
            val port: Int,
            val isLoopback: Boolean,
            val skillSiteKey: String
        ) : UrlValidationResult()

        data class Invalid(val reason: String) : UrlValidationResult()
    }

    private val ALLOWED_SCHEMES = setOf("http", "https")
    private val DANGEROUS_SCHEMES = setOf(
        "javascript", "file", "content", "intent", "data", "chrome",
        "about", "blob", "ftp", "ssh", "tel", "mailto", "sms", "market"
    )
    private val CONTROL_CHAR_REGEX = Regex("[\\u0000-\\u001F\\u007F]")
    private val SCHEME_PREFIX_REGEX = Regex("^([a-zA-Z][a-zA-Z0-9+.-]*):(.*)$")
    private val IPV4_REGEX = Regex("^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$")
    private val VALID_HOST_REGEX = Regex("^[a-zA-Z0-9.-]+$")

    private val PORT_AFTER_COLON_REGEX = Regex("^\\d{1,5}(?:[/\\?#].*)?$")

    fun validateAndSanitize(rawInput: String): UrlValidationResult {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) {
            return UrlValidationResult.Invalid("URL cannot be empty.")
        }
        if (CONTROL_CHAR_REGEX.containsMatchIn(trimmed)) {
            return UrlValidationResult.Invalid("URL contains invalid control characters.")
        }
        if (trimmed.any { it.isWhitespace() }) {
            return UrlValidationResult.Invalid("URL contains whitespace; pass a clean single URL or domain.")
        }

        val schemeMatch = SCHEME_PREFIX_REGEX.find(trimmed)
        val isHostPortWithoutScheme = schemeMatch != null &&
            PORT_AFTER_COLON_REGEX.matches(schemeMatch.groupValues[2]) &&
            schemeMatch.groupValues[1].lowercase(Locale.ROOT) !in ALLOWED_SCHEMES &&
            schemeMatch.groupValues[1].lowercase(Locale.ROOT) !in DANGEROUS_SCHEMES

        val candidate = when {
            trimmed.startsWith("//") -> return UrlValidationResult.Invalid("Protocol-relative URLs are not allowed.")
            schemeMatch != null && !isHostPortWithoutScheme -> {
                val scheme = schemeMatch.groupValues[1].lowercase(Locale.ROOT)
                val rest = schemeMatch.groupValues[2]
                if (scheme in DANGEROUS_SCHEMES) {
                    return UrlValidationResult.Invalid("Blocked unsafe URL scheme '$scheme:'.")
                }
                if (scheme !in ALLOWED_SCHEMES) {
                    return UrlValidationResult.Invalid("Unsupported URL scheme '$scheme:'. Only http and https are allowed.")
                }
                if (!rest.startsWith("//")) {
                    return UrlValidationResult.Invalid("Malformed $scheme URL: expected '://'.")
                }
                scheme + ":" + rest
            }
            else -> {
                val hostPart = trimmed.substringBefore('/').substringBefore('?').substringBefore('#')
                val lowerHost = hostPart.substringBefore(':').lowercase(Locale.ROOT)
                val defaultScheme = if (lowerHost == "localhost" || lowerHost == "127.0.0.1") "http" else "https"
                "$defaultScheme://$trimmed"
            }
        }

        val uri = try {
            URI(candidate)
        } catch (e: Exception) {
            return UrlValidationResult.Invalid("Malformed URL: ${e.message ?: "syntax error"}")
        }

        val scheme = uri.scheme?.lowercase(Locale.ROOT).orEmpty()
        if (scheme !in ALLOWED_SCHEMES) {
            return UrlValidationResult.Invalid("Only http and https URLs are permitted.")
        }
        if (!uri.rawUserInfo.isNullOrEmpty()) {
            return UrlValidationResult.Invalid("Embedded credentials (user:pass@) are not allowed in URLs.")
        }

        val host = uri.host?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (host.isEmpty()) {
            return UrlValidationResult.Invalid("URL must specify a valid hostname or loopback address.")
        }
        if (!VALID_HOST_REGEX.matches(host) || host.startsWith('.') || host.endsWith('.')) {
            return UrlValidationResult.Invalid("Invalid hostname '$host'.")
        }

        val ipv4Match = IPV4_REGEX.find(host)
        if (ipv4Match != null) {
            val octets = ipv4Match.groupValues.drop(1).mapNotNull { it.toIntOrNull() }
            if (octets.size != 4 || octets.any { it !in 0..255 }) {
                return UrlValidationResult.Invalid("Invalid IPv4 address '$host'.")
            }
        } else if (host != "localhost" && !host.contains('.')) {
            return UrlValidationResult.Invalid("Hostname '$host' must be a full domain name or localhost.")
        }

        val port = uri.port
        if (port != -1 && port !in 1..65535) {
            return UrlValidationResult.Invalid("Invalid port number $port.")
        }

        val isLoopback = host == "localhost" || host == "127.0.0.1"
        val normalizedPath = uri.rawPath.orEmpty().ifEmpty { if (uri.rawQuery != null || uri.rawFragment != null) "" else "" }
        val normalized = buildString {
            append(scheme).append("://").append(host)
            if (port != -1 && !((scheme == "http" && port == 80) || (scheme == "https" && port == 443))) {
                append(':').append(port)
            }
            append(normalizedPath)
            if (!uri.rawQuery.isNullOrEmpty()) append('?').append(uri.rawQuery)
            if (!uri.rawFragment.isNullOrEmpty()) append('#').append(uri.rawFragment)
        }

        return UrlValidationResult.Valid(
            normalizedUrl = normalized,
            scheme = scheme,
            host = host,
            port = port,
            isLoopback = isLoopback,
            skillSiteKey = "site:$host"
        )
    }
}
