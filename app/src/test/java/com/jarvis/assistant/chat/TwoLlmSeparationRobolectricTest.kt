package com.jarvis.assistant.chat

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.jarvis.assistant.background.KeepAlive
import com.jarvis.assistant.longmem.ChatProxy
import com.jarvis.assistant.offline.OfflineMode
import com.jarvis.assistant.remote.MessageIntent
import com.jarvis.assistant.remote.TelegramAgent
import com.jarvis.assistant.remote.TelegramBridge
import com.jarvis.assistant.remote.TelegramMessageClassifier
import com.jarvis.assistant.remote.TelegramRemote
import com.jarvis.assistant.remote.TelegramRouter
import com.jarvis.assistant.remote.VoiceAppState
import com.jarvis.assistant.util.PhoneAccess
import com.jarvis.assistant.util.PromptGenerator
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TwoLlmSeparationRobolectricTest {

    private lateinit var ctx: Application
    private val botToken = "123456:TEST_BOT_TOKEN_TWO_LLM_00000"
    private val chatId = "777666555"

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        TelegramBridge.resetTestHooks()
        OfflineMode.end(ctx)
        KeepAlive.setUserStopped(ctx, false)
        KeepAlive.endSnooze(ctx)
        ChatLlm.saveMode(ctx, "auto", "", "", "")
        TelegramRemote.save(ctx, botToken, chatId, enabled = true)
    }

    @After
    fun tearDown() {
        TelegramBridge.resetTestHooks()
        OfflineMode.end(ctx)
        KeepAlive.setUserStopped(ctx, false)
        KeepAlive.endSnooze(ctx)
        ChatLlm.saveMode(ctx, "auto", "", "", "")
        TelegramRemote.save(ctx, "", "", enabled = false)
    }

    private fun <T> runBlockingWithMainLooper(block: suspend () -> T): T {
        val exec = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val future = exec.submit<T> { runBlocking { block() } }
            val deadline = System.currentTimeMillis() + 10_000L
            while (!future.isDone && System.currentTimeMillis() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10L)
            }
            shadowOf(Looper.getMainLooper()).idle()
            return future.get(1, TimeUnit.SECONDS)
        } finally {
            exec.shutdownNow()
        }
    }

    @Test
    fun unconfiguredChatLlm_refusesAllConversationalAndAudioCallsWithExactMessage() = runBlockingWithMainLooper {
        assertFalse(ChatLlm.isConfigured(ctx))
        assertFalse(ChatLlm.hasGeminiKey(ctx))
        assertEquals("", ChatLlm.config(ctx).apiKey)
        assertEquals(ChatLlm.UNCONFIGURED_MESSAGE, ChatLlm.describe(ctx))

        val reply = ChatLlm.chat(ctx, "system", listOf("user" to "Hey"))
        assertNull(reply.text)
        assertEquals(ChatLlm.UNCONFIGURED_MESSAGE, reply.error)

        val tgOutcome = ChatLlm.chatForTelegram(ctx, "system", listOf("user" to "Hey"))
        assertNull(tgOutcome.text)
        assertNull(tgOutcome.delegatedTask)
        assertEquals(ChatLlm.UNCONFIGURED_MESSAGE, tgOutcome.error)

        val audioReply = ChatLlm.chatAudio(ctx, "system", emptyList(), ByteArray(320), json = true)
        assertNull(audioReply.text)
        assertEquals(ChatLlm.UNCONFIGURED_MESSAGE, audioReply.error)
    }

    @Test
    fun unconfiguredChatLlm_nonGeminiChatKeyRejectsMainLlmAudioFallback() = runBlockingWithMainLooper {
        ChatLlm.saveMode(ctx, "auto", "gsk_separate_groq_key_123456", "", "")
        assertTrue(ChatLlm.isConfigured(ctx))
        assertFalse("Groq key must NOT report hasGeminiKey=true via Main LLM", ChatLlm.hasGeminiKey(ctx))

        val audioReply = ChatLlm.chatAudio(ctx, "system", emptyList(), ByteArray(320), json = true)
        assertNull(audioReply.text)
        assertTrue(
            "Expected explicit message refusing Main LLM fallback for speech: ${audioReply.error}",
            audioReply.error?.contains("Main LLM cannot be used") == true
        )
    }

    @Test
    fun unconfiguredChatLlm_blocksSmsChatProxyAndTelegramMessagingWithoutFallback() = runBlockingWithMainLooper {
        assertFalse(ChatLlm.isConfigured(ctx))

        val smsSendRes = PhoneAccess.handle(
            "send_sms",
            ctx,
            JSONObject().put("to", "+15551234567").put("message", "Hello").put("confirmed", true)
        )
        assertFalse(smsSendRes.optBoolean("success", true))
        assertEquals(ChatLlm.UNCONFIGURED_MESSAGE, smsSendRes.optString("message"))

        val smsReadRes = PhoneAccess.handle("read_sms", ctx, JSONObject())
        assertFalse(smsReadRes.optBoolean("success", true))
        assertEquals(ChatLlm.UNCONFIGURED_MESSAGE, smsReadRes.optString("message"))

        val proxyRes = ChatProxy.handleTool(
            ctx,
            JSONObject().put("action", "start").put("contact", "Alex")
        )
        assertFalse(proxyRes.optBoolean("success", true))
        assertEquals(ChatLlm.UNCONFIGURED_MESSAGE, proxyRes.optString("message"))

        var delegatedCalled = 0
        TelegramBridge.delegatedTaskRouter = { _, _, _, _ ->
            delegatedCalled++
            "should-not-run"
        }

        for (msg in listOf(
            "Hey",
            "send sms to Mom hello",
            "send a text to John",
            "read my sms",
            "message Alex on WhatsApp",
            "agent send sms to Mom hi"
        )) {
            val reply = TelegramBridge.answer(ctx, botToken, chatId, msg)
            assertEquals("Expected UNCONFIGURED_MESSAGE for '$msg'", ChatLlm.UNCONFIGURED_MESSAGE, reply)
        }
        assertEquals("Main LLM router must NEVER be invoked for chat/messaging when Chat LLM is unconfigured", 0, delegatedCalled)
    }

    @Test
    fun configuredChatLlm_worksIndependentlyWhenArkitakIsStopped() = runBlockingWithMainLooper {
        ChatLlm.saveMode(ctx, "auto", "gsk_independent_chat_llm_key_999", "", "")
        assertTrue(ChatLlm.isConfigured(ctx))

        KeepAlive.setUserStopped(ctx, true)
        KeepAlive.startSnooze(ctx, 3_600_000L)

        var chatCalls = 0
        TelegramBridge.chatLlmResponder = { _, _, turns ->
            chatCalls++
            ChatLlm.Reply("Chat LLM reply: ${turns.last().second}", null)
        }

        val reply = TelegramBridge.answer(ctx, botToken, chatId, "Hey, how are you?")
        assertEquals("Chat LLM reply: Hey, how are you?", reply)
        assertEquals(1, chatCalls)
    }

    @Test
    fun mainLlm_deviceTasksStayIndependentEvenWhenChatLlmUnconfigured() = runBlockingWithMainLooper {
        assertFalse(ChatLlm.isConfigured(ctx))

        var delegatedTask: String? = null
        TelegramBridge.delegatedTaskRouter = { _, _, _, task ->
            delegatedTask = task
            "main-llm-dispatched:$task"
        }

        val reply = TelegramBridge.answer(ctx, botToken, chatId, "turn on flashlight")
        assertEquals("main-llm-dispatched:turn on flashlight", reply)
        assertEquals("turn on flashlight", delegatedTask)

        // When Accessibility is off, TelegramBridge sends A11Y_PROMPT_TEXT via transport and returns DEFERRED.
        val sentReplies = mutableListOf<String>()
        TelegramBridge.testTransport = object : TelegramBridge.TestTransport {
            override fun send(chatId: String, text: String, hasYesNoMarkup: Boolean): Long {
                sentReplies += text
                return 1L
            }
            override fun edit(chatId: String, messageId: Long, text: String, hasYesNoMarkup: Boolean) {
                sentReplies += text
            }
        }
        val deferredReply = TelegramBridge.answer(ctx, botToken, chatId, "agent open YouTube")
        assertTrue(
            "Expected DEFERRED with A11Y prompt sent, got reply='$deferredReply' sent=$sentReplies",
            (deferredReply == TelegramAgent.DEFERRED && sentReplies.any { it == TelegramBridge.A11Y_PROMPT_TEXT }) ||
                deferredReply == TelegramBridge.A11Y_PROMPT_TEXT ||
                deferredReply.contains("Main LLM", ignoreCase = true)
        )

        // And when Main LLM itself lacks a key, Main LLM tasks refuse cleanly without falling back to Chat LLM.
        val missingMainKeyReply = TelegramAgent.enqueueSilentTask(ctx, "open YouTube", chatId, null)
        assertTrue(
            "Expected Main LLM refusal without Chat LLM fallback, got: $missingMainKeyReply",
            missingMainKeyReply.contains("Main LLM", ignoreCase = true) &&
                missingMainKeyReply.contains("Chat LLM cannot take over", ignoreCase = true)
        )
    }

    @Test
    fun messageClassifier_distinguishesSmsMessagingFromGeneralDeviceTasks() {
        assertTrue(TelegramMessageClassifier.isMessagingOrSmsRequest("send sms to Mom hello"))
        assertTrue(TelegramMessageClassifier.isMessagingOrSmsRequest("please send a text to Dad"))
        assertTrue(TelegramMessageClassifier.isMessagingOrSmsRequest("read my sms"))
        assertTrue(TelegramMessageClassifier.isMessagingOrSmsRequest("message Alex"))
        assertTrue(TelegramMessageClassifier.isMessagingOrSmsRequest("check unread messages"))

        assertFalse(TelegramMessageClassifier.isMessagingOrSmsRequest("play a song"))
        assertFalse(TelegramMessageClassifier.isMessagingOrSmsRequest("turn on panic mode for 10 minutes"))
        assertFalse(TelegramMessageClassifier.isMessagingOrSmsRequest("turn on flashlight"))
        assertFalse(TelegramMessageClassifier.isMessagingOrSmsRequest("what's the weather"))

        assertEquals(MessageIntent.AGENT, TelegramMessageClassifier.classify("turn on flashlight"))
        assertEquals(MessageIntent.CHAT, TelegramMessageClassifier.classify("Hey"))
    }

    @Test
    fun promptGenerator_containsStrictTwoLlmSeparationMandate() {
        val prompt = PromptGenerator.generateSystemPrompt(
            personality = "ARKITAK",
            userName = "My King"
        )
        assertTrue(prompt.contains("TWO-LLM ARCHITECTURE"))
        assertTrue(prompt.contains(ChatLlm.UNCONFIGURED_MESSAGE))
    }
}
