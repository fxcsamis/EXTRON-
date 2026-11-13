package com.jarvis.assistant.terminal

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SecretRedactorTest {

    @Test
    fun keysAndTokensAreRemoved() {
        val out = SecretRedactor.redact(
            "key sk-abcdefghijklmnopqrstuvwx123456 and ghp_abcdefghijklmnopqrstuvwx1234 " +
                "ANTHROPIC_API_KEY=supersecretvalue and Authorization: Bearer abcdefghijklmnopqrstuv"
        )
        assertFalse(out.contains("sk-abcdefghijklmnopqrstuvwx123456"))
        assertFalse(out.contains("ghp_abcdefghijklmnopqrstuvwx1234"))
        assertFalse(out.contains("supersecretvalue"))
        assertFalse(out.contains("abcdefghijklmnopqrstuv"))
        assertTrue(out.contains("[REDACTED]"))
    }

    @Test
    fun normalTextIsKept() {
        val text = "cloning into 'repo'... done. 42 files changed"
        assertTrue(SecretRedactor.redact(text) == text)
    }
}
