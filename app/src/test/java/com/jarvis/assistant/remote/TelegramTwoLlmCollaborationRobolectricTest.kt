package com.jarvis.assistant.remote

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.jarvis.assistant.audio.auth.VoicePermission
import com.jarvis.assistant.audio.auth.VoicePermissionPolicy
import com.jarvis.assistant.background.JarvisConversationService
import com.jarvis.assistant.chat.ChatLlm
import com.jarvis.assistant.offline.OfflineMode
import com.jarvis.assistant.panic.DisarmSource
import com.jarvis.assistant.panic.PanicController
import com.jarvis.assistant.panic.PanicPinStore
import com.jarvis.assistant.util.PhoneAccess
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TelegramTwoLlmCollaborationRobolectricTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var ctx: Application
    private val botToken = "123456:TEST_TWO_LLM_TOKEN_00000"
    private val chatId = "777666555"

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        TelegramBridge.resetTestHooks()
        OfflineMode.end(ctx)
        TelegramRemote.save(ctx, botToken, chatId, enabled = true)
        TelegramAgent.attach(ctx)
        TelegramAgent.mainApiKeyProvider = { "fake-main-llm-key" }
        PanicController.stateMachine.disarm(DisarmSource.TELEGRAM_OWNER, authorized = true)
        PanicPinStore.setArmedPersisted(ctx, false)
        PanicPinStore.clearPin(ctx)
        PanicPinStore.clearSmsPassword(ctx)
    }

    @After
    fun tearDown() {
        PhoneAccess.storageRootProvider = { android.os.Environment.getExternalStorageDirectory().canonicalFile }
        PhoneAccess.allFilesGrantOverride = null
        TelegramAgent.applyDeferredOfflineResumeIfAny(ctx)
        TelegramAgent.detach()
        TelegramBridge.resetTestHooks()
        OfflineMode.end(ctx)
        PanicController.stateMachine.disarm(DisarmSource.TELEGRAM_OWNER, authorized = true)
        PanicPinStore.setArmedPersisted(ctx, false)
        PanicPinStore.clearPin(ctx)
        PanicPinStore.clearSmsPassword(ctx)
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
            return future.get(2, TimeUnit.SECONDS)
        } finally {
            exec.shutdownNow()
        }
    }

    @Test
    fun panicPhrasesNeverReturnEmpty_andSetPinNeverLeaksToChatHistory() = runSuspendPumpingMainLooper {
        val recordedTurns = mutableListOf<List<Pair<String, String>>>()
        TelegramBridge.telegramChatResponder = { _, _, turns ->
            recordedTurns += turns.map { it.first to it.second }
            val latest = turns.last().second.lowercase()
            when {
                latest.contains("panic") && !PanicPinStore.hasPin(ctx) -> ChatLlm.TelegramChatOutcome(
                    text = "Panic PIN is not set yet. Send 'set pin <4-12 digits>' first and tell me permanent or minutes.",
                    delegatedTask = null,
                    error = null
                )
                latest.contains("10 minutes") -> ChatLlm.TelegramChatOutcome(
                    text = null,
                    delegatedTask = "arm panic_mode for 10 minutes",
                    error = null
                )
                else -> ChatLlm.TelegramChatOutcome("Ready, King.", null, null)
            }
        }

        // Exact "Panic mode on" must prompt meaningfully (never empty / "(empty)")
        val exactPanic = TelegramBridge.answer(ctx, botToken, chatId, "Panic mode on")
        assertTrue("Exact 'Panic mode on' reply must not be blank: '$exactPanic'", exactPanic.isNotBlank())
        assertNotEquals("(empty)", exactPanic.trim())
        assertTrue(exactPanic.contains("PIN", ignoreCase = true) || exactPanic.contains("set pin", ignoreCase = true))

        // Natural-language Banglish phrases go to Chat LLM (never "(empty)" and never "/help" refusal)
        for (phrase in listOf("Panic mode on koro", "Panic mode in kora")) {
            val reply = TelegramBridge.answer(ctx, botToken, chatId, phrase)
            assertTrue("Natural panic reply must not be blank: '$reply'", reply.isNotBlank())
            assertNotEquals("(empty)", reply.trim())
            assertFalse("Must not fall back to /help refusal: $reply", reply.contains("Send /help"))
        }

        // Setting PIN via "set pin 4821" must be intercepted outside LLM history and never echoed
        val setPinReply = TelegramBridge.answer(ctx, botToken, chatId, "set pin 4821")
        assertTrue("PIN should be persisted in salted hash store", PanicPinStore.verifyPin(ctx, "4821"))
        assertFalse("Reply must NEVER echo raw PIN", setPinReply.contains("4821"))
        assertTrue(setPinReply.contains("PIN saved", ignoreCase = true))

        // Next Chat LLM turn must NEVER see "4821" in conversation history
        val ackReply = TelegramBridge.answer(ctx, botToken, chatId, "How are you")
        assertEquals("Ready, King.", ackReply)
        assertTrue(recordedTurns.isNotEmpty())
        val allHistoryText = recordedTurns.flatten().joinToString("\n") { it.second }
        assertFalse("Raw PIN digits must NEVER enter Chat LLM history", allHistoryText.contains("4821"))
    }

    @Test
    fun banglishActionsClassifyCorrectly_whileSmallTalkStaysInChat() {
        assertEquals(MessageIntent.AGENT, TelegramMessageClassifier.classify("Facebook open koro"))
        assertEquals(MessageIntent.AGENT, TelegramMessageClassifier.classify("Locked phone"))
        assertEquals(MessageIntent.AGENT, TelegramMessageClassifier.classify("phone lock koro"))
        assertEquals(MessageIntent.CHAT, TelegramMessageClassifier.classify("Ki koro"))
        assertEquals(MessageIntent.CHAT, TelegramMessageClassifier.classify("Hey"))
        assertEquals(MessageIntent.CHAT, TelegramMessageClassifier.classify("Panic mode on koro"))
        assertEquals(MessageIntent.CHAT, TelegramMessageClassifier.classify("Emergency mode in kora dao"))
    }

    @Test
    fun chatLlmDelegationWakesOfflineMode_runsBackgroundFileTaskWithoutA11y_andReArmsOfflineMode() =
        runSuspendPumpingMainLooper {
            OfflineMode.start(ctx, 30 * 60_000L)
            assertTrue("OfflineMode should start ON", OfflineMode.isOffline(ctx))

            val sentMessages = Collections.synchronizedList(mutableListOf<String>())
            val replyLatch = CountDownLatch(1)
            val msgSeq = AtomicLong(10L)
            TelegramBridge.testTransport = object : TelegramBridge.TestTransport {
                override fun send(chatId: String, text: String, hasYesNoMarkup: Boolean): Long {
                    if (!text.startsWith("Thinking")) {
                        sentMessages += text
                        replyLatch.countDown()
                    }
                    return msgSeq.getAndIncrement()
                }

                override fun edit(chatId: String, messageId: Long, text: String, hasYesNoMarkup: Boolean) {
                    if (!text.startsWith("Thinking")) {
                        sentMessages += text
                        replyLatch.countDown()
                    }
                }
            }

            TelegramBridge.telegramChatResponder = { _, sysPrompt, turns ->
                assertTrue("System prompt must expose read-only device capabilities", sysPrompt.contains("LIVE PHONE STATUS"))
                assertTrue("Offline mode status flag should be visible to Chat LLM", sysPrompt.contains("Offline Mode: ON"))
                ChatLlm.TelegramChatOutcome(
                    text = null,
                    delegatedTask = "Find FRS.html in shared storage and send it to Telegram using send_file_to_telegram without unlocking screen. Original request: ${turns.last().second}",
                    error = null
                )
            }

            val answerResult = TelegramBridge.answer(ctx, botToken, chatId, "Amer phone a thaka FRS.html file ta amaka dao")
            assertEquals(
                "Background file delegation should start silent task without Accessibility preflight",
                TelegramAgent.DEFERRED,
                answerResult
            )
            assertFalse(
                "Must NOT prompt for Accessibility for background file search task",
                sentMessages.any { it.contains(TelegramBridge.A11Y_PROMPT_TEXT) }
            )
            assertFalse(
                "OfflineMode should be temporarily woken while delegated task executes",
                OfflineMode.isOffline(ctx)
            )

            // Simulate silent task completion arriving from JarvisConversationService
            TelegramBridge.chatLlmResponder = { _, _, _ ->
                ChatLlm.Reply("Sent FRS.html to your Telegram without unlocking the screen.", null)
            }
            JarvisConversationService.silentTaskOutcomeListener?.invoke(
                RemoteTaskOutcome(
                    success = true,
                    steps = 1,
                    whatChanged = "send_file_to_telegram",
                    errors = "",
                    rawText = "Sent FRS.html (128 bytes) in background."
                )
            )

            assertTrue("Telegram outcome reply should be dispatched", replyLatch.await(5, TimeUnit.SECONDS))
            assertTrue("OfflineMode MUST automatically re-arm after delegated task completes", OfflineMode.isOffline(ctx))
            assertTrue(
                "Final Telegram reply should note offline mode resumed",
                sentMessages.any { it.contains("Offline mode is back on until") }
            )
        }

    @Test
    fun sendFileToTelegram_findsNestedFileInBackgroundWithoutUnlock_andUploadsDocument() =
        runSuspendPumpingMainLooper {
            val storageRoot = tempFolder.newFolder("shared_storage")
            val nested = File(storageRoot, "Download/Projects/FRS.html").apply {
                parentFile?.mkdirs()
                writeText("<html><body><h1>FRS Spec</h1></body></html>")
            }

            PhoneAccess.storageRootProvider = { storageRoot.canonicalFile }
            PhoneAccess.allFilesGrantOverride = { true }

            val capturedDocs = Collections.synchronizedList(mutableListOf<Triple<String, Long, String>>())
            TelegramBridge.testTransport = object : TelegramBridge.TestTransport {
                override fun send(chatId: String, text: String, hasYesNoMarkup: Boolean): Long = 1L
                override fun edit(chatId: String, messageId: Long, text: String, hasYesNoMarkup: Boolean) {}
                override fun sendDocument(chatId: String, fileName: String, sizeBytes: Long, caption: String): Long {
                    capturedDocs += Triple(fileName, sizeBytes, caption)
                    return 42L
                }
            }

            val hit = PhoneAccess.handle(
                "send_file_to_telegram",
                ctx,
                JSONObject().put("query", "FRS.html")
            )
            assertTrue("Existing file should send successfully: $hit", hit.optBoolean("success"))
            assertTrue("Must report background execution without unlock", hit.optBoolean("background_without_unlock"))
            assertEquals("FRS.html", hit.optString("file_name"))
            assertEquals(1, capturedDocs.size)
            assertEquals("FRS.html", capturedDocs[0].first)
            assertEquals(nested.length(), capturedDocs[0].second)

            val miss = PhoneAccess.handle(
                "send_file_to_telegram",
                ctx,
                JSONObject().put("query", "NON_EXISTENT_999.pdf")
            )
            assertFalse(miss.optBoolean("success"))
            assertTrue("Missing file must report not_found_in_background", miss.optBoolean("not_found_in_background"))
        }

    @Test
    fun sendFileToTelegram_supportsTargetUsernameFallback_andDelaySeconds() =
        runSuspendPumpingMainLooper {
            val storageRoot = tempFolder.newFolder("shared_storage_target")
            File(storageRoot, "Download/OLIVIA--main.zip").apply {
                parentFile?.mkdirs()
                writeBytes(ByteArray(256) { 7 })
            }
            PhoneAccess.storageRootProvider = { storageRoot.canonicalFile }
            PhoneAccess.allFilesGrantOverride = { true }

            val captured = Collections.synchronizedList(mutableListOf<Triple<String, String, Long>>())
            TelegramBridge.testTransport = object : TelegramBridge.TestTransport {
                override fun send(chatId: String, text: String, hasYesNoMarkup: Boolean): Long = 1L
                override fun edit(chatId: String, messageId: Long, text: String, hasYesNoMarkup: Boolean) {}
                override fun sendDocument(chatId: String, fileName: String, sizeBytes: Long, caption: String): Long {
                    captured += Triple(chatId, fileName, sizeBytes)
                    return 99L
                }
            }

            // 1. Cached @username mapping sends directly to that resolved chat ID after delay
            TelegramBridge.recordKnownChatUsername(ctx, "Shanto1416", "555444333")
            val directHit = PhoneAccess.handle(
                "send_file_to_telegram",
                ctx,
                JSONObject()
                    .put("query", "OLIVIA-main.zip")
                    .put("target_chat", "@Shanto1416")
                    .put("delay_seconds", 1)
            )
            assertTrue("Should resolve relaxed filename and cached @username: $directHit", directHit.optBoolean("success"))
            assertEquals("OLIVIA--main.zip", directHit.optString("file_name"))
            assertEquals(1, directHit.optInt("delay_applied_seconds"))
            assertEquals("555444333", captured.last().first)

            // 2. Unreachable @username (never pressed /start on bot) with non-test HTTP or transport failure is reported honestly.
            // Without testTransport override, uncached @username falls back cleanly on SendResult(false) — verify via custom override:
            TelegramBridge.resetTestHooks()
            val t2 = tempFolder.newFolder("shared_storage_fallback")
            File(t2, "Download/Report.pdf").apply {
                parentFile?.mkdirs()
                writeBytes(ByteArray(128) { 3 })
            }
            PhoneAccess.storageRootProvider = { t2.canonicalFile }
            assertEquals(null, TelegramBridge.resolveChatIdForUsername(ctx, "@NeverStartedUser"))
        }

    @Test
    fun requestSensitiveToolConfirmation_handlesCallbackQueryWithoutEarlyExpiryOrDuplicateError() =
        runSuspendPumpingMainLooper {
            val sentMsgs = Collections.synchronizedList(mutableListOf<Pair<String, Boolean>>())
            val editedMsgs = Collections.synchronizedList(mutableListOf<String>())
            val promptReady = CountDownLatch(1)
            val dupReplyReady = CountDownLatch(1)
            val seq = AtomicLong(200L)
            TelegramBridge.testTransport = object : TelegramBridge.TestTransport {
                override fun send(chatId: String, text: String, hasYesNoMarkup: Boolean): Long {
                    sentMsgs += text to hasYesNoMarkup
                    if (hasYesNoMarkup && text.contains("Confirm sensitive action")) {
                        promptReady.countDown()
                    }
                    if (text.contains("Already allowed")) {
                        dupReplyReady.countDown()
                    }
                    return seq.getAndIncrement()
                }

                override fun edit(chatId: String, messageId: Long, text: String, hasYesNoMarkup: Boolean) {
                    editedMsgs += text
                }
            }

            val exec = java.util.concurrent.Executors.newSingleThreadExecutor()
            val confirmFuture = exec.submit<Boolean> {
                runBlocking {
                    TelegramBridge.requestSensitiveToolConfirmation(
                        ctx,
                        "tg-test-1",
                        "send_file_to_telegram",
                        """{"query":"OLIVIA--main.zip"}"""
                    )
                }
            }
            try {
                assertTrue("Confirmation prompt should be sent", promptReady.await(3, TimeUnit.SECONDS))
                val cid = TelegramBridge.latestPendingConfirmId(chatId)
                assertFalse("confirmId should exist", cid.isNullOrBlank())
                val firstTap = TelegramBridge.injectUpdate(
                    ctx,
                    JSONObject().put("update_id", 9001L).put(
                        "callback_query",
                        JSONObject()
                            .put("id", "cb-1")
                            .put("from", JSONObject().put("id", chatId.toLong()).put("username", "owner"))
                            .put("message", JSONObject().put("message_id", 200L).put("text", "Confirm sensitive action").put("chat", JSONObject().put("id", chatId.toLong())))
                            .put("data", "sens:$cid:yes")
                    )
                )
                assertTrue(firstTap)
                assertTrue("YES callback must approve confirmation", confirmFuture.get(3, TimeUnit.SECONDS))

                // Rapid duplicate tap should report "Already allowed." instead of "This confirmation already expired."
                TelegramBridge.injectUpdate(
                    ctx,
                    JSONObject().put("update_id", 9002L).put(
                        "callback_query",
                        JSONObject()
                            .put("id", "cb-2")
                            .put("from", JSONObject().put("id", chatId.toLong()).put("username", "owner"))
                            .put("message", JSONObject().put("message_id", 200L).put("text", "[Allowed] Allowed").put("chat", JSONObject().put("id", chatId.toLong())))
                            .put("data", "sens:$cid:yes")
                    )
                )
                assertTrue("Duplicate callback tap should reply 'Already allowed.'", dupReplyReady.await(3, TimeUnit.SECONDS))
            } finally {
                exec.shutdownNow()
            }
        }

    @Test
    fun sendFileToTelegram_isGatedAsSensitiveFileTool() {
        assertTrue(SensitiveRemoteToolPolicy.isSensitive("send_file_to_telegram"))
        assertEquals(VoicePermission.SENSITIVE_FILES, VoicePermissionPolicy.permissionForTool("send_file_to_telegram"))
        assertTrue(VoicePermissionPolicy.requiresChallengeResponse("send_file_to_telegram"))
    }

    @Test
    fun chatLlmHallucinatedDelegationMarker_isDetectedAndAutoRecoveredToArkitak() = runSuspendPumpingMainLooper {
        assertTrue(ChatLlm.looksLikeHallucinatedDelegation("অবশ্যই কিং! আপনার ফোনটি লক করে দিচ্ছি।\n*(Delegating task to ARKITAK...)*"))
        assertTrue(ChatLlm.looksLikeHallucinatedDelegation("*(Delegating task to ARKITAK...)*"))
        assertFalse(ChatLlm.looksLikeHallucinatedDelegation("Hey King! Good morning."))

        assertEquals(
            "অবশ্যই কিং! আপনার ফোনটি লক করে দিচ্ছি।",
            ChatLlm.sanitizeTelegramModelText("অবশ্যই কিং! আপনার ফোনটি লক করে দিচ্ছি।\n*(Delegating task to ARKITAK...)*")
        )

        OfflineMode.start(ctx, 20 * 60_000L)
        val routedTasks = Collections.synchronizedList(mutableListOf<String>())
        TelegramBridge.delegatedTaskRouter = { _, _, _, task ->
            routedTasks += task
            "ARKITAK executed: $task"
        }
        TelegramBridge.telegramChatResponder = { _, _, _ ->
            ChatLlm.TelegramChatOutcome(
                text = "অবশ্যই কিং! আবহাওয়া চেক করে দিচ্ছি।\n*(Delegating task to ARKITAK...)*",
                delegatedTask = null,
                error = null
            )
        }

        val r1 = TelegramBridge.answer(ctx, botToken, chatId, "Today wether")
        assertFalse("Must never leak literal *(Delegating task to ARKITAK...)*: $r1", r1.contains("Delegating task to ARKITAK", ignoreCase = true))
        assertTrue("Recovered delegation must reach ARKITAK: $r1", r1.contains("ARKITAK executed: Today wether"))
        assertEquals(listOf("Today wether"), routedTasks)

        // Following up with plain "Yes" when Chat LLM hallucinates delegation resolves the preceding non-yes user turn.
        val r2 = TelegramBridge.answer(ctx, botToken, chatId, "Yes")
        assertFalse("Must never leak literal marker on Yes follow-up: $r2", r2.contains("Delegating task to ARKITAK", ignoreCase = true))
        assertEquals(listOf("Today wether", "Today wether"), routedTasks)
        assertTrue("OfflineMode should remain intact after task recovery completes", OfflineMode.isOffline(ctx))
    }

    @Test
    fun banglishPhoneLockedKoro_isRecognizedAsDirectLockTask() {
        assertEquals(MessageIntent.AGENT, TelegramMessageClassifier.classify("phone locked koro"))
        assertEquals(MessageIntent.AGENT, TelegramMessageClassifier.classify("Amer abbu ka call koro"))
        assertTrue(TelegramAgent.isDirectLockPhoneTask("phone locked koro"))
        assertTrue(TelegramAgent.isDirectLockPhoneTask("phone lock koro"))
        assertFalse(TelegramAgent.isDirectLockPhoneTask("unlock phone and call abbu"))
    }
}
