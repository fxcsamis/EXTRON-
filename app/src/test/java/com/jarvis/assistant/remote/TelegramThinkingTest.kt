package com.jarvis.assistant.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramThinkingTest {
    @Test fun firstStepsShowNoSeconds() = assertEquals("Thinking 💭..", TelegramBridge.thinkingText(1))

    @Test fun longWaitsShowSeconds() = assertTrue(TelegramBridge.thinkingText(4).endsWith("20s"))

    @Test fun everyStepDiffersFromThePreviousOne() {
        // Telegram refuses an edit that does not change the text ("message is not modified"), so consecutive texts must differ.
        for (step in 1..60) assertNotEquals(TelegramBridge.thinkingText(step), TelegramBridge.thinkingText(step + 1))
    }

    @Test fun agentMarkerIsNeverShownAsNormalText() = assertTrue(TelegramAgent.DEFERRED.startsWith("\u0000"))

    @Test
    fun thinkingPhaseLabelsMatchCurrentWorkMode() {
        val proc = TelegramBridge.thinkingText(1, TelegramBridge.ThinkingPhase.PROCESSING, null, 20)
        assertTrue(proc.startsWith("Processing ⚙️"))
        assertTrue(proc.endsWith("20s"))

        val search = TelegramBridge.thinkingText(1, TelegramBridge.ThinkingPhase.SEARCHING, "weather", 5)
        assertEquals("Searching 🌐 (weather)..", search)

        val research = TelegramBridge.thinkingText(2, TelegramBridge.ThinkingPhase.RESEARCHING, "FRS.html", 15)
        assertTrue(research.startsWith("Researching 📚 (FRS.html)..."))
        assertTrue(research.endsWith("15s"))

        val sending = TelegramBridge.thinkingText(1, TelegramBridge.ThinkingPhase.SENDING, "in 10s", 16)
        assertTrue(sending.startsWith("Sending 📤 (in 10s).."))

        assertEquals(TelegramBridge.ThinkingPhase.SEARCHING, TelegramBridge.detectChatThinkingPhase("please web search latest ai"))
        assertEquals(TelegramBridge.ThinkingPhase.RESEARCHING, TelegramBridge.detectChatThinkingPhase("deep research quantum computing"))
        assertEquals(null, TelegramBridge.detectChatThinkingPhase("Hey"))
    }
}
