package com.jarvis.assistant.data.memory

import java.util.Locale

/**
 * Pre-save security scanner for all ARKITAK persistent memory paths.
 *
 * Detects payment card numbers (Luhn-validated), password/PIN/OTP/CVV strings,
 * API-key/token shapes (OpenAI, Gemini, GitHub, AWS, Slack, JWT, PEM, Bearer),
 * and government ID patterns (SSN, NID, Passport, Aadhaar, PAN, Tax/Driver IDs)
 * before anything is written to Room, SharedPreferences, DeviceKnowledgeStore,
 * LongMemory JSON/JSONL, or SD-card backups.
 */
object MemorySecretScanner {

    data class ScanResult(
        val isSecret: Boolean,
        val reasons: List<String> = emptyList()
    )

    private val API_KEY_PATTERNS: List<Pair<String, Regex>> = listOf(
        "private_key_block" to Regex("""-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\s\S]*?-----END [A-Z0-9 ]*PRIVATE KEY-----"""),
        "openai_key" to Regex("""\bsk-(?:proj-|svcacct-|live-|test-)?[A-Za-z0-9_\-]{20,}"""),
        "openrouter_key" to Regex("""\bsk-or-v1-[A-Za-z0-9_\-]{20,}"""),
        "google_api_key" to Regex("""\bAIza[0-9A-Za-z_\-]{30,}"""),
        "github_token" to Regex("""\bgh[pousr]_[A-Za-z0-9]{20,}"""),
        "github_pat" to Regex("""\bgithub_pat_[A-Za-z0-9_]{20,}"""),
        "aws_access_key" to Regex("""\b(?:AKIA|ASIA)[0-9A-Z]{16}\b"""),
        "slack_token" to Regex("""\bxox[baprs]-[A-Za-z0-9\-]{10,}"""),
        "groq_key" to Regex("""\bgsk_[A-Za-z0-9]{20,}"""),
        "xai_key" to Regex("""\bxai-[A-Za-z0-9_\-]{20,}"""),
        "cerebras_key" to Regex("""\bcsk-[A-Za-z0-9_\-]{20,}"""),
        "bearer_token" to Regex("""(?i)\bbearer\s+[A-Za-z0-9._\-]{16,}"""),
        "jwt_token" to Regex("""\beyJ[A-Za-z0-9_\-]{8,}\.eyJ[A-Za-z0-9_\-]{8,}\.[A-Za-z0-9_\-]{8,}""")
    )

    private val KEY_VALUE_SECRET_REGEX = Regex(
        """(?i)\b((?:api[_-]?key|access[_-]?token|auth[_-]?token|refresh[_-]?token|secret[_-]?key|client[_-]?secret|private[_-]?key|token|secret|passw(?:or)?d|passwd|passcode|passphrase|pwd|pin(?:\s*code)?|otp|cvv|cvc)\w*)(\s*(?:=|:|\bis\b|\bare\b)\s*)(?!\[REDACTED])([^\s,;]+)""",
    )

    private val PHRASE_CREDENTIAL_REGEX = Regex(
        """(?i)(?:\b(?:my|our|amar|mera|meri)\s+(?:[\p{L}\p{N}_-]+\s+){0,2}(?:password|passcode|passphrase|pin|otp|cvv|cvc|card\s+number|secret\s+key)\b|\b(?:remember|save|store|keep|note)\s+(?:my\s+|this\s+)?(?:password|passcode|passphrase|pin|otp|cvv)\b|(?:পাসওয়ার্ড|পাসকোড|পিন\s*কোড|ওটিপি)\s*(?:হলো|হল|:|=)?\s*\S*)"""
    )

    private val LABELED_CARD_NUMBER_REGEX = Regex(
        """(?i)\b(?:credit\s+card|debit\s+card|card\s+(?:number|no|#)|visa|mastercard|amex)\b[\s:=-]*([0-9][0-9 \-]{11,22}[0-9])"""
    )

    private val CARD_CANDIDATE_REGEX = Regex("""(?<![.\w/+-])(?:\d[ \-]?){12,18}\d(?![.\w/+-])""")

    private val SSN_REGEX = Regex("""(?<!\d)(?!000|666|9\d\d)\d{3}-(?!00)\d{2}-(?!0000)\d{4}(?!\d)""")
    private val AADHAAR_REGEX = Regex("""(?<![+\d-])([2-9]\d{3}[\s-]\d{4}[\s-]\d{4})(?![\d-])""")
    private val PAN_REGEX = Regex("""\b[A-Z]{5}\d{4}[A-Z]\b""")
    private val LABELED_GOV_ID_REGEX = Regex(
        """(?i)\b(nid|national[\s_-]?id|passport(?:\s*(?:no|number|num|#))?|ssn|social[\s_-]?security(?:\s*(?:no|number|#))?|sin|tax[\s_-]?id|tin|voter[\s_-]?id|driving[\s_-]?licen[cs]e|driver'?s?[\s_-]?licen[cs]e|জাতীয়\s*পরিচয়পত্র|এনআইডি|পাসপোর্ট)\b\s*(?:no|number|num|#)?\s*(?:is|=|:|হলো|-)?\s*([A-Za-z0-9][A-Za-z0-9\-]{4,19})"""
    )

    fun looksLikeSecret(text: String): Boolean = inspect(text).isSecret

    fun inspect(text: String): ScanResult {
        if (text.isBlank()) return ScanResult(false)
        val reasons = LinkedHashSet<String>()

        for ((label, regex) in API_KEY_PATTERNS) {
            if (regex.containsMatchIn(text)) {
                reasons += label
            }
        }
        if (KEY_VALUE_SECRET_REGEX.containsMatchIn(text)) {
            reasons += "credential_assignment"
        }
        if (PHRASE_CREDENTIAL_REGEX.containsMatchIn(text)) {
            reasons += "password_or_pin_phrase"
        }
        if (containsCardNumber(text)) {
            reasons += "payment_card_number"
        }
        if (containsGovernmentId(text)) {
            reasons += "government_id"
        }

        return ScanResult(isSecret = reasons.isNotEmpty(), reasons = reasons.toList())
    }

    fun redactSecrets(text: String): String {
        if (text.isBlank()) return text
        var out = text
        for ((_, regex) in API_KEY_PATTERNS) {
            out = regex.replace(out, "[REDACTED]")
        }
        out = KEY_VALUE_SECRET_REGEX.replace(out) { m ->
            "${m.groupValues[1]}${m.groupValues[2]}[REDACTED]"
        }
        out = CARD_CANDIDATE_REGEX.replace(out) { m ->
            val digits = m.value.filter { it.isDigit() }
            if (isValidCardDigits(digits)) "[REDACTED_CARD]" else m.value
        }
        out = SSN_REGEX.replace(out, "[REDACTED_ID]")
        out = AADHAAR_REGEX.replace(out, "[REDACTED_ID]")
        out = PAN_REGEX.replace(out, "[REDACTED_ID]")
        out = LABELED_GOV_ID_REGEX.replace(out) { m ->
            val value = m.groupValues[2]
            if (looksLikeGovIdValue(value)) {
                m.value.replace(value, "[REDACTED_ID]")
            } else {
                m.value
            }
        }
        if (PHRASE_CREDENTIAL_REGEX.containsMatchIn(out)) {
            out = PHRASE_CREDENTIAL_REGEX.replace(out, "[REDACTED_CREDENTIAL]")
        }
        return out
    }

    internal fun isLuhnValid(digits: String): Boolean {
        if (digits.length !in 13..19 || digits.any { !it.isDigit() }) return false
        var sum = 0
        var alternate = false
        for (i in digits.length - 1 downTo 0) {
            var n = digits[i] - '0'
            if (alternate) {
                n *= 2
                if (n > 9) n -= 9
            }
            sum += n
            alternate = !alternate
        }
        return sum % 10 == 0
    }

    private fun isValidCardDigits(digits: String): Boolean {
        if (digits.length !in 13..19) return false
        if (digits.toSet().size <= 1) return false // reject 0000000000000000
        return isLuhnValid(digits)
    }

    private fun containsCardNumber(text: String): Boolean {
        CARD_CANDIDATE_REGEX.findAll(text).forEach { m ->
            val digits = m.value.filter { it.isDigit() }
            if (isValidCardDigits(digits)) return true
        }
        LABELED_CARD_NUMBER_REGEX.findAll(text).forEach { m ->
            val digits = m.groupValues[1].filter { it.isDigit() }
            if (digits.length in 13..19 && isLuhnValid(digits)) return true
        }
        return false
    }

    private fun containsGovernmentId(text: String): Boolean {
        if (SSN_REGEX.containsMatchIn(text)) return true
        if (AADHAAR_REGEX.containsMatchIn(text)) return true
        if (PAN_REGEX.containsMatchIn(text)) return true
        LABELED_GOV_ID_REGEX.findAll(text).forEach { m ->
            if (looksLikeGovIdValue(m.groupValues[2])) return true
        }
        return false
    }

    private fun looksLikeGovIdValue(candidate: String): Boolean {
        val clean = candidate.trim()
        val digitCount = clean.count { it.isDigit() }
        val lower = clean.lowercase(Locale.ROOT)
        if (lower in setOf("office", "center", "centre", "number", "card", "application", "renewal", "status")) {
            return false
        }
        return digitCount >= 3 && clean.length in 5..20
    }
}
