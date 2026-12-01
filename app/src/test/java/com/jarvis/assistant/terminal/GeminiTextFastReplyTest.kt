package com.jarvis.assistant.terminal

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.jarvis.assistant.chat.ChatLlm
import com.jarvis.assistant.offline.OfflineMode
import com.jarvis.assistant.offline.SmsAiBridge
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GeminiTextFastReplyTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        GeminiText.postOverrideForTest = null
        SmsAiBridge.resetForTest()
        OfflineMode.setOwnerNumber(context, null)
        OfflineMode.setSmsEnabled(context, false)
    }

    @After
    fun tearDown() {
        GeminiText.postOverrideForTest = null
        SmsAiBridge.resetForTest()
        OfflineMode.clearSmsThread(context, "+8801712345678")
        OfflineMode.setOwnerNumber(context, null)
        OfflineMode.setSmsEnabled(context, false)
    }

    @Test
    fun geminiTextDisablesThinkingForZeroLatencyAndRetriesCleanlyOnThinkingRejection() = runBlocking {
        val payloads = mutableListOf<Boolean>()
        GeminiText.postOverrideForTest = { _, _, payload ->
            val hasZeroThinking = payload.optJSONObject("generationConfig")
                ?.optJSONObject("thinkingConfig")
                ?.optInt("thinkingBudget", -1) == 0
            payloads += hasZeroThinking
            if (payloads.size == 1) {
                GeminiText.HttpPostResponse(
                    code = 400,
                    body = """{"error":{"message":"thinkingConfig is not supported by this model"}}"""
                )
            } else {
                GeminiText.HttpPostResponse(
                    code = 200,
                    body = """{"candidates":[{"content":{"parts":[{"text":"Fast reply ready."}]}}]}"""
                )
            }
        }

        val reply = GeminiText.chat(
            ctx = context,
            apiKey = "AIzaTestKey",
            system = "Be fast",
            turns = listOf("user" to "hi"),
            json = false
        )

        assertEquals("Fast reply ready.", reply.text)
        assertEquals(listOf(true, false), payloads)
    }

    @Test
    fun smsAiBridgeSkipsSecondLlmFollowUpForCleanShortToolResults() = runBlocking {
        OfflineMode.setOwnerNumber(context, "+8801712345678")
        OfflineMode.setSmsEnabled(context, true)

        var delegateCalls = 0
        SmsAiBridge.chatDelegateOverride = { _, _, _ ->
            delegateCalls++
            ChatLlm.TelegramChatOutcome(
                text = null,
                delegatedTask = "status",
                error = null
            )
        }

        val reply = SmsAiBridge.processIncomingSms(
            ctx = context,
            sender = "+8801712345678",
            text = "check system right now",
            pinVerified = false
        )

        assertEquals(1, delegateCalls)
        assertTrue("Expected direct tool summary without extra LLM round-trip, got: $reply", reply.contains("Offline mode:", ignoreCase = true))
        assertFalse(reply.contains("error", ignoreCase = true))
    }
}
