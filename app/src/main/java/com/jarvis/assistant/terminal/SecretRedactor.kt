package com.jarvis.assistant.terminal

/** Removes API keys, tokens and private keys from anything that is shown, logged or sent to the AI. */
object SecretRedactor {

    private val PATTERNS = listOf(
        Regex("""-----BEGIN [A-Z ]*PRIVATE KEY-----[\s\S]*?-----END [A-Z ]*PRIVATE KEY-----"""),
        Regex("""\bsk-[A-Za-z0-9_\-]{20,}"""),
        Regex("""\bgh[pousr]_[A-Za-z0-9]{20,}"""),
        Regex("""\bgithub_pat_[A-Za-z0-9_]{20,}"""),
        Regex("""\bAIza[0-9A-Za-z_\-]{30,}"""),
        Regex("""\bAKIA[0-9A-Z]{16}\b"""),
        Regex("""\bxox[baprs]-[A-Za-z0-9\-]{10,}"""),
        Regex("""(?i)\bbearer\s+[A-Za-z0-9._\-]{16,}""")
    )

    // NAME=value or "name: value" for api keys, tokens, secrets, passwords (also ANTHROPIC_API_KEY=..., access_token: ...)
    private val KEY_VALUE = Regex("""(?i)((?:api[_-]?key|token|secret|passw(?:or)?d|authorization)\w*)(\s*[=:]\s*)(\S+)""")

    fun redact(text: String): String {
        var t = text
        for (p in PATTERNS) t = p.replace(t, "[REDACTED]")
        t = KEY_VALUE.replace(t) { m -> m.groupValues[1] + m.groupValues[2] + "[REDACTED]" }
        return t
    }
}
