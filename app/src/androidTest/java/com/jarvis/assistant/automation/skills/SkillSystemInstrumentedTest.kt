package com.jarvis.assistant.automation.skills

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.jarvis.assistant.automation.agent.AgentTaskEngine
import com.jarvis.assistant.vision.TaskActionResult
import com.jarvis.assistant.vision.VisualTaskOrchestrator
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class SkillSystemInstrumentedTest {

    private lateinit var context: Context
    private lateinit var store: AutomationSkillStore

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        AgentTaskEngine.resetForSession()
        SkillSessionTracker.clear()
        File(context.filesDir, AutomationSkillStore.FILE_NAME).delete()
        store = AutomationSkillStore.forContext(context)
    }

    @After
    fun tearDown() {
        AgentTaskEngine.resetForSession()
        SkillSessionTracker.clear()
        File(context.filesDir, AutomationSkillStore.FILE_NAME).delete()
    }

    @Test
    fun completedMultiStepTaskSavesSkillThenReplaysBeforeExplorationAndFallsBackWhenUiMutates() = runBlocking {
        // 1. Complete a multi-step exploration task and verify procedural skill auto-persists on disk
        val goal = "Open Spotify and search midnight jazz"
        val pkg = "com.spotify.music"
        SkillSessionTracker.startSession(goal, pkg)
        SkillSessionTracker.recordToolAction("open_app", JSONObject().put("app_name", "Spotify"), pkg, succeeded = true)
        SkillSessionTracker.recordToolAction("click_ui_element", JSONObject().put("target_name", "Search"), pkg, succeeded = true)
        SkillSessionTracker.recordToolAction(
            "type_text",
            JSONObject().put("target_input_name", "Search").put("text", "midnight jazz").put("submit", true),
            pkg,
            succeeded = true
        )

        val savedOutcome = SkillSessionTracker.saveIfNonTrivial(store)
        assertTrue(savedOutcome is AutomationSkillStore.SaveSkillOutcome.Saved)
        val savedFile = File(context.filesDir, AutomationSkillStore.FILE_NAME)
        assertTrue(savedFile.exists())

        // 2. Second matching request routes through saved-skill replay FIRST instead of exploration
        val orchestrator = VisualTaskOrchestrator(appContextProvider = { context })
        val replayedSequence = mutableListOf<String>()
        var explorationInvoked = false

        val replayExecutor = object : SkillActionExecutor {
            override suspend fun execute(action: SkillAction, taskGoal: String): TaskActionResult {
                replayedSequence += action.verb.name
                return TaskActionResult(true, "Replayed ${action.verb.name}", verified = true)
            }
        }

        val secondOutcome = orchestrator.tryExecuteMatchingSkill(
            goal = "Launch Spotify and find midnight jazz",
            targetPackage = pkg,
            storeOverride = store,
            executorOverride = replayExecutor
        )
        if (secondOutcome !is SkillReplayRunner.ReplayOutcome.ReplayedSuccessfully) {
            explorationInvoked = true
        }
        assertFalse(explorationInvoked)
        assertTrue(secondOutcome is SkillReplayRunner.ReplayOutcome.ReplayedSuccessfully)
        assertEquals(listOf("OPEN_APP", "CLICK", "TYPE"), replayedSequence)
        val updatedSkill = store.getById((savedOutcome as AutomationSkillStore.SaveSkillOutcome.Saved).skill.id)
        assertNotNull(updatedSkill)
        assertEquals(2, updatedSkill!!.successCount)

        // 3. UI changes on device: step 2 "Search" control is missing -> replay marks stale & signals fallback
        val mutatedUiExecutor = object : SkillActionExecutor {
            override suspend fun execute(action: SkillAction, taskGoal: String): TaskActionResult {
                return if (action.verb == SkillActionVerb.OPEN_APP) {
                    TaskActionResult(true, "Opened Spotify", verified = true)
                } else {
                    TaskActionResult(false, "Could not find element 'Search' on current screen.", verified = false)
                }
            }
        }
        val thirdOutcome = orchestrator.tryExecuteMatchingSkill(
            goal = "Open Spotify and search midnight jazz",
            targetPackage = pkg,
            storeOverride = store,
            executorOverride = mutatedUiExecutor
        )
        assertTrue(thirdOutcome is SkillReplayRunner.ReplayOutcome.FallbackRequired)
        val fb = thirdOutcome as SkillReplayRunner.ReplayOutcome.FallbackRequired
        assertEquals(1, fb.failedStepIndex)
        assertTrue(fb.updatedSkill!!.stale)
        assertTrue(fb.updatedSkill!!.confidence < updatedSkill.confidence)

        // 4. Subsequent request skips stale skill cleanly so full exploration owns recovery
        val fourthOutcome = orchestrator.tryExecuteMatchingSkill(
            goal = "Open Spotify and search midnight jazz",
            targetPackage = pkg,
            storeOverride = store,
            executorOverride = replayExecutor
        )
        assertTrue(fourthOutcome is SkillReplayRunner.ReplayOutcome.NoMatchingSkill)
    }
}
