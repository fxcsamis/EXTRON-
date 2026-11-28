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
        // 1. Missing Main LLM API key surfaces an honest error turn in chatRepository (no ChatLlm fallback!)
        JarvisConversationService.apiKeyOverrideForTest = ""
        ChatLlm.saveMode(app, "auto", "gsk_chat_key_should_not_answer_main", "", "")
        JarvisConversationService.sendTextMessage(app, "Hello ARKITAK")
        shadowOf(Looper.getMainLooper()).idle()
        val turnsMissing = app.chatRepository.turns.value
        assertEquals(1, turnsMissing.size)
        assertEquals("Hello ARKITAK", turnsMissing.first().userTranscript)
        assertTrue(turnsMissing.first().jarvisResponse.contains("API key", ignoreCase = true))

        // 2. With Main LLM key configured, headless/permissionless sendTextMessage executes Main-LLM REST path
        app.chatRepository.clearHistory()
        JarvisConversationService.apiKeyOverrideForTest = "AIzaMainLlmTestKey"
        var capturedKey = ""
        var capturedLastUser = ""
        JarvisConversationService.typedRestOverrideForTest = { key, _, turns ->
            capturedKey = key
            capturedLastUser = turns.last().second
            GeminiText.Reply("ARKITAK operational and listening, sir.", null)
        }

        JarvisConversationService.sendTextMessage(app, "Status report")

        val deadline = System.currentTimeMillis() + 3_000L
        while (app.chatRepository.turns.value.isEmpty() && System.currentTimeMillis() < deadline) {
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
        assertEquals(ConversationState.IDLE, JarvisConversationService.conversationState.value)
    }
}
