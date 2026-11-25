package com.jarvis.assistant.automation.agent

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.jarvis.assistant.audio.OwnerVoiceManager
import com.jarvis.assistant.automation.scheduler.CronJobTools
import com.jarvis.assistant.automation.tools.ArkitakToolCatalog
import com.jarvis.assistant.background.JarvisConversationService
import com.jarvis.assistant.util.DeviceTools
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

@RunWith(AndroidJUnit4::class)
class SubTaskPlanInstrumentedTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        AgentTaskEngine.resetForSession()
    }

    @After
    fun tearDown() {
        AgentTaskEngine.resetForSession()
    }

    @Test
    fun threeStepPlanBlocksSensitiveStepWithoutOwnerVoiceWhileExecutingSteps1And3OnDevice() = runBlocking {
        // Confirm real declaration is compiled into APK catalog
        val decl = ArkitakToolCatalog.allDeclarations().firstOrNull {
            it.optString("name") == SubTaskPlanParser.PLAN_AND_EXECUTE_TOOL
        }
        assertNotNull(decl)

        val engineTrace = mutableListOf<Pair<String, String>>()
        val executedTools = mutableListOf<String>()

        // No owner voice match available: reject strict-owner tools without autonomous bypass
        val strictGate: (String) -> Boolean = { toolName ->
            JarvisConversationService.strictOwnerAllowed(
                distance = OwnerVoiceManager.STRICT_THRESHOLD + 0.30f,
                threshold = OwnerVoiceManager.STRICT_THRESHOLD,
                strictConstant = OwnerVoiceManager.STRICT_THRESHOLD,
                ageMs = 60_000L,
                unlocked = true,
                voiceOnly = toolName in setOf("unlock_phone", "unlock_app", "vault_list", "open_vault"),
                isAutonomousTaskRunning = true,
                allowAutonomousBypass = false
            )
        }

        val subtasks = JSONArray()
            .put(
                JSONObject()
                    .put("goal", "Inspect live device status")
                    .put("tool_name", "device_status")
            )
            .put(
                JSONObject()
                    .put("goal", "Send urgent SMS to Boss")
                    .put("tool_name", "send_sms")
                    .put("args", JSONObject().put("to", "Boss").put("message", "Test").put("confirmed", true))
            )
            .put(
                JSONObject()
                    .put("goal", "List scheduled background tasks")
                    .put("tool_name", "list_scheduled_tasks")
            )

        val outcome = SubTaskPlanOrchestrator.execute(
            goal = "Check device status, send SMS to Boss, and check scheduled tasks",
            explicitSubTasks = subtasks,
            channel = "telegram",
            strictOwnerTools = JarvisConversationService.STRICT_OWNER_TOOLS,
            strictOwnerCheck = strictGate,
            subTaskExecutor = { subTask ->
                val currentCtx = AgentTaskEngine.current()
                assertNotNull(currentCtx)
                engineTrace += subTask.id to currentCtx!!.originalGoal
                executedTools += subTask.toolName
                when (subTask.toolName) {
                    in CronJobTools.TOOL_NAMES -> CronJobTools.handle(subTask.toolName, context, subTask.toolArgs)
                    else -> DeviceTools.handle(subTask.toolName, context, subTask.toolArgs)
                }
            }
        )

        // Step 1 and Step 3 executed through real DeviceTools/CronJobTools + AgentTaskEngine; Step 2 blocked
        assertEquals(listOf("device_status", "list_scheduled_tasks"), executedTools)
        assertEquals(
            listOf(
                "subtask_1" to "Inspect live device status",
                "subtask_3" to "List scheduled background tasks"
            ),
            engineTrace
        )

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

        // AgentTaskEngine recovered cleanly from Step 2 State.BLOCKED to execute and complete Step 3
        assertEquals(AgentTaskEngine.State.COMPLETED.name, AgentTaskEngine.taskState.value?.currentStatus)

        // Verify combined RemoteTaskOutcome conversion for Telegram reporting
        val remote = outcome.toRemoteTaskOutcome()
        assertFalse(remote.success)
        assertEquals(3, remote.steps)
        assertTrue(remote.errors.contains("send_sms"))
        assertTrue(remote.errors.contains("Blocked"))
        assertTrue(remote.rawText.contains("Completed 2 of 3 sub-tasks"))
    }
}
