package com.jarvis.assistant.lifemonitor

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.jarvis.assistant.automation.accessibility.LockStateTaskPolicy
import com.jarvis.assistant.automation.agent.AutonomousToolPlanner
import com.jarvis.assistant.automation.tools.ArkitakToolCatalog
import com.jarvis.assistant.automation.tools.PersistentToolRegistry
import com.jarvis.assistant.util.ArchitectIntelligenceCore
import kotlinx.coroutines.runBlocking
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
import org.robolectric.annotation.Config
import java.util.Calendar

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LifeMonitorSystemTest {

    private lateinit var context: Context

    @Before
    fun setUp() = runBlocking {
        context = ApplicationProvider.getApplicationContext()
        ActivityMonitoringEngine.resetForTest()
        PersistentToolRegistry.resetForTest()
        LifeMonitorDatabase.wipeAllLocalData(context)
    }

    @After
    fun tearDown() = runBlocking {
        ActivityMonitoringEngine.resetForTest()
        PersistentToolRegistry.resetForTest()
        LifeMonitorDatabase.wipeAllLocalData(context)
    }

    private fun calMs(year: Int, monthZeroBased: Int, day: Int, hour: Int, min: Int): Long =
        Calendar.getInstance().apply {
            set(year, monthZeroBased, day, hour, min, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

    @Test
    fun privacyPauseStopsUsageCollectionAndClearDataRequiresConfirmationAndWipesRoom() = runBlocking {
        // AI logs dynamically taught word + custom mission into Room
        EnglishTutorEngine.recordTaughtWords(
            context,
            JSONArray().put(
                JSONObject()
                    .put("word", "Resilient")
                    .put("bengali_meaning", "সহনশীল")
                    .put("pronunciation_bn", "রিজিলিয়েন্ট")
                    .put("example", "Stay resilient under pressure.")
                    .put("example_meaning_bn", "চাপের মধ্যেও দৃঢ় থাকো।")
            )
        )
        assertTrue(LifeMonitorDatabase.getInstance(context).englishWordDao().getAll().isNotEmpty())

        // Pause monitoring via tool
        val pauseRes = LifeMonitorTools.handle(
            "life_activity_monitor",
            context,
            JSONObject().put("action", "pause_monitoring")
        )
        assertTrue(pauseRes.optBoolean("success"))
        assertTrue(LifeMonitorPreferences.isMonitoringPaused(context))

        val snap = ActivityMonitoringEngine.collectUsageSnapshot(context)
        assertTrue(snap.monitoringPaused)
        assertTrue(snap.apps.isEmpty())

        // Clear data without confirmation must fail safely
        val unconfirmed = LifeMonitorTools.handle(
            "life_activity_monitor",
            context,
            JSONObject().put("action", "clear_data")
        )
        assertFalse(unconfirmed.optBoolean("success"))
        assertTrue(unconfirmed.optBoolean("requires_confirmation"))
        assertTrue(LifeMonitorDatabase.getInstance(context).englishWordDao().getAll().isNotEmpty())

        // Confirmed clear wipes local Room tables & preferences
        val confirmed = LifeMonitorTools.handle(
            "life_activity_monitor",
            context,
            JSONObject().put("action", "clear_data").put("confirmed", true)
        )
        assertTrue(confirmed.optBoolean("success"))
        assertTrue(LifeMonitorDatabase.getInstance(context).englishWordDao().getAll().isEmpty())
        assertTrue(LifeMonitorDatabase.getInstance(context).routineTaskDao().getAll().isEmpty())
    }

    @Test
    fun sleepTelemetryNeverTreatsScreenOffAloneAsSleepAndGatesMorningWakeTrigger() = runBlocking {
        val morning7Am = calMs(2026, Calendar.NOVEMBER, 24, 7, 15)
        val night11Pm = calMs(2026, Calendar.NOVEMBER, 23, 23, 20)
        val todayKey = LifeMonitorPreferences.dateKey(morning7Am)

        // Case 1: Only recent screen-off exists -> INSUFFICIENT_DATA & blocked morning wake trigger
        val screenOffOnlySnap = ActivityMonitoringEngine.UsageSnapshot(
            dateKey = todayKey,
            usagePermissionGranted = true,
            monitoringPaused = false,
            apps = emptyList(),
            firstScreenActivityMs = 0L,
            firstUnlockMs = 0L,
            lastScreenActivityMs = 0L,
            lastScreenOffMs = morning7Am - 15 * 60_000L,
            longestNightInactivityStartMs = 0L,
            longestNightInactivityEndMs = 0L,
            chargingAtNightDetected = false,
            hourlyTotalMs = LongArray(24)
        )
        val screenOffEst = SleepIntelligenceEngine.estimateSleepFromSnapshot(context, screenOffOnlySnap, morning7Am)
        assertEquals(SleepIntelligenceEngine.CONF_INSUFFICIENT, screenOffEst.confidence)
        assertEquals(0L, screenOffEst.estimatedSleepStartMs)

        val noWakeSummary = DailySleepSummaryEntity(
            dateKey = todayKey,
            estimatedBedtimeMs = 0L,
            estimatedSleepStartMs = 0L,
            estimatedWakeupMs = 0L,
            firstPhoneUnlockMs = 0L,
            lastScreenOffMs = screenOffOnlySnap.lastScreenOffMs,
            totalScreenTimeMs = 0L,
            nightScreenTimeMs = 0L,
            socialMinutes = 0,
            reelsMinutes = 0,
            gamingMinutes = 0,
            studyMinutes = 0,
            peakHour = -1,
            topAppsJson = "[]",
            routineDriftMinutes = 0,
            consistencyScore = 0,
            confidenceLevel = SleepIntelligenceEngine.CONF_INSUFFICIENT,
            confidenceReason = screenOffEst.reason,
            morningGreeted = false,
            morningGreetingText = "",
            updatedAtMs = morning7Am
        )
        val blockedMorning = SleepIntelligenceEngine.evaluateWakeupSignal(
            context, noWakeSummary, userUnlockedDeviceNow = false, nowMs = morning7Am
        )
        assertFalse(blockedMorning.shouldTriggerNow)

        // Case 2: 7h+ overnight inactivity + night charging + morning unlock -> CONF_HIGH + triggers wake telemetry once
        val realSleepSnap = ActivityMonitoringEngine.UsageSnapshot(
            dateKey = todayKey,
            usagePermissionGranted = true,
            monitoringPaused = false,
            apps = listOf(
                ActivityMonitoringEngine.UsageAppRecord(
                    packageName = "com.instagram.android",
                    appLabel = "Instagram",
                    category = ActivityMonitoringEngine.CAT_SOCIAL,
                    totalForegroundMs = 40 * 60_000L,
                    nightForegroundMs = 15 * 60_000L,
                    lastTimeUsedMs = morning7Am
                )
            ),
            firstScreenActivityMs = morning7Am,
            firstUnlockMs = morning7Am,
            lastScreenActivityMs = morning7Am,
            lastScreenOffMs = night11Pm,
            longestNightInactivityStartMs = night11Pm,
            longestNightInactivityEndMs = morning7Am,
            chargingAtNightDetected = true,
            hourlyTotalMs = LongArray(24).apply { this[7] = 40 * 60_000L }
        )
        val highEst = SleepIntelligenceEngine.estimateSleepFromSnapshot(context, realSleepSnap, morning7Am)
        assertEquals(SleepIntelligenceEngine.CONF_HIGH, highEst.confidence)
        assertEquals(morning7Am, highEst.estimatedWakeupMs)

        val awakeSummary = noWakeSummary.copy(
            estimatedBedtimeMs = highEst.estimatedBedtimeMs,
            estimatedSleepStartMs = highEst.estimatedSleepStartMs,
            estimatedWakeupMs = highEst.estimatedWakeupMs,
            firstPhoneUnlockMs = morning7Am,
            confidenceLevel = highEst.confidence,
            confidenceReason = highEst.reason
        )
        val wakeTrigger = SleepIntelligenceEngine.evaluateWakeupSignal(
            context, awakeSummary, userUnlockedDeviceNow = true, nowMs = morning7Am
        )
        assertTrue(wakeTrigger.shouldTriggerNow)
        assertEquals(SleepIntelligenceEngine.CONF_HIGH, wakeTrigger.telemetryContextJson.optString("sleepConfidence"))

        // Duplicate check same day does not re-trigger
        val duplicate = SleepIntelligenceEngine.evaluateWakeupSignal(
            context, awakeSummary.copy(morningGreeted = true), userUnlockedDeviceNow = true, nowMs = morning7Am + 60_000L
        )
        assertFalse(duplicate.shouldTriggerNow)
    }

    @Test
    fun routineSchedulerAvoidsForcedTasksSupportsSelfDesignedMissionsAndExcuseRecovery() = runBlocking {
        // Fresh user schedule starts empty (no forced static tasks) while exposing 3:00 PM trigger time
        val initial = LifeMonitorTools.handle("routine_scheduler", context, JSONObject().put("action", "list"))
        assertTrue(initial.optBoolean("success"))
        assertEquals(0, initial.getInt("count"))
        assertEquals("3:00 PM", initial.getString("englishTriggerTime"))

        // ARKITAK dynamically designs a custom mission in Room
        val addRes = LifeMonitorTools.handle(
            "routine_scheduler",
            context,
            JSONObject()
                .put("action", "design_mission")
                .put("title", "Network Security Lab")
                .put("category", "STUDY")
                .put("hour", 20)
                .put("minute", 0)
                .put("duration_minutes", 45)
        )
        assertTrue(addRes.optBoolean("success"))
        val taskId = addRes.getLong("taskId")

        val missRes = LifeMonitorTools.handle(
            "routine_scheduler",
            context,
            JSONObject()
                .put("action", "miss_task")
                .put("task_id", taskId)
                .put("reason", "I had mild fever and headache")
        )
        assertTrue(missRes.optBoolean("success"))
        assertTrue(missRes.optBoolean("excuseGranted"))
        assertTrue(missRes.optString("suggestedTime").isNotBlank())
        assertFalse(LifeMonitorPreferences.getActiveExcuse(context).isNullOrBlank())
    }

    @Test
    fun englishProgressStoreTracksAiGeneratedWordsAndPracticeMasteryWithoutHardcodedBank() = runBlocking {
        // Initially empty history
        val ctxRes = LifeMonitorTools.handle(
            "english_tutor",
            context,
            JSONObject().put("action", "get_session_context").put("count", 6)
        )
        assertTrue(ctxRes.optBoolean("success"))
        assertEquals(0, ctxRes.getJSONArray("previouslyLearnedWords").length())

        // AI logs words it chose itself
        val batch = JSONArray()
            .put(JSONObject().put("word", "Mitigate").put("bengali_meaning", "প্রশমিত করা").put("pronunciation_bn", "মিটিগেট").put("example", "Patches mitigate security risks."))
            .put(JSONObject().put("word", "Pragmatic").put("bengali_meaning", "বাস্তববাদী").put("pronunciation_bn", "প্র্যাগম্যাটিক").put("example", "Take a pragmatic approach."))

        val logRes = LifeMonitorTools.handle(
            "english_tutor",
            context,
            JSONObject().put("action", "record_taught_words").put("words", batch)
        )
        assertTrue(logRes.optBoolean("success"))
        assertEquals(2, logRes.getInt("savedCount"))

        // AI grades practice & logs results
        val gradeRes = LifeMonitorTools.handle(
            "english_tutor",
            context,
            JSONObject()
                .put("action", "record_practice_result")
                .put("word", "Mitigate")
                .put("correct", true)
                .put("note", "Clean sentence using Mitigate accurately.")
        )
        assertTrue(gradeRes.optBoolean("success"))
        assertEquals(2, gradeRes.getInt("masteryLevel"))

        val progress = LifeMonitorTools.handle(
            "english_tutor",
            context,
            JSONObject().put("action", "progress")
        )
        assertEquals(2, progress.getInt("totalWordsLearned"))
        assertEquals(100, progress.getInt("quizAccuracyPercent"))
    }

    @Test
    fun focusClassConfirmationPanicEmergencyOverrideStrikeAndNotificationsWorkSafely() = runBlocking {
        // Class mode requires explicit user confirmation before ending
        val startClass = LifeMonitorTools.handle(
            "focus_discipline_mode",
            context,
            JSONObject().put("action", "start_class").put("title", "Data Structures Lecture").put("duration_minutes", 50)
        )
        assertTrue(startClass.optBoolean("success"))

        val unconfirmedEnd = LifeMonitorTools.handle(
            "focus_discipline_mode",
            context,
            JSONObject().put("action", "end_class").put("confirmed", false)
        )
        assertFalse(unconfirmedEnd.optBoolean("success"))
        assertTrue(unconfirmedEnd.optBoolean("awaiting_confirmation"))
        assertTrue(LifeMonitorPreferences.getActiveFocusState(context).isActive)

        // Distraction notification suppressed during Focus while Dialer preserved
        assertTrue(FocusAndDisciplineController.shouldSuppressNotification(context, "com.instagram.android"))
        assertFalse(FocusAndDisciplineController.shouldSuppressNotification(context, "com.google.android.dialer"))

        val confirmedEnd = LifeMonitorTools.handle(
            "focus_discipline_mode",
            context,
            JSONObject().put("action", "end_class").put("confirmed", true)
        )
        assertTrue(confirmedEnd.optBoolean("success"))
        assertFalse(LifeMonitorPreferences.getActiveFocusState(context).isActive)

        // Temporary High-Focus Panic Mode ALWAYS allows Emergency Override
        val startPanic = LifeMonitorTools.handle(
            "focus_discipline_mode",
            context,
            JSONObject().put("action", "start_panic_focus").put("title", "Exam Sprint").put("duration_minutes", 45)
        )
        assertTrue(startPanic.optBoolean("success"))
        assertTrue(startPanic.optBoolean("emergencyOverrideSupported"))

        val overrideRes = LifeMonitorTools.handle(
            "focus_discipline_mode",
            context,
            JSONObject().put("action", "emergency_override").put("reason", "Urgent family call")
        )
        assertTrue(overrideRes.optBoolean("success"))
        assertFalse(LifeMonitorPreferences.getActiveFocusState(context).isActive)

        // Granting excuse prevents unnecessary strike escalation
        val t = SmartRoutineScheduler.addOrUpdateTask(context, "Math", "STUDY", 20, 0, 60)
        val tId = t.getLong("taskId")
        val dao = LifeMonitorDatabase.getInstance(context).routineTaskDao()
        dao.upsert(dao.getById(tId)!!.copy(missCount = 4))

        val strikeBlockedByExcuse = FocusAndDisciplineController.evaluateStrikeDiscipline(context)
        assertTrue(strikeBlockedByExcuse.optBoolean("excused"))

        LifeMonitorPreferences.clearExcuse(context)
        val strikeEscalated = FocusAndDisciplineController.evaluateStrikeDiscipline(context)
        assertFalse(strikeEscalated.optBoolean("excused"))
        assertTrue(strikeEscalated.getInt("strikeLevel") >= 3)
    }

    @Test
    fun dailyWeeklyReportsToolCatalogArchitectDirectivesAndPlannerIntegrationWork() = runBlocking {
        val now = calMs(2026, Calendar.NOVEMBER, 24, 16, 0)
        val todayKey = LifeMonitorPreferences.dateKey(now)

        ActivityMonitoringEngine.usageSnapshotOverride = { _, _ ->
            ActivityMonitoringEngine.UsageSnapshot(
                dateKey = todayKey,
                usagePermissionGranted = true,
                monitoringPaused = false,
                apps = listOf(
                    ActivityMonitoringEngine.UsageAppRecord(
                        packageName = "com.zhiliaoapp.musically",
                        appLabel = "TikTok",
                        category = ActivityMonitoringEngine.CAT_REELS,
                        totalForegroundMs = 45 * 60_000L,
                        nightForegroundMs = 15 * 60_000L,
                        lastTimeUsedMs = now
                    )
                ),
                firstScreenActivityMs = calMs(2026, Calendar.NOVEMBER, 24, 7, 10),
                firstUnlockMs = calMs(2026, Calendar.NOVEMBER, 24, 7, 10),
                lastScreenActivityMs = now,
                lastScreenOffMs = calMs(2026, Calendar.NOVEMBER, 23, 23, 0),
                longestNightInactivityStartMs = calMs(2026, Calendar.NOVEMBER, 23, 23, 0),
                longestNightInactivityEndMs = calMs(2026, Calendar.NOVEMBER, 24, 7, 10),
                chargingAtNightDetected = true,
                hourlyTotalMs = LongArray(24).apply { this[15] = 45 * 60_000L }
            )
        }

        val daily = DailyWeeklyReportEngine.buildDailyReport(context, now)
        assertTrue(daily.optBoolean("success"))
        assertEquals(45, daily.getInt("totalScreenTimeMinutes"))
        assertEquals(45, daily.getInt("reelsMinutes"))
        assertEquals(SleepIntelligenceEngine.CONF_HIGH, daily.getString("sleepConfidence"))

        val weekly = DailyWeeklyReportEngine.buildWeeklyReport(context)
        assertTrue(weekly.optBoolean("success"))
        assertTrue(weekly.getString("message").contains("Weekly Analysis Telemetry"))

        val archPrompt = ArchitectIntelligenceCore.integratedArchitectureSection("King")
        assertTrue(archPrompt.contains("SELF-DEVELOPED SKILLS"))
        assertTrue(archPrompt.contains("design_mission"))

        val declNames = ArkitakToolCatalog.allDeclarations().map { it.optString("name") }.toSet()
        assertTrue(LifeMonitorTools.TOOL_NAMES.all { it in declNames })
        assertTrue(LifeMonitorTools.TOOL_NAMES.all { LockStateTaskPolicy.canRunWhileLocked(it) })

        PersistentToolRegistry.syncIfNeeded(context)
        val env = PersistentToolRegistry.LiveEnvSnapshot(
            isDeviceLocked = false,
            isScreenInteractive = true,
            hasSavedVaultPin = true,
            accessibilityReady = true,
            shizukuReady = true,
            networkConnected = true,
            allFilesGranted = true,
            notificationListenerGranted = true,
            overlayGranted = true,
            foregroundPackage = context.packageName,
            missingRuntimePermissions = emptySet()
        )
        val sleepPlan = AutonomousToolPlanner.plan(context, "আমার ঘুম ও daily report দেখাও", env)
        assertTrue(sleepPlan.steps.any { it.toolId == "life_activity_monitor" })

        val englishPlan = AutonomousToolPlanner.plan(context, "Start my 3 PM English vocab quiz", env)
        assertTrue(englishPlan.steps.any { it.toolId == "english_tutor" })
    }
}
