package com.jarvis.assistant.network

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.background.JarvisConversationService
import com.jarvis.assistant.chat.ChatLlm
import com.jarvis.assistant.data.model.ConversationState
import com.jarvis.assistant.data.model.GeminiConstants
import com.jarvis.assistant.terminal.GeminiText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONArray
import org.json.JSONObject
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

import com.jarvis.assistant.data.model.ChatTurn
import com.jarvis.assistant.ui.chat.JarvisChatAdapter
import android.widget.FrameLayout
import android.widget.TextView
import org.junit.Assert.assertNotNull

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GeminiLiveAndChatPipelineTest {

    private lateinit var app: JarvisApp
    private var prevCustomEndpoint: String = ""

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        app.ensureInit()
        prevCustomEndpoint = app.preferences.customEndpoint
        JarvisConversationService.resetTestHooksForTest()
        JarvisConversationService.clearLiveError()
        app.chatRepository.clearHistory()
        ChatLlm.saveMode(app, "auto", "", "", "")
        shadowOf(Looper.getMainLooper()).idle()
    }

    @After
    fun tearDown() {
        JarvisConversationService.resetTestHooksForTest()
        JarvisConversationService.clearLiveError()
        app.preferences.customEndpoint = prevCustomEndpoint
        app.chatRepository.clearHistory()
        ChatLlm.saveMode(app, "auto", "", "", "")
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun modelNormalizationAndCustomEndpointUrlHandlingWorkCorrectly() {
        assertEquals(
            GeminiConstants.DEFAULT_MODEL,
            GeminiLiveWebSocket.normalizeRequestedModel(GeminiConstants.MODEL_2_5_FLASH_NATIVE_AUDIO)
        )
        assertEquals(
            "models/gemini-2.5-flash-live-preview",
            GeminiLiveWebSocket.normalizeRequestedModel("gemini-2.5-flash-live-preview")
        )
        assertEquals(
            GeminiConstants.DEFAULT_MODEL,
            GeminiLiveWebSocket.normalizeRequestedModel(GeminiConstants.MODEL_3_8_LIVE)
        )
        assertEquals(
            GeminiConstants.DEFAULT_MODEL,
            GeminiLiveWebSocket.normalizeRequestedModel(GeminiConstants.MODEL_3_1_FLASH_AGENT)
        )

        val defaultUrl = GeminiLiveWebSocket.buildWebSocketUrl("AIzaTest123")
        assertTrue(defaultUrl.startsWith("wss://generativelanguage.googleapis.com/"))
        assertTrue(defaultUrl.endsWith("?key=AIzaTest123"))

        val proxyUrl = GeminiLiveWebSocket.buildWebSocketUrl(
            "AIzaTest123",
            "https://proxy.example.com/v1beta/bidi"
        )
        assertEquals("wss://proxy.example.com/v1beta/bidi?key=AIzaTest123", proxyUrl)

        val existingKeyUrl = GeminiLiveWebSocket.buildWebSocketUrl(
            "AIzaTest123",
            "wss://proxy.example.com/ws?key=already_set"
        )
        assertEquals("wss://proxy.example.com/ws?key=already_set", existingKeyUrl)
    }

    @Test
    fun parseBidiModelsFiltersOnlyBidiGenerateContentAndPrioritizesNativeAudio() {
        val sampleJson = """
            {
              "models": [
                {
                  "name": "models/gemini-2.5-flash",
                  "supportedGenerationMethods": ["generateContent"]
                },
                {
                  "name": "models/gemini-2.0-flash-live-001",
                  "supportedGenerationMethods": ["generateContent", "bidiGenerateContent"]
                },
                {
                  "name": "models/gemini-2.5-flash-native-audio-preview-12-2025",
                  "supportedGenerationMethods": ["bidiGenerateContent"]
                }
              ]
            }
        """.trimIndent()

        val parsed = GeminiLiveWebSocket.parseBidiModelsFromListJson(sampleJson)
        assertEquals(
            listOf(
                "models/gemini-2.5-flash-native-audio-preview-12-2025",
                "models/gemini-2.0-flash-live-001"
            ),
            parsed
        )
    }

    @Test
    fun setupProfilesStepDownCleanlyFromFullToMinimal() {
        val dummyTools = JSONArray().put(
            JSONObject().put("name", "ping").put("description", "Ping tool")
        )
        val full = GeminiLiveWebSocket.buildSetupPayloadJson(
            modelName = GeminiConstants.DEFAULT_MODEL,
            voiceName = "Puck",
            systemPrompt = "Hello",
            resumeHandle = "h-1",
            profile = GeminiLiveWebSocket.SetupProfile.FULL,
            toolsArray = dummyTools
        ).getJSONObject("setup")
        assertTrue(full.has("realtime_input_config"))
        val vad = full.getJSONObject("realtime_input_config").getJSONObject("automatic_activity_detection")
        assertEquals("START_SENSITIVITY_HIGH", vad.getString("start_of_speech_sensitivity"))
        assertEquals("END_SENSITIVITY_HIGH", vad.getString("end_of_speech_sensitivity"))
        assertTrue(full.has("context_window_compression"))
        assertTrue(full.has("session_resumption"))
        assertTrue(full.getJSONObject("generation_config").has("thinking_config"))

        val compat = GeminiLiveWebSocket.buildSetupPayloadJson(
            modelName = GeminiConstants.DEFAULT_MODEL,
            voiceName = "Puck",
            systemPrompt = "Hello",
            resumeHandle = null,
            profile = GeminiLiveWebSocket.SetupProfile.COMPAT,
            toolsArray = dummyTools
        ).getJSONObject("setup")
        assertFalse(compat.has("realtime_input_config"))
        assertFalse(compat.has("context_window_compression"))
        assertTrue(compat.has("input_audio_transcription"))

        val minimal = GeminiLiveWebSocket.buildSetupPayloadJson(
            modelName = GeminiConstants.DEFAULT_MODEL,
            voiceName = "Puck",
            systemPrompt = "Hello",
            resumeHandle = null,
            profile = GeminiLiveWebSocket.SetupProfile.MINIMAL,
            toolsArray = dummyTools
        ).getJSONObject("setup")
        assertFalse(minimal.has("input_audio_transcription"))
        assertFalse(minimal.has("output_audio_transcription"))
        assertTrue(minimal.has("tools"))
    }

    @Test
    fun typedPromptsQueueBeforeSetupCompleteFlushOnLiveAndFallbackOn1008() {
        val states = mutableListOf<String>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val ws = GeminiLiveWebSocket(
                apiKey = "AIzaFakeTestKey",
                model = GeminiConstants.DEFAULT_MODEL,
                voiceName = "Charon",
                systemPrompt = "Sys",
                listener = object : GeminiLiveWebSocket.Listener {
                    override fun onConnectionStateChanged(status: String) {
                        states += status
                    }
                    override fun onAudioDataReceived(pcmData: ByteArray) {}
                    override fun onAssistantTextReceived(textChunk: String) {}
                    override fun onUserTextReceived(textChunk: String) {}
                    override fun onInterrupted() {}
                    override fun onTurnCompleted() {}
                    override fun onError(message: String, isFatal: Boolean, errorCode: String?) {}
                    override fun onToolCall(callId: String, name: String, args: JSONObject) {}
                }
            )

            // Sending text while not LIVE must queue instead of silently dropping
            assertFalse(ws.enqueueOrSendClientContent("Hello before setupComplete"))
            assertEquals(1, ws.pendingTextCount())

            // Setup rejection (1008) on a bad optional field must move to RECONNECTING rather than crashing/silently dying
            ws.simulatePreSetupCloseForTest(1008, "Invalid JSON payload: unknown name realtime_input_config")
            assertTrue("Expected RECONNECTING status after 1008 fallback", states.contains("RECONNECTING..."))

            // Once setupComplete arrives, session becomes LIVE and flushes queued text
            ws.simulateServerMessageForTest("""{"setupComplete":{}}""")
            assertTrue(ws.isSessionReady())
            assertTrue(states.contains("LIVE"))
            assertEquals(0, ws.pendingTextCount())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun sendTextMessageWithoutActiveServiceDeliversMainLlmRestReplyAndHonorsMissingKey() {
        // 1. Missing Main LLM API key surfaces an honest FAILED turn in chatRepository (no ChatLlm fallback!)
        JarvisConversationService.apiKeyOverrideForTest = ""
        ChatLlm.saveMode(app, "auto", "gsk_chat_key_should_not_answer_main", "", "")
        JarvisConversationService.sendTextMessage(app, "Hello ARKITAK")
        shadowOf(Looper.getMainLooper()).idle()
        val turnsMissing = app.chatRepository.turns.value
        assertEquals(1, turnsMissing.size)
        assertEquals("Hello ARKITAK", turnsMissing.first().userTranscript)
        assertEquals(ChatTurn.STATUS_FAILED, turnsMissing.first().resolvedStatus)
        assertTrue(turnsMissing.first().jarvisResponse.contains("API key", ignoreCase = true))

        // 2. With Main LLM key configured, headless/permissionless sendTextMessage persists pending immediately,
        // then transitions that exact user turn from PROCESSING -> SUCCESS on REST reply.
        app.chatRepository.clearHistory()
        JarvisConversationService.apiKeyOverrideForTest = "AIzaMainLlmTestKey"
        var capturedKey = ""
        var capturedLastUser = ""
        JarvisConversationService.typedRestOverrideForTest = { key, _, turns ->
            capturedKey = key
            capturedLastUser = turns.last().second
            Thread.sleep(60L)
            GeminiText.Reply("ARKITAK operational and listening, sir.", null)
        }

        JarvisConversationService.sendTextMessage(app, "Status report")

        // Immediately visible with STATUS_PROCESSING before async reply lands
        val pendingNow = app.chatRepository.turns.value
        assertEquals(1, pendingNow.size)
        assertEquals("Status report", pendingNow.first().userTranscript)
        assertEquals(ChatTurn.STATUS_PROCESSING, pendingNow.first().resolvedStatus)

        val deadline = System.currentTimeMillis() + 3_000L
        while (app.chatRepository.turns.value.firstOrNull()?.resolvedStatus == ChatTurn.STATUS_PROCESSING &&
            System.currentTimeMillis() < deadline
        ) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(15L)
        }
        shadowOf(Looper.getMainLooper()).idle()

        val turnsOk = app.chatRepository.turns.value
        assertEquals(1, turnsOk.size)
        assertEquals("AIzaMainLlmTestKey", capturedKey)
        assertEquals("Status report", capturedLastUser)
        assertEquals("Status report", turnsOk.first().userTranscript)
        assertEquals("ARKITAK operational and listening, sir.", turnsOk.first().jarvisResponse)
        assertEquals(ChatTurn.STATUS_SUCCESS, turnsOk.first().resolvedStatus)
        assertEquals(ConversationState.IDLE, JarvisConversationService.conversationState.value)

        // 3. Failed REST delivery NEVER drops user's sent message — preserves it permanently with STATUS_FAILED
        app.chatRepository.clearHistory()
        JarvisConversationService.typedRestOverrideForTest = { _, _, _ ->
            GeminiText.Reply(null, "Network timeout")
        }
        JarvisConversationService.sendTextMessage(app, "Play my favroit song")
        val failDeadline = System.currentTimeMillis() + 3_000L
        while (app.chatRepository.turns.value.firstOrNull()?.resolvedStatus == ChatTurn.STATUS_PROCESSING &&
            System.currentTimeMillis() < failDeadline
        ) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(15L)
        }
        shadowOf(Looper.getMainLooper()).idle()

        val turnsFailed = app.chatRepository.turns.value
        assertEquals(1, turnsFailed.size)
        assertEquals("Play my favroit song", turnsFailed.first().userTranscript)
        assertEquals(ChatTurn.STATUS_FAILED, turnsFailed.first().resolvedStatus)
        assertTrue(turnsFailed.first().jarvisResponse.contains("Network timeout"))
    }

    @Test
    fun chatAdapterRendersYellowGreenRedStatusTicksAndLegacyGsonCompatibility() {
        // Legacy turn deserialized without status field must resolve cleanly to STATUS_SUCCESS
        val legacyTurn = com.google.gson.Gson().fromJson(
            """{"id":"t-legacy","userTranscript":"Legacy Hi","jarvisResponse":"Legacy Hello","timestamp":12345}""",
            ChatTurn::class.java
        )
        assertEquals(ChatTurn.STATUS_SUCCESS, legacyTurn.resolvedStatus)

        app.setTheme(com.jarvis.assistant.R.style.Theme_JarvisAssistant_Dark)
        val adapter = JarvisChatAdapter()
        val parent = FrameLayout(app)
        val holder = adapter.onCreateViewHolder(parent, 0)

        adapter.submitList(
            listOf(
                ChatTurn(id = "1", userTranscript = "Pending SMS", jarvisResponse = "", status = ChatTurn.STATUS_PROCESSING),
                ChatTurn(id = "2", userTranscript = "Done SMS", jarvisResponse = "Done!", status = ChatTurn.STATUS_SUCCESS),
                ChatTurn(id = "3", userTranscript = "Failed SMS", jarvisResponse = "Failed", status = ChatTurn.STATUS_FAILED)
            )
        )
        shadowOf(Looper.getMainLooper()).idle()

        val tickView = holder.itemView.findViewWithTag<TextView>("user_status_tick")
        assertNotNull(tickView)

        adapter.onBindViewHolder(holder, 0)
        assertEquals(0xFFFACC15.toInt(), tickView.currentTextColor)
        assertEquals("✓", tickView.text.toString())

        adapter.onBindViewHolder(holder, 1)
        assertEquals(0xFF22C55E.toInt(), tickView.currentTextColor)
        assertEquals("✓✓", tickView.text.toString())

        adapter.onBindViewHolder(holder, 2)
        assertEquals(0xFFEF4444.toInt(), tickView.currentTextColor)
        assertEquals("✕", tickView.text.toString())
    }

    @Test
    fun voiceAudioFallbackBuildsValidWavAndDeliversSpokenTurnReply() = kotlinx.coroutines.runBlocking {
        // 1. WAV container wrapping of raw 16kHz PCM produces a valid RIFF/WAVE header
        val pcm = ByteArray(6400) { idx -> ((idx * 17) and 0x7F).toByte() }
        val wav = GeminiText.pcm16kToWavBytes(pcm)
        assertEquals(44 + pcm.size, wav.size)
        assertEquals('R'.code.toByte(), wav[0])
        assertEquals('I'.code.toByte(), wav[1])
        assertEquals('W'.code.toByte(), wav[8])
        assertEquals('A'.code.toByte(), wav[9])

        // 2. Multimodal answerAudioUtterance sends inlineData audio/wav when transcript is empty
        var seenAudioMime = ""
        GeminiText.postOverrideForTest = { _, _, payload ->
            val parts = payload.getJSONArray("contents").getJSONObject(0).getJSONArray("parts")
            seenAudioMime = parts.getJSONObject(0).getJSONObject("inlineData").getString("mimeType")
            GeminiText.HttpPostResponse(
                200,
                """{"candidates":[{"content":{"parts":[{"text":"আমি শুনেছি, এখনই করে দিচ্ছি।"}]}}]}"""
            )
        }
        try {
            val audioReply = GeminiText.answerAudioUtterance(
                ctx = app,
                apiKey = "AIzaTestVoiceKey",
                system = "Sys",
                history = emptyList(),
                pcm16k = pcm,
                transcriptHint = "",
                tools = JSONArray()
            ) { _, _ -> JSONObject().put("success", true) }
            assertEquals("audio/wav", seenAudioMime)
            assertEquals("আমি শুনেছি, এখনই করে দিচ্ছি।", audioReply.text)
        } finally {
            GeminiText.postOverrideForTest = null
        }

        // 3. JarvisConversationService.scheduleVoiceRestFallback recovers silent Live voice turn into chatRepository
        app.chatRepository.clearHistory()
        JarvisConversationService.voiceRestOverrideForTest = { _, _, _, receivedPcm, hint ->
            assertEquals(pcm.size, receivedPcm.size)
            assertEquals("", hint)
            GeminiText.Reply("হ্যাঁ শুনছি, বলো কী সাহায্য করতে পারি?", null)
        }
        val seq = 42L
        val field = JarvisConversationService::class.java.getDeclaredField("activeVoiceTurnSeq").apply {
            isAccessible = true
        }
        (field.get(null) as java.util.concurrent.atomic.AtomicLong).set(seq)

        JarvisConversationService.scheduleVoiceRestFallback(
            ctx = app,
            apiKey = "AIzaTestVoiceKey",
            transcriptHint = "",
            pcmAudio = pcm,
            voiceSeq = seq,
            delayMs = 10L
        )
        val deadline = System.currentTimeMillis() + 3_000L
        while (app.chatRepository.turns.value.isEmpty() && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(15L)
        }
        shadowOf(Looper.getMainLooper()).idle()

        val recovered = app.chatRepository.turns.value
        assertEquals(1, recovered.size)
        assertEquals("🎤 Voice message", recovered.first().userTranscript)
        assertEquals("হ্যাঁ শুনছি, বলো কী সাহায্য করতে পারি?", recovered.first().jarvisResponse)
        assertEquals(ChatTurn.STATUS_SUCCESS, recovered.first().resolvedStatus)
    }
}
