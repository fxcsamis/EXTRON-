package com.jarvis.assistant.automation.skills

import com.jarvis.assistant.automation.agent.AgentTaskEngine
import com.jarvis.assistant.vision.TaskActionResult
import com.jarvis.assistant.vision.VisualTaskOrchestrator
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SkillSystemTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var store: AutomationSkillStore

    private fun twoClickActions(labelA: String = "Search", labelB: String = "Play") = listOf(
        SkillAction(verb = SkillActionVerb.CLICK, targetName = labelA),
        SkillAction(verb = SkillActionVerb.TYPE, targetName = "Search", text = labelB, submit = true)
    )

    @Before
    fun setUp() {
        AgentTaskEngine.resetForSession()
        SkillSessionTracker.clear()
        store = AutomationSkillStore(File(tempFolder.root, "automation_skills.json"))
    }

    @Test
    fun tableDrivenSkillMatchingCases() {
        val spotifySearchSkill = AutomationSkill(
            id = "spotify-lofi",
            targetPackage = "com.spotify.music",
            goalDescription = "Open Spotify and search lofi beats playlist",
            actions = twoClickActions("Search", "lofi beats"),
            successCount = 4,
            failureCount = 0,
            confidence = AutomationSkill.computeConfidence(4, 0),
            stale = false
        )
        val youtubeVideoSkill = AutomationSkill(
            id = "youtube-news",
            targetPackage = "com.google.android.youtube",
            goalDescription = "Open YouTube and search tech news highlights",
            actions = twoClickActions("Search", "tech news"),
            successCount = 2,
            failureCount = 0,
            confidence = AutomationSkill.computeConfidence(2, 0),
            stale = false
        )
        val staleInstagramSkill = AutomationSkill(
            id = "insta-stale",
            targetPackage = "com.instagram.android",
            goalDescription = "Open Instagram liked posts",
            actions = twoClickActions("Profile", "Likes"),
            successCount = 2,
            failureCount = 2,
            confidence = 0.50f,
            stale = true
        )
        val lowConfWhatsappSkill = AutomationSkill(
            id = "wa-low",
            targetPackage = "com.whatsapp",
            goalDescription = "Open WhatsApp archived chats",
            actions = twoClickActions("Archived"),
            successCount = 0,
            failureCount = 4,
            confidence = AutomationSkill.computeConfidence(0, 4), // 1/6 = 0.167 < 0.35
            stale = false
        )
        val higherConfidenceTie = AutomationSkill(
            id = "spotify-liked-high",
            targetPackage = "com.spotify.music",
            goalDescription = "Play liked songs on Spotify",
            actions = twoClickActions("Your Library", "Liked Songs"),
            successCount = 6,
            failureCount = 0,
            confidence = AutomationSkill.computeConfidence(6, 0),
            stale = false
        )
        val lowerConfidenceTie = AutomationSkill(
            id = "spotify-liked-low",
            targetPackage = "com.spotify.music",
            goalDescription = "Play liked songs in Spotify",
            actions = twoClickActions("Old Library", "Liked Songs"),
            successCount = 1,
            failureCount = 1,
            confidence = AutomationSkill.computeConfidence(1, 1),
            stale = false
        )

        val catalog = listOf(
            spotifySearchSkill,
            youtubeVideoSkill,
            staleInstagramSkill,
            lowConfWhatsappSkill,
            lowerConfidenceTie,
            higherConfidenceTie
        )

        data class Case(
            val label: String,
            val query: String,
            val pkg: String?,
            val expectedSkillId: String?
        )

        val cases = listOf(
            Case("1. Exact match with full package", "Open Spotify and search lofi beats playlist", "com.spotify.music", "spotify-lofi"),
            Case("2. Word order + stopwords variation", "Please search for my lofi beats playlist on the Spotify app", "com.spotify.music", "spotify-lofi"),
            Case("3. Synonym variation (launch/find)", "Launch Spotify and find lofi beats playlist", "com.spotify.music", "spotify-lofi"),
            Case("4. Short alias package matches full package", "Search lofi beats playlist on Spotify", "spotify", "spotify-lofi"),
            Case("5. Near match omitting one qualifier", "Open Spotify search lofi playlist", "com.spotify.music", "spotify-lofi"),
            Case("6. Below-threshold unrelated action in same package", "Change audio equalizer bass settings on Spotify", "com.spotify.music", null),
            Case("7. Partial token overlap below 0.55 threshold", "Open Spotify offline podcasts queue downloads", "com.spotify.music", null),
            Case("8. Cross-package mismatch blocked cleanly", "Open Spotify and search lofi beats playlist", "com.whatsapp", null),
            Case("9. Stale skill excluded even on exact text", "Open Instagram liked posts", "com.instagram.android", null),
            Case("10. Low-confidence skill excluded (< 0.35)", "Open WhatsApp archived chats", "com.whatsapp", null),
            Case("11. Multi-candidate tie breaks by higher confidence", "Play liked songs on Spotify", "com.spotify.music", "spotify-liked-high"),
            Case("12. Blank query never matches", "   ", "com.spotify.music", null),
            Case("13. Unspecified package still resolves unique match", "Search tech news highlights on YouTube", null, "youtube-news")
        )

        cases.forEach { tc ->
            val match = SkillMatcher.findBestMatch(tc.query, tc.pkg, catalog)
            assertEquals("Failed case [${tc.label}]", tc.expectedSkillId, match?.skill?.id)
        }
    }

    @Test
    fun confidenceUpdateStalenessAndRelearningLifecycle() {
        val save = store.saveOrUpdateSkill(
            targetPackage = "com.spotify.music",
            goalDescription = "Search chill mix on Spotify",
            actions = twoClickActions("Search", "chill mix")
        )
        assertTrue(save is AutomationSkillStore.SaveSkillOutcome.Saved)
        val initial = (save as AutomationSkillStore.SaveSkillOutcome.Saved).skill
        assertEquals(1, initial.successCount)
        assertEquals(0, initial.failureCount)
        assertEquals(2f / 3f, initial.confidence, 0.001f)
        assertFalse(initial.stale)

        // Replay success boosts confidence
        val boosted = store.recordSuccess(initial.id)!!
        assertEquals(2, boosted.successCount)
        assertEquals(3f / 4f, boosted.confidence, 0.001f)

        // Single generic failure decrements confidence without immediately dropping below threshold
        val afterFirstFail = store.recordFailure(initial.id, uiChanged = false)!!
        assertEquals(1, afterFirstFail.failureCount)
        assertEquals(3f / 5f, afterFirstFail.confidence, 0.001f)
        assertFalse(afterFirstFail.stale)

        // Second consecutive failure marks skill stale
        val afterSecondFail = store.recordFailure(initial.id, uiChanged = false)!!
        assertTrue(afterSecondFail.stale)
        assertNull(store.findBestMatch("Search chill mix on Spotify", "com.spotify.music"))

        // Re-learning after fallback recovery revives the skill with updated actions
        val updatedActions = twoClickActions("Browse Search", "chill mix")
        val revived = store.saveOrUpdateSkill(
            targetPackage = "com.spotify.music",
            goalDescription = "Search chill mix on Spotify",
            actions = updatedActions
        )
        assertTrue(revived is AutomationSkillStore.SaveSkillOutcome.Updated)
        val activeAgain = store.findBestMatch("Search chill mix on Spotify", "com.spotify.music")
        assertNotNull(activeAgain)
        assertFalse(activeAgain!!.skill.stale)
        assertEquals("Browse Search", activeAgain.skill.actions.first().targetName)
    }

    @Test
    fun secretScannerBlocksStoringSkillsWithPasswordsOrTokens() {
        val secretOutcome = store.saveOrUpdateSkill(
            targetPackage = "com.example.app",
            goalDescription = "Sign into developer portal",
            actions = listOf(
                SkillAction(verb = SkillActionVerb.CLICK, targetName = "Token Field"),
                SkillAction(verb = SkillActionVerb.TYPE, targetName = "API Key", text = "AIzaSyDummyKeyValueForUnitTest1234567890")
            )
        )
        assertTrue(secretOutcome is AutomationSkillStore.SaveSkillOutcome.RejectedSecret)
        assertTrue(store.listSkills().isEmpty())

        val goalSecretOutcome = store.saveOrUpdateSkill(
            targetPackage = "com.example.app",
            goalDescription = "Enter my password is superSecret99 on login screen",
            actions = twoClickActions("Login", "submit")
        )
        assertTrue(goalSecretOutcome is AutomationSkillStore.SaveSkillOutcome.RejectedSecret)
        assertTrue(store.listSkills().isEmpty())
    }

    @Test
    fun trivialSingleActionNotSavedAndSessionTrackerSavesMultiStepCompletion() {
        val singleStep = store.saveOrUpdateSkill(
            targetPackage = "com.whatsapp",
            goalDescription = "Open WhatsApp",
            actions = listOf(SkillAction(verb = SkillActionVerb.OPEN_APP, appName = "WhatsApp"))
        )
        assertTrue(singleStep is AutomationSkillStore.SaveSkillOutcome.IgnoredTrivial)

        SkillSessionTracker.startSession("Open Spotify and search jazz", "com.spotify.music")
        SkillSessionTracker.recordToolAction("open_app", JSONObject().put("app_name", "Spotify"), "com.spotify.music", true)
        SkillSessionTracker.recordToolAction("click_ui_element", JSONObject().put("target_name", "Search"), "com.spotify.music", true)
        SkillSessionTracker.recordToolAction("type_text", JSONObject().put("text", "jazz").put("target_input_name", "Search"), "com.spotify.music", true)

        val persisted = SkillSessionTracker.saveIfNonTrivial(store)
        assertTrue(persisted is AutomationSkillStore.SaveSkillOutcome.Saved)
        val saved = (persisted as AutomationSkillStore.SaveSkillOutcome.Saved).skill
        assertEquals("com.spotify.music", saved.targetPackage)
        assertEquals(3, saved.actions.size)
        assertEquals(SkillActionVerb.OPEN_APP, saved.actions[0].verb)
        assertEquals(SkillActionVerb.CLICK, saved.actions[1].verb)
        assertEquals(SkillActionVerb.TYPE, saved.actions[2].verb)
    }

    @Test
    fun replayRunnerSucceedsThenMarksStaleOnMissingUiElement() = runBlocking {
        store.saveOrUpdateSkill(
            targetPackage = "com.example.notes",
            goalDescription = "Create quick shopping note",
            actions = listOf(
                SkillAction(verb = SkillActionVerb.CLICK, targetName = "New Note"),
                SkillAction(verb = SkillActionVerb.TYPE, targetName = "Title", text = "Groceries", submit = true)
            )
        )

        val orchestrator = VisualTaskOrchestrator()
        val executedVerbs = mutableListOf<SkillActionVerb>()

        val okExecutor = object : SkillActionExecutor {
            override suspend fun execute(action: SkillAction, taskGoal: String): TaskActionResult {
                executedVerbs += action.verb
                return TaskActionResult(true, "Executed ${action.verb}", "Screen ok", verified = true)
            }
        }

        val okOutcome = orchestrator.tryExecuteMatchingSkill(
            goal = "Create quick shopping note",
            targetPackage = "com.example.notes",
            storeOverride = store,
            executorOverride = okExecutor
        )
        assertTrue(okOutcome is SkillReplayRunner.ReplayOutcome.ReplayedSuccessfully)
        assertEquals(listOf(SkillActionVerb.CLICK, SkillActionVerb.TYPE), executedVerbs)

        // Now simulate UI change: step 2 input field disappeared
        val missingElementExecutor = object : SkillActionExecutor {
            override suspend fun execute(action: SkillAction, taskGoal: String): TaskActionResult {
                return if (action.verb == SkillActionVerb.CLICK) {
                    TaskActionResult(true, "Clicked New Note", verified = true)
                } else {
                    TaskActionResult(false, "Could not find element 'Title' on current screen.", verified = false)
                }
            }
        }

        val fallback = orchestrator.tryExecuteMatchingSkill(
            goal = "Create quick shopping note",
            targetPackage = "com.example.notes",
            storeOverride = store,
            executorOverride = missingElementExecutor
        )
        assertTrue(fallback is SkillReplayRunner.ReplayOutcome.FallbackRequired)
        val fb = fallback as SkillReplayRunner.ReplayOutcome.FallbackRequired
        assertEquals(1, fb.failedStepIndex)
        assertNotNull(fb.updatedSkill)
        assertTrue(fb.updatedSkill!!.stale)
        assertTrue(fb.updatedSkill!!.confidence < 0.67f)

        // Next matching attempt skips the stale skill and signals normal exploration
        val afterStale = orchestrator.tryExecuteMatchingSkill(
            goal = "Create quick shopping note",
            targetPackage = "com.example.notes",
            storeOverride = store,
            executorOverride = okExecutor
        )
        assertTrue(afterStale is SkillReplayRunner.ReplayOutcome.NoMatchingSkill)
    }
}
