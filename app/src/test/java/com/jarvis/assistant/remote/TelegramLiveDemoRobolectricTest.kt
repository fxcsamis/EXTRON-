package com.jarvis.assistant.remote

import android.app.Application
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.jarvis.assistant.chat.ChatLlm
import com.jarvis.assistant.offline.OfflineMode
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TelegramLiveDemoRobolectricTest {

    private lateinit var ctx: Application
    private val botToken = "123456:TEST_BOT_TOKEN_LOCAL_DEMO_00000"
    private val chatId = "999888777"

    private data class RecordedReply(
        val chatId: String,
        val text: String,
        val hasYesNoMarkup: Boolean,
        val isEdit: Boolean
    )

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        TelegramBridge.resetTestHooks()
        OfflineMode.end(ctx)
        TelegramRemote.save(ctx, botToken, chatId, enabled = true)
    }

    @After
    fun tearDown() {
        TelegramBridge.resetTestHooks()
        OfflineMode.end(ctx)
        TelegramRemote.save(ctx, "", "", enabled = false)
    }

    private fun <T> runSuspendPumpingMainLooper(block: suspend () -> T): T {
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
    fun handlerCallsClassifierBeforeOfflineGate_andNeverChecksOfflineModeForPlainChat() = runSuspendPumpingMainLooper {
        OfflineMode.start(ctx, 60 * 60_000L)
        assertTrue(OfflineMode.isOffline(ctx))

        val events = mutableListOf<String>()
        var offlineChecks = 0
        var agentDispatches = 0

        TelegramBridge.intentClassifier = { msg ->
            events += "classify:$msg"
            TelegramMessageClassifier.classify(msg)
        }
        TelegramBridge.offlineModeChecker = { c ->
            offlineChecks++
            events += "offlineCheck"
            OfflineMode.isOffline(c)
        }
        TelegramBridge.chatLlmResponder = { _, _, turns ->
            events += "chatLlm:${turns.last().second}"
            ChatLlm.Reply("Hey King! Good to hear from you.", null)
        }
        TelegramBridge.delegatedTaskRouter = { _, _, _, task ->
            agentDispatches++
            events += "agentRoute:$task"
            "agent-ok"
        }

        // Plain chat messages MUST classify first and NEVER invoke offlineModeChecker or delegatedTaskRouter.
        for (plainMsg in listOf("Hey", "hi", "thanks", "how are you", "what's the weather")) {
            val reply = TelegramBridge.answer(ctx, botToken, chatId, plainMsg)
            assertFalse("Unexpected offline prompt for '$plainMsg': $reply", reply.contains("Offline mode is ON"))
            assertFalse("Unexpected come-online prompt for '$plainMsg': $reply", reply.contains("should I come online", ignoreCase = true))
            assertFalse("Unexpected agent-deferred leak for '$plainMsg': $reply", reply.contains("agent-deferred"))
            assertEquals("Hey King! Good to hear from you.", reply)
        }
        assertEquals("offlineModeChecker must NEVER be invoked for plain chat", 0, offlineChecks)
        assertEquals("delegatedTaskRouter must NEVER be invoked for plain chat", 0, agentDispatches)

        // Explicit `chat <text>` command also never invokes offlineModeChecker.
        val explicitChatReply = TelegramBridge.answer(ctx, botToken, chatId, "chat how are you")
        assertEquals("Hey King! Good to hear from you.", explicitChatReply)
        assertEquals(0, offlineChecks)

        // Task message MUST run classify BEFORE offlineCheck.
        events.clear()
        val taskReply = TelegramBridge.answer(ctx, botToken, chatId, "play a song")
        assertTrue(taskReply.contains("Offline mode is ON"))
        assertTrue(taskReply.contains("Should I come online just for this task?"))
        assertEquals(1, offlineChecks)
        assertEquals(listOf("classify:play a song", "offlineCheck"), events)
    }

    @Test
    fun liveDemo_offlineModeOn_debugInjectorSequenceMatchesExpectedTranscript() {
        OfflineMode.start(ctx, 60 * 60_000L)
        assertTrue("OfflineMode must be active before demo", OfflineMode.isOffline(ctx))

        val offlineChecks = AtomicInteger(0)
        TelegramBridge.offlineModeChecker = { c ->
            offlineChecks.incrementAndGet()
            OfflineMode.isOffline(c)
        }
        TelegramBridge.chatLlmResponder = { _, _, turns ->
            val userMsg = turns.last().second
            val answer = when (userMsg.lowercase()) {
                "hey" -> "Hey King! Always here for you. What's up?"
                "hi" -> "Hi King! How's your day going?"
                "thanks" -> "Anytime, King!"
                else -> "Got it, King."
            }
            ChatLlm.Reply(answer, null)
        }

        val replies = Collections.synchronizedList(mutableListOf<RecordedReply>())
        val nextId = AtomicLong(100L)
        var currentLatch: CountDownLatch? = null

        TelegramBridge.testTransport = object : TelegramBridge.TestTransport {
            override fun send(chatId: String, text: String, hasYesNoMarkup: Boolean): Long {
                val id = nextId.getAndIncrement()
                if (text != "Thinking 💭") {
                    replies += RecordedReply(chatId, text, hasYesNoMarkup, isEdit = false)
                    currentLatch?.countDown()
                }
                return id
            }

            override fun edit(chatId: String, messageId: Long, text: String, hasYesNoMarkup: Boolean) {
                replies += RecordedReply(chatId, text, hasYesNoMarkup, isEdit = true)
                currentLatch?.countDown()
            }
        }

        val receiver = DebugTelegramInjectReceiver()
        var seqUpdateId = 80_001L
        fun injectAndAwait(text: String): RecordedReply {
            val before = replies.size
            val latch = CountDownLatch(1)
            currentLatch = latch
            receiver.onReceive(
                ctx,
                Intent(DebugTelegramInjectReceiver.ACTION_DEBUG_INJECT)
                    .putExtra(DebugTelegramInjectReceiver.EXTRA_TEXT, text)
                    .putExtra(DebugTelegramInjectReceiver.EXTRA_CHAT_ID, chatId)
                    .putExtra(DebugTelegramInjectReceiver.EXTRA_UPDATE_ID, seqUpdateId++)
            )
            val deadline = System.currentTimeMillis() + 5_000L
            while (latch.count > 0 && System.currentTimeMillis() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10L)
            }
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue("Timed out waiting for bot reply to '$text'", replies.size > before)
            return replies.last()
        }

        val demoInputs = listOf(
            "Hey",
            "hi",
            "thanks",
            "play a song",
            "turn on panic mode for 10 minutes"
        )
        val transcript = mutableListOf<Pair<String, RecordedReply>>()
        for (input in demoInputs) {
            val out = injectAndAwait(input)
            transcript += input to out
            println("[PART_D_OFFLINE_ON] user=\"$input\" -> bot=\"${out.text.replace("\n", " | ")}\"")
        }

        // First 3 plain chat replies: immediate Chat LLM replies, 0 offline checks, zero gate prompts
        assertEquals(0, offlineChecks.get().let { total ->
            // Only the 2 task messages ("play a song", "turn on panic mode for 10 minutes") checked offlineMode!
            assertEquals("Expected offlineModeChecker called ONLY for the 2 agent tasks", 2, total)
            0
        })

        for (i in 0..2) {
            val replyText = transcript[i].second.text
            assertFalse("Reply #$i leaked Offline mode gate: $replyText", replyText.contains("Offline mode is ON"))
            assertFalse("Reply #$i leaked come-online prompt: $replyText", replyText.contains("should I come online", ignoreCase = true))
            assertFalse("Reply #$i leaked agent-deferred: $replyText", replyText.contains("agent-deferred"))
        }
        assertEquals("Hey King! Always here for you. What's up?", transcript[0].second.text)
        assertEquals("Hi King! How's your day going?", transcript[1].second.text)
        assertEquals("Anytime, King!", transcript[2].second.text)

        // Task messages #4 and #5 MUST go through the Offline Mode gate
        assertTrue(transcript[3].second.text.contains("Offline mode is ON until"))
        assertTrue(transcript[3].second.text.contains("play a song"))
        assertTrue(transcript[3].second.text.contains("Should I come online just for this task?"))

        assertTrue(transcript[4].second.text.contains("Offline mode is ON until"))
        assertTrue(transcript[4].second.text.contains("turn on panic mode for 10 minutes"))
        assertTrue(transcript[4].second.text.contains("Should I come online just for this task?"))

        // Bonus check: replying "Yes" to the deferred offline prompt MUST NOT emit "\u0000agent-deferred"
        TelegramBridge.agentRunnerOnResume = { _, _ -> TelegramAgent.DEFERRED }
        val yesReply = injectAndAwait("Yes")
        println("[PART_D_OFFLINE_RESUME] user=\"Yes\" -> bot=\"${yesReply.text}\"")
        assertFalse("Must NEVER emit agent-deferred sentinel", yesReply.text.contains("agent-deferred"))
        assertFalse("Must NEVER contain NUL byte", yesReply.text.contains("\u0000"))
    }

    @Test
    fun liveDemo_onlineMode_agentTasksHitAccessibilityPreflightWhileChatBypassesIt() {
        OfflineMode.end(ctx)
        assertFalse(OfflineMode.isOffline(ctx))

        TelegramBridge.chatLlmResponder = { _, _, turns ->
            ChatLlm.Reply("Chat direct reply to: ${turns.last().second}", null)
        }

        val replies = Collections.synchronizedList(mutableListOf<RecordedReply>())
        val nextId = AtomicLong(500L)
        var currentLatch: CountDownLatch? = null

        TelegramBridge.testTransport = object : TelegramBridge.TestTransport {
            override fun send(chatId: String, text: String, hasYesNoMarkup: Boolean): Long {
                val id = nextId.getAndIncrement()
                if (text != "Thinking 💭") {
                    replies += RecordedReply(chatId, text, hasYesNoMarkup, isEdit = false)
                    currentLatch?.countDown()
                }
                return id
            }

            override fun edit(chatId: String, messageId: Long, text: String, hasYesNoMarkup: Boolean) {
                replies += RecordedReply(chatId, text, hasYesNoMarkup, isEdit = true)
                currentLatch?.countDown()
            }
        }

        val receiver = DebugTelegramInjectReceiver()
        var seqUpdateId = 90_001L
        fun injectAndAwait(text: String): RecordedReply {
            val before = replies.size
            val latch = CountDownLatch(1)
            currentLatch = latch
            receiver.onReceive(
                ctx,
                Intent(DebugTelegramInjectReceiver.ACTION_DEBUG_INJECT)
                    .putExtra(DebugTelegramInjectReceiver.EXTRA_TEXT, text)
                    .putExtra(DebugTelegramInjectReceiver.EXTRA_CHAT_ID, chatId)
                    .putExtra(DebugTelegramInjectReceiver.EXTRA_UPDATE_ID, seqUpdateId++)
            )
            val deadline = System.currentTimeMillis() + 5_000L
            while (latch.count > 0 && System.currentTimeMillis() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10L)
            }
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue("Timed out waiting for bot reply to '$text'", replies.size > before)
            return replies.last()
        }

        for (chatMsg in listOf("Hey", "hi", "thanks")) {
            val r = injectAndAwait(chatMsg)
            println("[PART_D_ONLINE_CHAT] user=\"$chatMsg\" -> bot=\"${r.text}\"")
            assertEquals("Chat direct reply to: $chatMsg", r.text)
            assertFalse(r.hasYesNoMarkup)
        }

        for (taskMsg in listOf("play a song", "turn on panic mode for 10 minutes")) {
            val r = injectAndAwait(taskMsg)
            println("[PART_D_ONLINE_AGENT] user=\"$taskMsg\" -> bot=\"${r.text}\" yesNo=${r.hasYesNoMarkup}")
            assertEquals(TelegramBridge.A11Y_PROMPT_TEXT, r.text)
            assertTrue("Expected YES/NO accessibility preflight prompt for '$taskMsg'", r.hasYesNoMarkup)
        }
    }

    @Test
    fun chatLlmStaysOperationalAndWatchdogRemainsScheduledWhenArkitakStoppedOrSnoozed() = runSuspendPumpingMainLooper {
        com.jarvis.assistant.background.KeepAlive.setUserStopped(ctx, true)
        com.jarvis.assistant.background.KeepAlive.startSnooze(ctx, 3_600_000L)
        try {
            TelegramRemoteService.ensure(ctx)
            assertTrue(
                "Telegram watchdog must remain scheduled even when ARKITAK is stopped/snoozed",
                TelegramRemoteService.isWatchdogScheduled(ctx)
            )
            TelegramBridge.chatLlmResponder = { _, _, _ ->
                ChatLlm.Reply("Hey King! Telegram Chat LLM is still live even while ARKITAK is off.", null)
            }
            val reply = TelegramBridge.answer(ctx, botToken, chatId, "Hey")
            assertEquals("Hey King! Telegram Chat LLM is still live even while ARKITAK is off.", reply)
        } finally {
            TelegramRemoteService.cancelWatchdog(ctx)
            com.jarvis.assistant.background.KeepAlive.endSnooze(ctx)
            com.jarvis.assistant.background.KeepAlive.setUserStopped(ctx, false)
        }
    }

    @Test
    fun unconfiguredChatLlmNeverFallsBackToSmsOrOfflineCommands() = runSuspendPumpingMainLooper {
        ChatLlm.saveMode(ctx, "auto", "", "", "")
        assertFalse(ChatLlm.isConfigured(ctx))

        for (msg in listOf("Hey", "sms on akt123456", "send sms to Mom hello", "battery", "time")) {
            val reply = TelegramBridge.answer(ctx, botToken, chatId, msg)
            assertEquals(
                "Expected exact Chat LLM unconfigured response for '$msg', got: $reply",
                ChatLlm.UNCONFIGURED_MESSAGE,
                reply
            )
            assertFalse("Must never invoke SMS command replies for '$msg': $reply", reply.contains("SMS", ignoreCase = true))
        }

        // 'offline off' is handled directly without SMS / OfflineCommands
        OfflineMode.start(ctx, 60_000L)
        assertTrue(OfflineMode.isOffline(ctx))
        val offlineOffReply = TelegramBridge.answer(ctx, botToken, chatId, "offline off")
        assertTrue(offlineOffReply.contains("OFF", ignoreCase = true))
        assertFalse(OfflineMode.isOffline(ctx))

        // ARKITAK remote status and delegated routing operate independently without Chat LLM key
        val statusReply = TelegramBridge.answer(ctx, botToken, chatId, "status")
        assertTrue(statusReply.contains("ARKITAK service:"))
        assertEquals(
            TelegramRouteAction.RUN_SILENT_AGENT,
            TelegramRouter.routeTelegramRequest(
                state = VoiceAppState.SLEEP,
                senderAllowed = true,
                needsAgent = true,
                accessibilityEnabled = true
            )
        )
    }

    @Test
    fun deferredOfflineTaskKeepsOfflineModeOffUntilSilentTaskOutcomeThenRearms() = runSuspendPumpingMainLooper {
        ChatLlm.saveMode(ctx, "auto", "", "", "")
        OfflineMode.start(ctx, 30 * 60_000L)
        assertTrue(OfflineMode.isOffline(ctx))

        val sent = Collections.synchronizedList(mutableListOf<RecordedReply>())
        var completionLatch = CountDownLatch(1)
        TelegramBridge.testTransport = object : TelegramBridge.TestTransport {
            override fun send(chatId: String, text: String, hasYesNoMarkup: Boolean): Long {
                if (text != "Thinking 💭") {
                    sent += RecordedReply(chatId, text, hasYesNoMarkup, isEdit = false)
                    completionLatch.countDown()
                }
                return 700L + sent.size
            }
            override fun edit(chatId: String, messageId: Long, text: String, hasYesNoMarkup: Boolean) {
                sent += RecordedReply(chatId, text, hasYesNoMarkup, isEdit = true)
                completionLatch.countDown()
            }
        }
        TelegramAgent.attach(ctx)
        TelegramAgent.mainApiKeyProvider = { "test-main-key" }
        TelegramBridge.agentRunnerOnResume = { app, task ->
            TelegramAgent.enqueueSilentTask(app, task, chatId, thinking = null)
        }

        try {
            // Step 1: Task arrives while offline -> prompts owner
            val prompt = TelegramBridge.answer(ctx, botToken, chatId, "open youtube")
            assertTrue(prompt.contains("Offline mode is ON until"))

            // Step 2: Owner replies Yes -> returns DEFERRED and OfflineMode MUST remain OFF while silent task executes
            val yesRes = TelegramBridge.answer(ctx, botToken, chatId, "Yes")
            assertEquals(TelegramAgent.DEFERRED, yesRes)
            assertFalse("OfflineMode must stay OFF while deferred silent task is running", OfflineMode.isOffline(ctx))

            // Step 3: Silent task finishes -> OfflineMode is automatically re-armed and final reply contains resume notice
            completionLatch = CountDownLatch(1)
            com.jarvis.assistant.background.JarvisConversationService.silentTaskOutcomeListener?.invoke(
                RemoteTaskOutcome(success = true, steps = 1, whatChanged = "Opened YouTube", errors = "", rawText = "Opened YouTube.")
            )
            assertTrue("Timed out waiting for final Telegram reply", completionLatch.await(5, TimeUnit.SECONDS))
            assertTrue("OfflineMode must re-arm automatically after silent task outcome", OfflineMode.isOffline(ctx))
            assertTrue("Expected final Telegram reply after outcome", sent.isNotEmpty())
            val finalReply = sent.last().text
            assertTrue("Final reply should mention Offline mode back on: $finalReply", finalReply.contains("Offline mode is back on until"))
        } finally {
            TelegramAgent.detach()
        }
    }
}


