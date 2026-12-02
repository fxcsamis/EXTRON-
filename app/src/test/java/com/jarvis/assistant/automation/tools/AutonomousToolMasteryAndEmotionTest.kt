package com.jarvis.assistant.automation.tools

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.background.JarvisConversationService
import com.arkitak.guardian.agent.GuardianToolRegistry
import com.jarvis.assistant.automation.tools.ArkitakToolCatalog
import com.jarvis.assistant.data.model.ChatTurn
import com.jarvis.assistant.data.preferences.CommanderProfile
import com.jarvis.assistant.data.preferences.CommanderProfile.EmotionState
import com.jarvis.assistant.lifemonitor.LifeMonitorPreferences
import com.jarvis.assistant.network.GeminiLiveWebSocket
import com.jarvis.assistant.terminal.GeminiText
import com.jarvis.assistant.util.ArchitectIntelligenceCore
import com.jarvis.assistant.util.PromptGenerator
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AutonomousToolMasteryAndEmotionTest {

    private lateinit var app: JarvisApp

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        app.ensureInit()
        GeminiText.postOverrideForTest = null
        JarvisConversationService.resetTestHooksForTest()
        JarvisConversationService.clearLiveError()
        app.chatRepository.clearHistory()
        app.getSharedPreferences(CommanderProfile.PREF_NAME, android.content.Context.MODE_PRIVATE)
            .edit().clear().commit()
        PersistentToolRegistry.resetForTest()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @After
    fun tearDown() {
        GeminiText.postOverrideForTest = null
        JarvisConversationService.resetTestHooksForTest()
        JarvisConversationService.clearLiveError()
        app.chatRepository.clearHistory()
        PersistentToolRegistry.resetForTest()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun allDeclaredCatalogToolsResolveToRealHandlers_noUnknownTools() = runBlocking {
        val decls = ArkitakToolCatalog.allDeclarations()
        assertTrue("Expected large full catalog of tools", decls.size >= 50)

        val safeArgsByTool = mapOf(
            "terminal_output" to JSONObject().put("chars", 100),
            "terminal_task_status" to JSONObject(),
            "terminal_task_stop" to JSONObject(),
            "read_error_log" to JSONObject(),
            "tool_registry" to JSONObject().put("action", "status"),
            "plan_autonomous_task" to JSONObject().put("goal", "check device battery status"),
            "autonomous_intelligence" to JSONObject().put("action", "status"),
            "device_status" to JSONObject().put("type", "battery"),
            "memory_stats" to JSONObject(),
            "profile_get" to JSONObject(),
            "life_activity_monitor" to JSONObject().put("action", "status"),
            "routine_scheduler" to JSONObject().put("action", "list"),
            GuardianToolRegistry.TOOL_GET_DASHBOARD to JSONObject(),
            GuardianToolRegistry.TOOL_GET_FOCUS_STATUS to JSONObject(),
            GuardianToolRegistry.TOOL_GET_STRIKE_MODE_STATUS to JSONObject(),
            "english_tutor" to JSONObject().put("action", "get_session_context"),
            "app_usage" to JSONObject().put("days", 1),
            "list_installed_apps" to JSONObject().put("query", "settings"),
            "voice_auth_status" to JSONObject().put("action", "status"),
            "power_guard" to JSONObject().put("action", "status"),
            "panic_mode" to JSONObject().put("action", "status"),
            "screen_monitor" to JSONObject().put("action", "status"),
            "list_scheduled_tasks" to JSONObject(),
            "schedule_task" to JSONObject(),
            "gaming_command_center" to JSONObject().put("action", "status"),
            "gaming_app_freeze" to JSONObject().put("action", "status"),
            "vault_list" to JSONObject(),
            "execute_tool_batch" to JSONObject().put("calls", JSONArray()),
            "plan_and_execute" to JSONObject().put("goal", "").put("subtasks", JSONArray())
        )

        val unknownTools = mutableListOf<String>()
        for ((toolName, args) in safeArgsByTool) {
            val out = ArkitakToolDispatcher.execute(
                ctx = app,
                name = toolName,
                args = args,
                origin = ArkitakToolDispatcher.Origin.REST_CHAT,
                ownerVerified = true
            )
            if (out.optString("message").startsWith("Unknown tool:", ignoreCase = true)) {
                unknownTools += toolName
            }
        }
        assertTrue("Tools fell through as unknown: $unknownTools", unknownTools.isEmpty())

        // Also assert strict owner gate blocks sensitive tool when ownerVerified=false
        val denied = ArkitakToolDispatcher.execute(
            ctx = app,
            name = "send_sms",
            args = JSONObject().put("phone_number", "12345").put("message", "hi"),
            origin = ArkitakToolDispatcher.Origin.LIVE_VOICE,
            ownerVerified = false
        )
        assertFalse(denied.optBoolean("success", true))
        assertTrue(denied.optBoolean("blocked_by_owner_gate", false))
    }

    @Test
    fun geminiTextChatWithTools_preservesThoughtSignatureAndChainsMultipleTools() = runBlocking {
        val capturedPayloads = mutableListOf<JSONObject>()
        var step = 0
        GeminiText.postOverrideForTest = { _, _, payload ->
            capturedPayloads += payload
            step++
            when (step) {
                1 -> GeminiText.HttpPostResponse(
                    code = 200,
                    body = JSONObject().put(
                        "candidates",
                        JSONArray().put(
                            JSONObject().put(
                                "content",
                                JSONObject()
                                    .put("role", "model")
                                    .put(
                                        "parts",
                                        JSONArray().put(
                                            JSONObject()
                                                .put("thoughtSignature", "sig-xyz-999")
                                                .put(
                                                    "functionCall",
                                                    JSONObject()
                                                        .put("name", "remember_fact")
                                                        .put("args", JSONObject().put("text", "Owner loves black coffee at night"))
                                                )
                                        )
                                    )
                            )
                        )
                    ).toString()
                )
                2 -> GeminiText.HttpPostResponse(
                    code = 200,
                    body = JSONObject().put(
                        "candidates",
                        JSONArray().put(
                            JSONObject().put(
                                "content",
                                JSONObject()
                                    .put("role", "model")
                                    .put(
                                        "parts",
                                        JSONArray().put(
                                            JSONObject().put(
                                                "functionCall",
                                                JSONObject()
                                                    .put("name", "memory_recall")
                                                    .put("args", JSONObject().put("query", "black coffee"))
                                            )
                                        )
                                    )
                            )
                        )
                    ).toString()
                )
                else -> GeminiText.HttpPostResponse(
                    code = 200,
                    body = JSONObject().put(
                        "candidates",
                        JSONArray().put(
                            JSONObject().put(
                                "content",
                                JSONObject()
                                    .put("role", "model")
                                    .put("parts", JSONArray().put(JSONObject().put("text", "মনে রেখেছি — তোমার ব্ল্যাক কফির অভ্যাস এখন মেমোরিতে সেভ আছে।")))
                            )
                        )
                    ).toString()
                )
            }
        }

        val reply = GeminiText.chatWithTools(
            ctx = app,
            apiKey = "test-key-123",
            system = "System prompt",
            turns = listOf("user" to "Remember I love black coffee at night"),
            tools = ArkitakToolCatalog.allFunctionDeclarationsArray()
        ) { name, args ->
            ArkitakToolDispatcher.execute(
                ctx = app,
                name = name,
                args = args,
                origin = ArkitakToolDispatcher.Origin.REST_CHAT,
                ownerVerified = true
            )
        }

        assertEquals(2, reply.toolCalls.size)
        assertEquals("remember_fact", reply.toolCalls[0].name)
        assertEquals("memory_recall", reply.toolCalls[1].name)
        assertTrue(reply.toolCalls[0].result.optBoolean("success", false))
        assertTrue(reply.text.orEmpty().contains("মনে রেখেছি"))

        // Verify second request preserved thoughtSignature + functionResponse cleanly
        assertEquals(3, capturedPayloads.size)
        val round2Serialized = capturedPayloads[1].toString()
        assertTrue("thoughtSignature must be preserved across rounds", round2Serialized.contains("sig-xyz-999"))
        assertTrue("functionResponse must be sent cleanly", round2Serialized.contains("functionResponse"))
        assertTrue("functionDeclarations must be attached", capturedPayloads[0].has("tools"))
    }

    @Test
    fun jarvisServiceTypedChat_usesRestToolLoopAndSensesEmotion() = runBlocking {
        JarvisConversationService.apiKeyOverrideForTest = "test-api-key"
        var callNum = 0
        GeminiText.postOverrideForTest = { _, _, _ ->
            callNum++
            if (callNum == 1) {
                GeminiText.HttpPostResponse(
                    200,
                    JSONObject().put(
                        "candidates",
                        JSONArray().put(
                            JSONObject().put(
                                "content",
                                JSONObject().put(
                                    "parts",
                                    JSONArray().put(
                                        JSONObject().put(
                                            "functionCall",
                                            JSONObject()
                                                .put("name", "tool_registry")
                                                .put("args", JSONObject().put("action", "status"))
                                        )
                                    )
                                )
                            )
                        )
                    ).toString()
                )
            } else {
                GeminiText.HttpPostResponse(
                    200,
                    JSONObject().put(
                        "candidates",
                        JSONArray().put(
                            JSONObject().put(
                                "content",
                                JSONObject().put(
                                    "parts",
                                    JSONArray().put(
                                        JSONObject().put("text", "মন খারাপ হলে একটু শ্বাস নাও, আমি সাথেই আছি। টুল রেজিস্ট্রি চেক করে দেখেছি সব সিস্টেম রেডি আছে।")
                                    )
                                )
                            )
                        )
                    ).toString()
                )
            }
        }

        JarvisConversationService.sendTextMessage(app, "Ajke khub mon kharap lagche, check tool registry status")

        val deadline = System.currentTimeMillis() + 5_000L
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            val lastTurn = app.chatRepository.turns.value.lastOrNull()
            if (lastTurn != null && lastTurn.status == ChatTurn.STATUS_SUCCESS) break
            kotlinx.coroutines.delay(50L)
        }

        val finalTurn = app.chatRepository.turns.value.lastOrNull()
        assertNotNull(finalTurn)
        assertEquals(ChatTurn.STATUS_SUCCESS, finalTurn!!.status)
        assertTrue(finalTurn.jarvisResponse.contains("সব সিস্টেম রেডি"))
        assertTrue("Expected tool loop to execute at least twice", callNum >= 2)
        assertEquals(EmotionState.SAD_LOW, CommanderProfile.currentEmotionReading(app).state)
    }

    @Test
    fun emotionDetectionCoversBengaliBanglishEnglish_andAttunesPrompts() {
        val sad = CommanderProfile.analyzeAndRecordEmotion(app, "ajke khub eka lagche, valo lagche na...", nowMs = 10_000L)
        assertEquals(EmotionState.SAD_LOW, sad.state)
        assertTrue(sad.intensity >= 2)
        val sadNote = CommanderProfile.emotionalAttunementNote(sad)
        assertTrue(sadNote.contains("low", ignoreCase = true) || sadNote.contains("EMOTIONAL ATTUNEMENT"))

        val angry = CommanderProfile.analyzeAndRecordEmotion(app, "bar bar kaj korche na!! khibor ache ajke!", nowMs = 20_000L)
        assertEquals(EmotionState.FRUSTRATED_ANGRY, angry.state)

        val stressed = CommanderProfile.analyzeAndRecordEmotion(app, "খুব টেনশন আর চাপ লাগছে, পারছি না", nowMs = 30_000L)
        assertEquals(EmotionState.STRESSED_OVERWHELMED, stressed.state)

        val tired = CommanderProfile.analyzeAndRecordEmotion(app, "ghoom pacche, matha betha exhausted today", nowMs = 40_000L)
        assertEquals(EmotionState.TIRED_EXHAUSTED, tired.state)

        val excited = CommanderProfile.analyzeAndRecordEmotion(app, "দারুণ কাজ করেছে! Awesome, we did it!!", nowMs = 50_000L)
        assertEquals(EmotionState.EXCITED_PROUD, excited.state)

        // Neutral turn decades smoothly without losing presence immediately, and decays after expiry
        val expired = CommanderProfile.currentEmotionReading(app, nowMs = 50_000L + 60L * 60_000L)
        assertEquals(EmotionState.CALM, expired.state)

        // enrichTurnPayload injects emotional attunement automatically
        val (_, payload) = CommanderProfile.enrichTurnPayload(app, "mon kharap hoye ache")
        assertTrue(payload.contains("EMOTIONAL ATTUNEMENT"))

        // Integrated architecture + System prompt reflect Guardian autonomy & subtle emotion
        val archPrompt = ArchitectIntelligenceCore.integratedArchitectureSection("Boss")
        assertTrue(archPrompt.contains("guardian_block_app"))
        assertTrue(archPrompt.contains("guardian_activate_strike_mode"))

        val sysPrompt = PromptGenerator.generateSystemPrompt(
            personality = "Balanced",
            userName = "Boss",
            commanderSection = CommanderProfile.promptBlock(app, "Boss")
        )
        assertTrue(sysPrompt.contains("EMOTIONAL PRESENCE") || sysPrompt.contains("AUTONOMOUS TOOL MASTERY"))
        assertTrue(sysPrompt.contains("তুমি"))

        val setupJson = GeminiLiveWebSocket.buildSetupPayloadJson(
            modelName = "models/gemini-2.5-flash-native-audio-preview-12-2025",
            voiceName = "Algenib",
            systemPrompt = "System",
            resumeHandle = null,
            profile = GeminiLiveWebSocket.SetupProfile.FULL
        )
        val genCfg = setupJson.getJSONObject("setup").getJSONObject("generation_config")
        assertEquals(512, genCfg.getJSONObject("thinking_config").getInt("thinking_budget"))
    }

    @Test
    fun persistentToolRegistrySummaryIncludesAllCategoriesWithoutPrematureTruncation() {
        PersistentToolRegistry.syncIfNeeded(app)
        val summary = PersistentToolRegistry.promptSection(app)
        assertTrue("Expected full registry summary over 3000 chars", summary.length > 3_000)
        assertTrue("Expected autonomous full-control header", summary.contains("complete autonomous authority"))
        assertTrue("Expected cron/gaming/shizuku tools present", summary.contains("schedule_task") && summary.contains("gaming_command_center"))
        assertFalse("Should still respect bounded ceiling", summary.length > 7_600)
    }
}
