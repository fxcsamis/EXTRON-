package com.jarvis.assistant.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramBridgeTest {

    @Test
    fun slashCommandsAreNormalized() {
        assertEquals("status", TelegramBridge.normalizeCommand("/status"))
        assertEquals("status", TelegramBridge.normalizeCommand("/status@MyArkitakBot"))
        assertEquals("torch on", TelegramBridge.normalizeCommand("/torch on"))
        assertEquals("torch on", TelegramBridge.normalizeCommand("/torch@MyArkitakBot on"))
        assertEquals("battery koto", TelegramBridge.normalizeCommand("  battery koto "))
    }

    @Test
    fun longTextIsSplitUnderTelegramLimit() {
        val text = (1..800).joinToString("\n") { "line number $it with some padding text" }
        val parts = TelegramBridge.chunk(text)
        assertTrue(parts.size > 1)
        assertTrue(parts.all { it.length <= 4000 })
        assertEquals(text.replace("\n", "").length, parts.joinToString("") { it.replace("\n", "") }.length)
    }

    @Test
    fun shortTextIsNotSplit() {
        assertEquals(listOf("hello"), TelegramBridge.chunk("hello"))
    }

    @Test
    fun telegramErrorsAreExplainedHonestly() {
        assertTrue(TelegramBridge.explain(401, "Unauthorized").contains("token"))
        assertTrue(TelegramBridge.explain(400, "Bad Request: chat not found").contains("chat id"))
        assertTrue(TelegramBridge.explain(403, "Forbidden: bot was blocked by the user").contains("blocked"))
        assertTrue(TelegramBridge.explain(403, "Forbidden: bot can't initiate conversation with a user").contains("Start"))
    }
}
