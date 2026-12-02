package com.jarvis.assistant.lifemonitor

import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.arkitak.guardian.blocker.AppBlocker
import com.arkitak.guardian.blocker.GuardianBlockActivity
import com.arkitak.guardian.data.GuardianRepository
import com.arkitak.guardian.data.StrikeStage
import com.arkitak.guardian.strike.StrikeModeEngine
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
        StrikeModeEngine.todayMinutesOverrideForTest = null
        GuardianRepository.resetAllForTest(context)
        AppBlocker.clearAllCooldowns()
    }

    @After
    fun tearDown() = runBlocking {
        LifeMonitorDatabase.wipeAllLocalData(context)
        LifeMonitorPreferences.clearAllPreferences(context)
        StrikeModeEngine.todayMinutesOverrideForTest = null
        GuardianRepository.resetAllForTest(context)
        AppBlocker.clearAllCooldowns()
    }

    @Test
    fun normalScreenTimeBaselineDefaultsToFiveHoursAndTriggersPost5hDeepAnalysis() = runBlocking {
        assertEquals(300, LifeMonitorPreferences.getNormalDailyScreenTimeMinutes(context))

        val dayMs = 86_400_000L
        val baseMs = 1_760_000_000_000L
        val db = LifeMonitorDatabase.getInstance(context)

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
                    subActivity = "REELS",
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
            it.targetPackage == "com.instagram.android" && it.subActivity == "REELS"
        }
        assertTrue("Post-5h deep analysis should activate Reels guard", reelsRule != null)
        assertTrue(reelsRule!!.reason.contains("Post-5h baseline deep analysis"))
    }

    @Test
    fun strikeEvaluationEnforcesAboveFiveHourBaselineWhilePreservingEssentials() = runBlocking {
        val now = 1_760_100_000_000L
        StrikeModeEngine.todayMinutesOverrideForTest = 410 // 6h 50m over 300m (5h) budget

        val status = StrikeModeEngine.evaluateStrike(context, nowMs = now)
        assertEquals(300, status.dailyLimitMinutes)
        assertEquals(410, status.todayScreenTimeMinutes)
        assertEquals(136, status.usagePercent)
        assertEquals(StrikeStage.STRIKE_ENFORCED_100, status.stage)
        assertTrue(status.enforcedNow)

        assertTrue(StrikeModeEngine.isPackageBlockedByStrikeHot(context, "com.instagram.android", now))
        assertTrue(StrikeModeEngine.isPackageBlockedByStrikeHot(context, "com.zhiliaoapp.musically", now))
        assertFalse(StrikeModeEngine.isPackageBlockedByStrikeHot(context, "com.google.android.dialer", now))
        assertFalse(StrikeModeEngine.isPackageBlockedByStrikeHot(context, "com.android.settings", now))
    }

    @Test
    fun guardianBlockActivityLaunchesWithMindfulPauseScreen() {
        val launchIntent = Intent(context, GuardianBlockActivity::class.java).apply {
            putExtra(GuardianBlockActivity.EXTRA_TARGET_NAME, "Instagram")
            putExtra(GuardianBlockActivity.EXTRA_PACKAGE_NAME, "com.instagram.android")
            putExtra(GuardianBlockActivity.EXTRA_SOURCE, "STRIKE_MODE")
            putExtra(GuardianBlockActivity.EXTRA_REASON, "Daily screen-time Strike limit (300m) reached.")
            putExtra(GuardianBlockActivity.EXTRA_STRICT_LOCKED, false)
        }

        val controller = Robolectric.buildActivity(GuardianBlockActivity::class.java, launchIntent).setup()
        val activity = controller.get()
        assertNotNull(activity.window.decorView)
        assertFalse(activity.isFinishing)
    }
}
