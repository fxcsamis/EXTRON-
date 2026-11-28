package com.jarvis.assistant.lifemonitor

import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FocusBlockerAndBaselineTest {

    private lateinit var context: Context

    @Before
    fun setUp() = runBlocking {
        context = ApplicationProvider.getApplicationContext()
        LifeMonitorPreferences.clearAllPreferences(context)
        LifeMonitorDatabase.wipeAllLocalData(context)
        FocusAndDisciplineController.refreshActiveInterventionsCache(emptyList())
    }

    @After
    fun tearDown() = runBlocking {
        LifeMonitorDatabase.wipeAllLocalData(context)
        FocusAndDisciplineController.refreshActiveInterventionsCache(emptyList())
        LifeMonitorPreferences.clearAllPreferences(context)
    }

    @Test
    fun normalScreenTimeBaselineDefaultsToFiveHoursAndTriggersPost5hDeepAnalysis() = runBlocking {
        assertEquals(300, LifeMonitorPreferences.getNormalDailyScreenTimeMinutes(context))

        val dayMs = 86_400_000L
        val baseMs = 1_760_000_000_000L
        val db = LifeMonitorDatabase.getInstance(context)

        // 5 days where study + distraction push total daily screen time above the 5h (300m) baseline,
        // and Instagram Reels climbs moderately past 30m/day with night use.
        val studyMins = listOf(280L, 270L, 285L, 290L, 285L)
        val reelsMins = listOf(22L, 28L, 35L, 40L, 44L)
        for (i in 0 until 5) {
            val t = baseMs + i * dayMs
            val dateKey = LifeMonitorPreferences.dateKey(t)
            db.activitySessionDao().insertAll(
                listOf(
                    ActivitySessionEntity(
                        dateKey = dateKey,
                        packageName = "com.study.reader",
                        appLabel = "Study Reader",
                        category = ActivityMonitoringEngine.CAT_STUDY,
                        startTimeMs = t,
                        endTimeMs = t + studyMins[i] * 60_000L,
                        durationMs = studyMins[i] * 60_000L,
                        hourOfDay = 14,
                        isNightUsage = false
                    ),
                    ActivitySessionEntity(
                        dateKey = dateKey,
                        packageName = "com.instagram.android",
                        appLabel = "Instagram",
                        category = ActivityMonitoringEngine.CAT_SOCIAL,
                        startTimeMs = t + 23_000_000L,
                        endTimeMs = t + 23_000_000L + reelsMins[i] * 60_000L,
                        durationMs = reelsMins[i] * 60_000L,
                        hourOfDay = 23,
                        isNightUsage = true
                    )
                )
            )
            db.inAppActivityDailyDao().upsert(
                InAppActivityDailyEntity(
                    id = "$dateKey|com.instagram.android|REELS",
                    dateKey = dateKey,
                    packageName = "com.instagram.android",
                    appLabel = "Instagram",
                    subActivity = InAppActivityClassifier.SUB_REELS,
                    durationMs = reelsMins[i] * 60_000L,
                    nightDurationMs = 12L * 60_000L,
                    sessionCount = 6,
                    updatedAtMs = t
                )
            )
        }

        val evalNow = baseMs + 4 * dayMs + 3_600_000L
        val report = LongTermBehaviorAnalyzer.runAnalysisAndUpdateInterventions(context, nowMs = evalNow)
        assertEquals(300, report.normalBaselineMinutes)
        assertTrue(report.daysOverNormalBaseline >= 3)
        assertTrue(report.postBaselineDeepAnalysisActive)

        val reelsRule = report.activeInterventions.firstOrNull {
            it.targetPackage == "com.instagram.android" && it.subActivity == InAppActivityClassifier.SUB_REELS
        }
        assertTrue("Post-5h deep analysis should activate Reels guard", reelsRule != null)
        assertTrue(reelsRule!!.reason.contains("Post-5h baseline deep analysis"))
    }

    @Test
    fun strikeEvaluationReflectsPost5hBaselineExcess() = runBlocking {
        val now = 1_760_100_000_000L
        val today = LifeMonitorPreferences.dateKey(now)
        LifeMonitorDatabase.getInstance(context).dailySleepSummaryDao().upsert(
            DailySleepSummaryEntity(
                dateKey = today,
                estimatedBedtimeMs = 0L,
                estimatedSleepStartMs = 0L,
                estimatedWakeupMs = 0L,
                firstPhoneUnlockMs = 0L,
                lastScreenOffMs = 0L,
                totalScreenTimeMs = 410L * 60_000L, // 6h 50m -> +110m over 5h baseline
                nightScreenTimeMs = 45L * 60_000L,
                socialMinutes = 40,
                reelsMinutes = 35,
                gamingMinutes = 0,
                studyMinutes = 120,
                peakHour = 22,
                topAppsJson = "[]",
                routineDriftMinutes = 0,
                consistencyScore = 90,
                confidenceLevel = "HIGH",
                confidenceReason = "Recorded",
                morningGreeted = false,
                morningGreetingText = "",
                updatedAtMs = now
            )
        )

        val res = FocusAndDisciplineController.evaluateStrikeDiscipline(context, nowMs = now)
        assertEquals(300, res.getInt("normalBaselineMinutes"))
        assertEquals(410, res.getInt("totalScreenTimeMinutes"))
        assertTrue(res.getBoolean("overNormalBaseline"))
        assertEquals(110, res.getInt("excessOverBaselineMinutes"))
        assertTrue(res.getInt("strikeLevel") >= 3)
    }

    @Test
    fun focusBlockerDetailsProviderAndActivityQuestionButtonsWorkWithoutInitialClutter() = runBlocking {
        val now = 1_760_200_000_000L
        val today = LifeMonitorPreferences.dateKey(now)
        val db = LifeMonitorDatabase.getInstance(context)
        db.dailySleepSummaryDao().upsert(
            DailySleepSummaryEntity(
                dateKey = today,
                estimatedBedtimeMs = 0L,
                estimatedSleepStartMs = 0L,
                estimatedWakeupMs = 0L,
                firstPhoneUnlockMs = 0L,
                lastScreenOffMs = 0L,
                totalScreenTimeMs = 345L * 60_000L, // 5h 45m -> +45m over 5h baseline
                nightScreenTimeMs = 25L * 60_000L,
                socialMinutes = 55,
                reelsMinutes = 40,
                gamingMinutes = 10,
                studyMinutes = 90,
                peakHour = 21,
                topAppsJson = "[]",
                routineDriftMinutes = 0,
                consistencyScore = 85,
                confidenceLevel = "HIGH",
                confidenceReason = "Recorded",
                morningGreeted = false,
                morningGreetingText = "",
                updatedAtMs = now
            )
        )
        db.behavioralInterventionDao().upsert(
            BehavioralInterventionEntity(
                id = "com.instagram.android|ALL",
                targetPackage = "com.instagram.android",
                targetLabel = "Instagram",
                subActivity = "ALL",
                interventionType = "FULL_APP_RESTRICT",
                status = "ACTIVE",
                windowDaysAnalyzed = 7,
                baselineAvgMinutes = 42.0,
                recentAvgMinutes = 92.0,
                trendSlopePercent = 119.0,
                reason = "Instagram usage averaged 92m/day (+119% across 7 days) | Post-5h baseline deep analysis.",
                createdAtMs = now - 3_600_000L,
                lastEvaluatedMs = now - 1_000L,
                nextEvaluationMs = now + 24L * 3_600_000L
            )
        )

        val launchIntent = Intent(context, FocusBlockerActivity::class.java).apply {
            putExtra(FocusBlockerActivity.EXTRA_BLOCKED_PKG, "com.instagram.android")
            putExtra(FocusBlockerActivity.EXTRA_BLOCKED_APP_LABEL, "Instagram")
            putExtra(FocusBlockerActivity.EXTRA_FOCUS_MODE, "BEHAVIOR_GUARD")
            putExtra(FocusBlockerActivity.EXTRA_FOCUS_TITLE, "Instagram • Multi-Day Behavior Guard")
            putExtra(FocusBlockerActivity.EXTRA_BLOCK_REASON, "Sustained 7-day spike")
            putExtra(FocusBlockerActivity.EXTRA_END_MS, now + 24L * 3_600_000L)
            putExtra(FocusBlockerActivity.EXTRA_INTERVENTION_ID, "com.instagram.android|ALL")
        }

        val snap = FocusBlockerDetailsProvider.loadSnapshot(context, launchIntent, nowMs = now)
        val analyzedText = FocusBlockerDetailsProvider.answerQuickQuestion(snap, FocusBlockerDetailsProvider.QuickQuestion.ANALYZED)
        val whyText = FocusBlockerDetailsProvider.answerQuickQuestion(snap, FocusBlockerDetailsProvider.QuickQuestion.WHY_BLOCKED)
        val howLongText = FocusBlockerDetailsProvider.answerQuickQuestion(snap, FocusBlockerDetailsProvider.QuickQuestion.HOW_LONG)

        assertTrue(analyzedText.contains("5h"))
        assertTrue(analyzedText.contains("Deep Post-5h Analysis ACTIVE"))
        assertTrue(analyzedText.contains("42m -> 92m/day"))
        assertTrue(whyText.contains("Instagram"))
        assertTrue(whyText.contains("Multi-Day Behavior Guard"))
        assertTrue(howLongText.contains("24h") || howLongText.contains("23h"))
        assertTrue(howLongText.contains("Auto-Relax"))

        val controller = Robolectric.buildActivity(FocusBlockerActivity::class.java, launchIntent).setup()
        val activity = controller.get()
        val decor = activity.window.decorView

        val answerCard = decor.findViewWithTag<View>("blocker_answer_card")
        val answerBody = decor.findViewWithTag<TextView>("blocker_answer_body")
        val qAnalyzed = decor.findViewWithTag<View>("btn_question_analyzed")
        val qReason = decor.findViewWithTag<View>("btn_question_reason")
        val qDuration = decor.findViewWithTag<View>("btn_question_duration")

        // Initial screen keeps artwork clean without giant dump of text
        assertEquals(View.GONE, answerCard.visibility)

        // Tap each question pill -> expands real telemetry card
        qAnalyzed.performClick()
        Robolectric.flushForegroundThreadScheduler()
        assertEquals(View.VISIBLE, answerCard.visibility)
        assertTrue(answerBody.text.toString().contains("ARKITAK Monitoring Analysis"))

        qReason.performClick()
        Robolectric.flushForegroundThreadScheduler()
        assertTrue(answerBody.text.toString().contains("Why Instagram Was Blocked"))

        qDuration.performClick()
        Robolectric.flushForegroundThreadScheduler()
        assertTrue(answerBody.text.toString().contains("Block Duration & Unlock Condition"))

        // Tapping the same active chip collapses back to clean notice
        qDuration.performClick()
        Robolectric.flushForegroundThreadScheduler()
        assertFalse(answerCard.visibility == View.VISIBLE)
    }
}
