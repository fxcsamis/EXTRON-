package com.jarvis.assistant.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramAgentTest {
    @Test fun parseSplitsNameAndArgument() {
        val c = TelegramAgent.parse("  SH ls -la /sdcard ")
        assertEquals("sh", c.name)
        assertEquals("ls -la /sdcard", c.arg)
    }

    @Test fun parseWithoutArgument() {
        val c = TelegramAgent.parse("status")
        assertEquals("status", c.name)
        assertEquals("", c.arg)
    }

    @Test fun confirmCommandKeepsBang() {
        assertEquals("sh!", TelegramAgent.parse("sh! rm -rf x").name)
    }

    @Test fun stopAndStatusAreInstant() {
        assertTrue(TelegramAgent.isInstant("stop"))
        assertTrue(TelegramAgent.isInstant("status"))
        assertTrue(TelegramAgent.isInstant("shot"))
    }

    @Test fun normalTasksAreQueued() {
        assertFalse(TelegramAgent.isInstant("open youtube and play a song"))
        assertFalse(TelegramAgent.isInstant("task build the app"))
    }
}
