package com.jarvis.assistant.automation.agent

import com.jarvis.assistant.audio.OwnerVoiceManager
import com.jarvis.assistant.automation.accessibility.LockStateTaskPolicy
import com.jarvis.assistant.automation.tools.ArkitakToolCatalog
import com.jarvis.assistant.background.JarvisConversationService
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SubTaskPlanOrchestratorTest {

    @Before
    fun setUp() {
        AgentTaskEngine.resetForSession()
    }

    @After
    fun tearDown() {
        AgentTaskEngine.resetForSession()
    }

    @Test
    fun parsesExplicitSubTasksAndValidatesLimitsAndRecursion() {
        val explicit = JSONArray()
            .put(
                JSONObject()
                    .put("goal", "Set brightness to 40%")
                    .put("tool_name", "set_brightness")
                    .put("args", JSONObject().put("action", "set").put("percentage", 40))
            )
            .put(
                JSONObject()
                    .put("goal", "Send SMS to Dad")
                    .put("tool_name", "send_sms")
                    .put("args", JSONObject().put("to", "Dad").put("message", "On my way"))
            )
            .put(
                JSONObject()
                    .put("goal", "Turn on Do Not Disturb")
                    .put("tool_name", "do_not_disturb")
                    .put("args", JSONObject().put("state", "on"))
            )

        val parsed = SubTaskPlanParser.parseSubTasks(
            goal = "Dim screen, message Dad, turn on DND",
            explicitSubTasksJson = explicit,
            sensitiveToolNames = JarvisConversationService.STRICT_OWNER_TOOLS
        )
        assertTrue(parsed.isSuccess)
        val tasks = parsed.getOrThrow()
        assertEquals(3, tasks.size)
        assertFalse(tasks[0].requiresSensitiveAuth)
        assertTrue(tasks[1].requiresSensitiveAuth)
        assertFalse(tasks[2].requiresSensitiveAuth)
        assertEquals(40, tasks[0].toolArgs.getInt("percentage"))

        // Reject > MAX_SUBTASKS
        val tooMany = JSONArray()
        repeat(SubTaskPlanParser.MAX_SUBTASKS + 1) { idx ->
            tooMany.put(JSONObject().put("goal", "Check item $idx"))
        }
        assertTrue(SubTaskPlanParser.parseSubTasks("overflow", tooMany).isFailure)

        // Reject recursive plan_and_execute inside sub-task
        val recursive = JSONArray().put(
            JSONObject().put("goal", "Nest plan").put("tool_name", SubTaskPlanParser.PLAN_AND_EXECUTE_TOOL)
        )
        assertTrue(SubTaskPlanParser.parseSubTasks("recursive", recursive).isFailure)

        // Reject empty goal without explicit tasks
        assertTrue(SubTaskPlanParser.parseSubTasks("   ", null).isFailure)
    }

    @Test
    fun decomposesCompoundNaturalLanguageAndMultiSocialGoalsWithoutSplittingNounPhrases() {
        val multiSocial = SubTaskPlanParser.parseSubTasks(
            "Check unread messages on WhatsApp, Messenger and Instagram"
        ).getOrThrow()
        assertEquals(3, multiSocial.size)
        assertEquals("read_unread_messages", multiSocial[0].toolName)
        assertEquals("whatsapp", multiSocial[0].toolArgs.optString("app"))
        assertEquals("messenger", multiSocial[1].toolArgs.optString("app"))
        assertEquals("instagram", multiSocial[2].toolArgs.optString("app"))

        val sequential = SubTaskPlanParser.parseSubTasks(
            "Set brightness to 35% and then send sms to Mom and turn on Do Not Disturb"
        ).getOrThrow()
        assertEquals(3, sequential.size)
        assertEquals("set_brightness", sequential[0].toolName)
        assertEquals("send_sms", sequential[1].toolName)
        assertTrue(sequential[1].requiresSensitiveAuth)
        assertEquals("do_not_disturb", sequential[2].toolName)

        // Single noun phrase with "and" must stay intact
        val singleMovie = SubTaskPlanParser.splitGoalIntoClauses("Search Tom and Jerry on YouTube")
        assertEquals(1, singleMovie.size)
    }

    @Test
    fun buildsCombinedSummaryAndRemoteTaskOutcomeCleanly() {
        val outcomes = listOf(
            SubTaskOutcome(0, "s1", "Set brightness to 50%", "set_brightness", true, false, "Brightness set to 50%"),
            SubTaskOutcome(1, "s2", "Send SMS to Alice", "send_sms", false, true, "Blocked", error = "Owner voice match required"),
            SubTaskOutcome(2, "s3", "Enable DND", "do_not_disturb", true, false, "DND turned on")
        )
        val combined = SubTaskPlanParser.buildFinalSummary("Evening routine", outcomes)
        assertTrue(combined.contains("Completed 2 of 3 sub-tasks"))
        assertTrue(combined.contains("1 blocked by owner authorization"))
        assertTrue(combined.contains("BLOCKED - Owner voice match required"))

        val delegated = DelegatedPlanOutcome(
            parentGoal = "Evening routine",
            channel = "telegram",
            failurePolicy = SubTaskPlanOrchestrator.FAILURE_POLICY_CONTINUE_AND_REPORT,
            totalSubTasks = 3,
            succeededCount = 2,
            failedCount = 0,
            blockedCount = 1,
            outcomes = outcomes,
            finalSummary = combined
        )
        assertFalse(delegated.allSucceeded)
        assertTrue(delegated.partialSuccess)

        val remote = delegated.toRemoteTaskOutcome()
        assertFalse(remote.success)
        assertEquals(3, remote.steps)
        assertTrue(remote.whatChanged.contains("Brightness set to 50%"))
        assertTrue(remote.whatChanged.contains("DND turned on"))
        assertTrue(remote.errors.contains("Step 2 (send_sms) Blocked"))
    }

    @Test
    fun threeStepPlanBlocksSensitiveStep2WithoutOwnerMatchWhileRunningSteps1And3() = runBlocking {
        var simulatedAutonomousFlag = false
        val executedTools = mutableListOf<String>()
        val observedEngineGoals = mutableListOf<String>()

        // No matching owner voice is available (distance worse than threshold, stale timestamp, unlocked=true)
        // AND an earlier task even flipped isAutonomousTaskRunning=true — non-bypassable gate MUST STILL block step 2.
        val noOwnerVoiceGate: (String) -> Boolean = { toolName ->
            JarvisConversationService.strictOwnerAllowed(
                distance = OwnerVoiceManager.STRICT_THRESHOLD + 0.25f,
                threshold = OwnerVoiceManager.STRICT_THRESHOLD,
                strictConstant = OwnerVoiceManager.STRICT_THRESHOLD,
                ageMs = 45_000L,
                unlocked = true,
                voiceOnly = toolName in setOf("unlock_phone", "unlock_app", "vault_list", "open_vault"),
                isAutonomousTaskRunning = simulatedAutonomousFlag,
                allowAutonomousBypass = false
            )
        }

        val explicit = JSONArray()
            .put(JSONObject().put("goal", "Set brightness to 30%").put("tool_name", "set_brightness"))
            .put(JSONObject().put("goal", "Send SMS to Alex").put("tool_name", "send_sms"))
            .put(JSONObject().put("goal", "Enable Do Not Disturb").put("tool_name", "do_not_disturb"))

        val outcome = SubTaskPlanOrchestrator.execute(
            goal = "Dim screen, send SMS to Alex, turn on DND",
            explicitSubTasks = explicit,
            channel = "voice",
            strictOwnerTools = JarvisConversationService.STRICT_OWNER_TOOLS,
            strictOwnerCheck = noOwnerVoiceGate,
            subTaskExecutor = { subTask ->
                AgentTaskEngine.current()?.let { observedEngineGoals += it.originalGoal }
                if (subTask.stepToolOrGoal() == "set_brightness") {
                    simulatedAutonomousFlag = true
                }
                executedTools += subTask.toolName
                JSONObject().put("success", true).put("message", "Executed ${subTask.toolName}")
            }
        )

        // Steps 1 and 3 executed; sensitive step 2 NEVER executed and NEVER bypassed strictOwnerAllowed
        assertEquals(listOf("set_brightness", "do_not_disturb"), executedTools)
        assertEquals(listOf("Set brightness to 30%", "Enable Do Not Disturb"), observedEngineGoals)

        assertEquals(3, outcome.totalSubTasks)
        assertEquals(2, outcome.succeededCount)
        assertEquals(0, outcome.failedCount)
        assertEquals(1, outcome.blockedCount)
        assertFalse(outcome.allSucceeded)
        assertTrue(outcome.partialSuccess)

        assertTrue(outcome.outcomes[0].success)
        assertFalse(outcome.outcomes[1].success)
        assertTrue(outcome.outcomes[1].blockedByOwnerGate)
        assertEquals("send_sms", outcome.outcomes[1].toolName)
        assertTrue(outcome.outcomes[2].success)

        // Verify final AgentTaskEngine state finished cleanly on step 3
        assertEquals(AgentTaskEngine.State.COMPLETED.name, AgentTaskEngine.taskState.value?.currentStatus)

        val json = outcome.toJson()
        assertFalse(json.getBoolean("success"))
        assertTrue(json.getBoolean("partial_success"))
        assertTrue(json.getBoolean("suppress_intermediate_announcements"))
        assertEquals(SubTaskPlanOrchestrator.FAILURE_POLICY_CONTINUE_AND_REPORT, json.getString("failure_policy"))
    }

    @Test
    fun catalogRegistersPlanAndExecuteInAutonomousCoreAndLockPolicyIncludesIt() {
        val decl = ArkitakToolCatalog.allDeclarations().firstOrNull {
            it.optString("name") == SubTaskPlanParser.PLAN_AND_EXECUTE_TOOL
        }
        assertTrue(decl != null)
        assertEquals(
            "autonomous_core",
            ArkitakToolCatalog.inferCategory(SubTaskPlanParser.PLAN_AND_EXECUTE_TOOL, decl!!.optString("description"))
        )
        assertFalse(LockStateTaskPolicy.requiresUnlockedPhone(SubTaskPlanParser.PLAN_AND_EXECUTE_TOOL))
    }

    private fun PlannedSubTask.stepToolOrGoal(): String = toolName.ifBlank { goal }
}
