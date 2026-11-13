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
}
