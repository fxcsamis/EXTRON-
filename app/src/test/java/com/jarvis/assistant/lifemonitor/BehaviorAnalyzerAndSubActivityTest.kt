package com.jarvis.assistant.lifemonitor

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BehaviorAnalyzerAndSubActivityTest {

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
    fun inAppClassifierDistinguishesReelsStoriesFeedDmsAndYouTubeShortsVsStudy() {
        val igReels = InAppActivityClassifier.classify(
            InAppActivityClassifier.UiSignalSnapshot(
                packageName = "com.instagram.android",
                viewIds = listOf("com.instagram.android:id/clips_viewer_video_container"),
                textsAndDescs = listOf("Reels", "Original Audio", "Follow")
            )
        )
        assertEquals(InAppActivityClassifier.SUB_REELS, igReels)

        val igFeed = InAppActivityClassifier.classify(
            InAppActivityClassifier.UiSignalSnapshot(
                packageName = "com.instagram.android",
                viewIds = listOf("com.instagram.android:id/row_feed_photo_profile_header", "com.instagram.android:id/like_button"),
                textsAndDescs = listOf("Home Feed")
            )
        )
        assertEquals(InAppActivityClassifier.SUB_FEED, igFeed)

        val igDm = InAppActivityClassifier.classify(
            InAppActivityClassifier.UiSignalSnapshot(
                packageName = "com.instagram.android",
                viewIds = listOf("com.instagram.android:id/direct_thread_composer"),
                textsAndDescs = listOf("Write a message")
            )
        )
        assertEquals(InAppActivityClassifier.SUB_MESSAGING, igDm)

        val igStories = InAppActivityClassifier.classify(
            InAppActivityClassifier.UiSignalSnapshot(
                packageName = "com.instagram.android",
                viewIds = listOf("com.instagram.android:id/reel_viewer_image_view"),
                textsAndDescs = listOf("Send message")
            )
        )
        assertEquals(InAppActivityClassifier.SUB_STORIES, igStories)

        val ytShorts = InAppActivityClassifier.classify(
            InAppActivityClassifier.UiSignalSnapshot(
                packageName = "com.google.android.youtube",
                viewIds = listOf("com.google.android.youtube:id/reel_watch_fragment_root"),
                textsAndDescs = listOf("Shorts", "Remix", "Subscribe")
            )
        )
        assertEquals(InAppActivityClassifier.SUB_SHORTS, ytShorts)

        val ytStudy = InAppActivityClassifier.classify(
            InAppActivityClassifier.UiSignalSnapshot(
                packageName = "com.google.android.youtube",
                viewIds = listOf("com.google.android.youtube:id/watch_player"),
                textsAndDescs = listOf("Kotlin Coroutines Lecture Tutorial")
            )
        )
        assertEquals(InAppActivityClassifier.SUB_STUDY, ytStudy)
    }

    @Test
    fun singleDayOrTwoDayHeavyUsageNeverTriggersBlocking() = runBlocking {
        val now = 1_760_000_000_000L
        val day1 = LifeMonitorPreferences.dateKey(now - 86_400_000L)
        val day2 = LifeMonitorPreferences.dateKey(now)
        val dao = LifeMonitorDatabase.getInstance(context).inAppActivityDailyDao()

        dao.upsert(InAppActivityDailyEntity("$day1|com.instagram.android|REELS", day1, "com.instagram.android", "Instagram", "REELS", 180L * 60_000L, 40L * 60_000L, 12))
        dao.upsert(InAppActivityDailyEntity("$day2|com.instagram.android|REELS", day2, "com.instagram.android", "Instagram", "REELS", 210L * 60_000L, 50L * 60_000L, 14))

        val report = LongTermBehaviorAnalyzer.runAnalysisAndUpdateInterventions(context, nowMs = now)
        assertTrue("Short spike must produce zero ACTIVE blocks", report.activeInterventions.isEmpty())
        val trend = report.trends.first { it.targetPackage == "com.instagram.android" && it.subActivity == "REELS" }
        assertEquals("OBSERVING", trend.status)
        assertEquals("NONE", trend.interventionType)
    }

    @Test
    fun multiDayReelsAddictionBlocksOnlyReelsViaBackAndKeepsParentAppOpen() = runBlocking {
        val dayMs = 86_400_000L
        val baseMs = 1_760_000_000_000L
        val dao = LifeMonitorDatabase.getInstance(context).inAppActivityDailyDao()

        // Days 0..5: climbing Reels habit (20, 25, 30, 55, 70, 85 min/day)
        val mins = listOf(20L, 25L, 30L, 55L, 70L, 85L)
        mins.forEachIndexed { idx, m ->
            val t = baseMs + idx * dayMs
            val dKey = LifeMonitorPreferences.dateKey(t)
            dao.upsert(
                InAppActivityDailyEntity(
                    id = "$dKey|com.instagram.android|REELS",
                    dateKey = dKey,
                    packageName = "com.instagram.android",
                    appLabel = "Instagram",
                    subActivity = InAppActivityClassifier.SUB_REELS,
                    durationMs = m * 60_000L,
                    nightDurationMs = 15L * 60_000L,
                    sessionCount = 8,
                    updatedAtMs = t
                )
            )
        }

        val evalNow = baseMs + 5 * dayMs + 3_600_000L
        val report = LongTermBehaviorAnalyzer.runAnalysisAndUpdateInterventions(context, nowMs = evalNow)
        val reelsRule = report.activeInterventions.firstOrNull {
            it.targetPackage == "com.instagram.android" && it.subActivity == InAppActivityClassifier.SUB_REELS
        }
        assertTrue("Expected ACTIVITY_BACK_BLOCK for multi-day rising Reels", reelsRule != null && reelsRule.interventionType == "ACTIVITY_BACK_BLOCK")

        // Live screen check: Reels calls Back; Feed and Messaging stay ALLOW
        val backCalls = AtomicInteger(0)
        val dReels = FocusAndDisciplineController.evaluateLiveScreen(
            ctx = context,
            pkg = "com.instagram.android",
            subActivity = InAppActivityClassifier.SUB_REELS,
            backPerformer = { backCalls.incrementAndGet(); true },
            nowMs = evalNow + 2_000L
        )
        assertEquals(FocusAndDisciplineController.LiveScreenDecision.EXIT_SUB_ACTIVITY, dReels)
        assertEquals(1, backCalls.get())

        val dFeed = FocusAndDisciplineController.evaluateLiveScreen(
            ctx = context,
            pkg = "com.instagram.android",
            subActivity = InAppActivityClassifier.SUB_FEED,
            backPerformer = { backCalls.incrementAndGet(); true },
            nowMs = evalNow + 5_000L
        )
        assertEquals(FocusAndDisciplineController.LiveScreenDecision.ALLOW, dFeed)

        val dDm = FocusAndDisciplineController.evaluateLiveScreen(
            ctx = context,
            pkg = "com.instagram.android",
            subActivity = InAppActivityClassifier.SUB_MESSAGING,
            backPerformer = { backCalls.incrementAndGet(); true },
            nowMs = evalNow + 8_000L
        )
        assertEquals(FocusAndDisciplineController.LiveScreenDecision.ALLOW, dDm)
        assertEquals(1, backCalls.get())

        // Now verify sustained post-intervention drop across days 6 & 7 automatically RELAXES the intervention
        listOf(10L, 8L).forEachIndexed { offset, m ->
            val t = baseMs + (6 + offset) * dayMs
            val dKey = LifeMonitorPreferences.dateKey(t)
            dao.upsert(
                InAppActivityDailyEntity(
                    id = "$dKey|com.instagram.android|REELS",
                    dateKey = dKey,
                    packageName = "com.instagram.android",
                    appLabel = "Instagram",
                    subActivity = InAppActivityClassifier.SUB_REELS,
                    durationMs = m * 60_000L,
                    nightDurationMs = 0L,
                    sessionCount = 2,
                    updatedAtMs = t
                )
            )
        }

        val laterNow = baseMs + 7 * dayMs + 5 * 3_600_000L
        val reportAfter = LongTermBehaviorAnalyzer.runAnalysisAndUpdateInterventions(context, nowMs = laterNow)
        assertEquals(1, reportAfter.relaxedCount)
        assertFalse(reportAfter.activeInterventions.any { it.targetPackage == "com.instagram.android" && it.subActivity == InAppActivityClassifier.SUB_REELS })
    }

    @Test
    fun wholeAppMessengerOveruseAppliesFullAppRestrict() = runBlocking {
        val dayMs = 86_400_000L
        val baseMs = 1_760_000_000_000L
        val sessionDao = LifeMonitorDatabase.getInstance(context).activitySessionDao()

        val mins = listOf(45L, 55L, 80L, 105L, 120L)
        val sessions = mins.mapIndexed { idx, m ->
            val t = baseMs + idx * dayMs
            val dKey = LifeMonitorPreferences.dateKey(t)
            ActivitySessionEntity(
                dateKey = dKey,
                packageName = "com.facebook.orca",
                appLabel = "Messenger",
                category = ActivityMonitoringEngine.CAT_COMMUNICATION,
                startTimeMs = t,
                endTimeMs = t + m * 60_000L,
                durationMs = m * 60_000L,
                hourOfDay = 23,
                isNightUsage = true
            )
        }
        sessionDao.insertAll(sessions)

        val report = LongTermBehaviorAnalyzer.runAnalysisAndUpdateInterventions(context, nowMs = baseMs + 4 * dayMs + 3_600_000L)
        val rule = report.activeInterventions.firstOrNull { it.targetPackage == "com.facebook.orca" && it.subActivity == InAppActivityClassifier.SUB_ALL }
        assertTrue("Expected FULL_APP_RESTRICT for sustained Messenger overuse", rule != null && rule.interventionType == "FULL_APP_RESTRICT")

        val decision = FocusAndDisciplineController.evaluateLiveScreen(
            ctx = context,
            pkg = "com.facebook.orca",
            subActivity = InAppActivityClassifier.SUB_MESSAGING,
            backPerformer = { false },
            nowMs = baseMs + 4 * dayMs + 4_000_000L
        )
        assertEquals(FocusAndDisciplineController.LiveScreenDecision.BLOCK_FULL_APP, decision)
    }

    @Test
    fun roomMigration1To2PreservesV1DataAndCreatesNewTables() {
        val dbFile = File(context.cacheDir, "migration_test_life_v1.db").apply { if (exists()) delete() }
        val config = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(dbFile.absolutePath)
            .callback(object : SupportSQLiteOpenHelper.Callback(1) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    db.execSQL(
                        """
                        CREATE TABLE IF NOT EXISTS `routine_tasks` (
                            `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                            `title` TEXT NOT NULL,
                            `category` TEXT NOT NULL,
                            `startMinuteOfDay` INTEGER NOT NULL,
                            `durationMinutes` INTEGER NOT NULL,
                            `reminderLeadMinutes` INTEGER NOT NULL,
                            `daysOfWeekCsv` TEXT NOT NULL,
                            `enabled` INTEGER NOT NULL,
                            `autoFocusMode` TEXT NOT NULL,
                            `lastCompletedDateKey` TEXT NOT NULL,
                            `lastMissedDateKey` TEXT NOT NULL,
                            `missCount` INTEGER NOT NULL,
                            `completedCount` INTEGER NOT NULL,
                            `rescheduledMinuteOfDay` INTEGER NOT NULL,
                            `missReason` TEXT NOT NULL,
                            `createdAtMs` INTEGER NOT NULL
                        )
                        """.trimIndent()
                    )
                    db.execSQL(
                        "INSERT INTO routine_tasks (title, category, startMinuteOfDay, durationMinutes, reminderLeadMinutes, daysOfWeekCsv, enabled, autoFocusMode, lastCompletedDateKey, lastMissedDateKey, missCount, completedCount, rescheduledMinuteOfDay, missReason, createdAtMs) " +
                            "VALUES ('Deep Study', 'STUDY', 1140, 60, 10, '1,2,3,4,5,6,7', 1, 'STUDY', '', '', 0, 2, -1, '', 1760000000000)"
                    )
                }
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
            })
            .build()

        val helper = FrameworkSQLiteOpenHelperFactory().create(config)
        val db = helper.writableDatabase
        LifeMonitorDatabase.MIGRATION_1_2.migrate(db)

        db.query("SELECT title, completedCount FROM routine_tasks").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("Deep Study", c.getString(0))
            assertEquals(2, c.getInt(1))
        }
        db.query("SELECT name FROM sqlite_master WHERE type='table' AND name IN ('in_app_activity_daily', 'behavioral_interventions')").use { c ->
            assertEquals(2, c.count)
        }
        helper.close()
        dbFile.delete()
    }
}
