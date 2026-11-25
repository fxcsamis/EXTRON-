package com.jarvis.assistant.automation.tools

import com.jarvis.assistant.audio.OwnerVoiceManager
import com.jarvis.assistant.background.JarvisConversationService
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolBatchExecutorTest {

    private fun call(id: String, name: String, vararg kv: Pair<String, Any>): ToolBatchExecutor.BatchToolCall {
        val args = JSONObject()
        kv.forEach { (k, v) -> args.put(k, v) }
        return ToolBatchExecutor.BatchToolCall(id, name, args)
    }

    @Test
    fun allStepsExecuteSequentiallyUpToMaxFive() = runBlocking {
        val calls = listOf(
            call("c1", "open_app", "app_name" to "Spotify"),
            call("c2", "inspect_screen"),
            call("c3", "click_ui_element", "target_name" to "Search"),
            call("c4", "type_text", "text" to "ambient"),
            call("c5", "press_key", "key" to "back")
        )
        val trace = mutableListOf<String>()

        val report = ToolBatchExecutor.executeBatch(
            calls = calls,
            strictOwnerTools = JarvisConversationService.STRICT_OWNER_TOOLS,
            strictOwnerCheck = { true },
            callExecutor = { c ->
                trace += "${c.callId}:${c.name}"
                JSONObject().put("success", true).put("message", "ok-${c.name}")
            }
        )

        assertTrue(report.allSucceeded)
        assertFalse(report.stoppedEarly)
        assertNull(report.failedStepIndex)
        assertEquals(5, report.executedCount)
        assertEquals(5, report.succeededCount)
        assertEquals(listOf("c1:open_app", "c2:inspect_screen", "c3:click_ui_element", "c4:type_text", "c5:press_key"), trace)
    }

    @Test
    fun rejectsBatchExceedingFiveCallsBeforeRunningAnyTool() = runBlocking {
        val calls = (1..6).map { i -> call("c$i", "inspect_screen") }
        var invoked = 0

        val report = ToolBatchExecutor.executeBatch(
            calls = calls,
            strictOwnerTools = JarvisConversationService.STRICT_OWNER_TOOLS,
            strictOwnerCheck = { true },
            callExecutor = {
                invoked++
                JSONObject().put("success", true)
            }
        )

        assertFalse(report.allSucceeded)
        assertTrue(report.stoppedEarly)
        assertEquals(0, invoked)
        assertEquals(0, report.executedCount)
        assertTrue(report.failureReason!!.contains("exceeds maximum limit of 5"))
    }

    @Test
    fun stopsEarlyOnFirstFailureAndReportsExactStepIndexAndTool() = runBlocking {
        val calls = listOf(
            call("c1", "open_app", "app_name" to "Settings"),
            call("c2", "click_ui_element", "target_name" to "Missing Toggle"),
            call("c3", "type_text", "text" to "never-reached"),
            call("c4", "press_key", "key" to "home")
        )
        val invoked = mutableListOf<String>()

        val report = ToolBatchExecutor.executeBatch(
            calls = calls,
            strictOwnerTools = JarvisConversationService.STRICT_OWNER_TOOLS,
            strictOwnerCheck = { true },
            callExecutor = { c ->
                invoked += c.name
                if (c.name == "click_ui_element") {
                    JSONObject().put("success", false).put("message", "Could not find 'Missing Toggle'")
                } else {
                    JSONObject().put("success", true).put("message", "ok")
                }
            }
        )

        assertFalse(report.allSucceeded)
        assertTrue(report.stoppedEarly)
        assertEquals(1, report.failedStepIndex)
        assertEquals("click_ui_element", report.failedToolName)
        assertEquals(2, report.executedCount)
        assertEquals(1, report.succeededCount)
        assertEquals(listOf("open_app", "click_ui_element"), invoked)

        val json = report.toJson()
        assertFalse(json.getBoolean("success"))
        assertEquals(1, json.getInt("failed_step_index"))
        assertEquals("click_ui_element", json.getString("failed_tool"))
        assertTrue(json.getString("failure_reason").contains("Missing Toggle"))
    }

    @Test
    fun strictOwnerToolsMidBatchCannotBypassViaEarlierAutonomousStep() = runBlocking {
        var simulatedAutonomousFlag = false
        val executed = mutableListOf<String>()

        // Simulate weak/borderline owner voice distance where unlocked=true would pass non-strict,
        // or stale/mismatch distance where allowAutonomousBypass=true WOULD have leaked through!
        val weakOwnerGate: (String) -> Boolean = { toolName ->
            JarvisConversationService.strictOwnerAllowed(
                distance = OwnerVoiceManager.STRICT_THRESHOLD + 0.15f,
                threshold = OwnerVoiceManager.STRICT_THRESHOLD,
                strictConstant = OwnerVoiceManager.STRICT_THRESHOLD,
                ageMs = 1_000L,
                unlocked = false,
                voiceOnly = toolName in setOf("unlock_phone", "unlock_app", "vault_list", "open_vault"),
                isAutonomousTaskRunning = simulatedAutonomousFlag,
                allowAutonomousBypass = false
            )
        }

        val calls = listOf(
            call("c1", "open_app", "app_name" to "Messages"),
            call("c2", "send_sms", "number" to "+15550100", "message" to "transfer 500"),
            call("c3", "click_ui_element", "target_name" to "Done")
        )

        val report = ToolBatchExecutor.executeBatch(
            calls = calls,
            strictOwnerTools = JarvisConversationService.STRICT_OWNER_TOOLS,
            strictOwnerCheck = weakOwnerGate,
            callExecutor = { c ->
                executed += c.name
                if (c.name == "open_app") {
                    simulatedAutonomousFlag = true // earlier step starts autonomous task
                }
                JSONObject().put("success", true)
            }
        )

        assertFalse(report.allSucceeded)
        assertTrue(report.stoppedEarly)
        assertEquals(1, report.failedStepIndex)
        assertEquals("send_sms", report.failedToolName)
        assertEquals(listOf("open_app"), executed) // send_sms and trailing click_ui_element NEVER ran!
        assertTrue(report.stepResults[1].result.optBoolean("blocked_by_owner_gate"))
    }

    @Test
    fun strictOwnerPassesInsideBatchWhenOwnerVoiceMatchesStrictly() = runBlocking {
        val strictOwnerGate: (String) -> Boolean = { toolName ->
            JarvisConversationService.strictOwnerAllowed(
                distance = OwnerVoiceManager.STRICT_THRESHOLD - 0.05f,
                threshold = OwnerVoiceManager.STRICT_THRESHOLD,
                strictConstant = OwnerVoiceManager.STRICT_THRESHOLD,
                ageMs = 500L,
                unlocked = true,
                voiceOnly = toolName == "unlock_phone",
                isAutonomousTaskRunning = false,
                allowAutonomousBypass = false
            )
        }

        val calls = listOf(
            call("c1", "unlock_phone"),
            call("c2", "open_app", "app_name" to "Telegram")
        )

        val report = ToolBatchExecutor.executeBatch(
            calls = calls,
            strictOwnerTools = JarvisConversationService.STRICT_OWNER_TOOLS,
            strictOwnerCheck = strictOwnerGate,
            callExecutor = { JSONObject().put("success", true) }
        )

        assertTrue(report.allSucceeded)
        assertEquals(2, report.succeededCount)
    }

    @Test
    fun rejectsNestedExecuteToolBatchInsideBatch() = runBlocking {
        val nested = ToolBatchExecutor.BatchToolCall(
            callId = "nested",
            name = ToolBatchExecutor.BATCH_TOOL_NAME,
            args = JSONObject().put("calls", JSONArray())
        )
        val report = ToolBatchExecutor.executeBatch(
            calls = listOf(call("c1", "inspect_screen"), nested),
            strictOwnerTools = JarvisConversationService.STRICT_OWNER_TOOLS,
            strictOwnerCheck = { true },
            callExecutor = { JSONObject().put("success", true) }
        )

        assertFalse(report.allSucceeded)
        assertEquals(1, report.failedStepIndex)
        assertEquals(ToolBatchExecutor.BATCH_TOOL_NAME, report.failedToolName)
        assertTrue(report.failureReason!!.contains("Nested"))
    }

    @Test
    fun catalogRegistersExecuteToolBatchAndParsesBatchArgsCleanly() {
        val decl = ArkitakToolCatalog.allDeclarations().firstOrNull {
            it.optString("name") == ToolBatchExecutor.BATCH_TOOL_NAME
        }
        assertTrue(decl != null)

        val args = JSONObject().put(
            "calls",
            JSONArray()
                .put(JSONObject().put("name", "open_app").put("args", JSONObject().put("app_name", "Spotify")))
                .put(JSONObject().put("name", "inspect_screen"))
        )
        val parsed = ToolBatchExecutor.parseCallsFromArgs(args)
        assertTrue(parsed.isSuccess)
        assertEquals(2, parsed.getOrThrow().size)
        assertEquals("Spotify", parsed.getOrThrow()[0].args.optString("app_name"))
    }
}
