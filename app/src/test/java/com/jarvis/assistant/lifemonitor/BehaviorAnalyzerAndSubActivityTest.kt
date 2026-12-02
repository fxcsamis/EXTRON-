package com.jarvis.assistant.lifemonitor

import android.content.Context
import android.view.accessibility.AccessibilityNodeInfo
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.arkitak.guardian.blocker.AppBlocker
import com.arkitak.guardian.data.GuardianRepository
import com.arkitak.guardian.reels.ReelActionHandler
import com.arkitak.guardian.reels.ReelBlocker
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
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
        GuardianRepository.resetAllForTest(context)
        ReelBlocker.clearAllCooldowns()
        AppBlocker.clearAllCooldowns()
    }

    @After
    fun tearDown() = runBlocking {
        LifeMonitorDatabase.wipeAllLocalData(context)
        LifeMonitorPreferences.clearAllPreferences(context)
        GuardianRepository.resetAllForTest(context)
        ReelBlocker.clearAllCooldowns()
        AppBlocker.clearAllCooldowns()
    }

    private fun buildRootWithChildId(pkg: String, viewId: String, text: String = ""): AccessibilityNodeInfo {
        val root = AccessibilityNodeInfo.obtain().apply {
            packageName = pkg
        }
        val child = AccessibilityNodeInfo.obtain().apply {
            packageName = pkg
            viewIdResourceName = viewId
            this.text = text
        }
        shadowOf(root).addChild(child)
        return root
    }

    @Test
    fun reelBlockerDistinguishesReelsShortsTikTokAndPreservesInstagramDirectInbox() {
        val igReelsRoot = buildRootWithChildId(
            "com.instagram.android",
            "com.instagram.android:id/clips_video_container",
            "Reels"
        )
        val igReels = ReelBlocker.detectShortVideoSurface(
            context, "com.instagram.android", "com.instagram.mainactivity.InstagramMainActivity", igReelsRoot
        )
        assertTrue(igReels.detected)
        assertEquals("Instagram", igReels.platform)

        val igDmRoot = buildRootWithChildId(
            "com.instagram.android",
            "com.instagram.android:id/direct_thread_composer",
            "Message..."
        )
        val igDm = ReelBlocker.detectShortVideoSurface(
            context, "com.instagram.android", "com.instagram.mainactivity.InstagramMainActivity", igDmRoot
        )
        assertFalse("Instagram Direct Messaging inbox must stay open", igDm.detected)

        val ytShortsRoot = buildRootWithChildId(
            "com.google.android.youtube",
            "com.google.android.youtube:id/reel_watch_player",
            "Shorts"
        )
        val ytShorts = ReelBlocker.detectShortVideoSurface(
            context, "com.google.android.youtube", "com.google.android.apps.youtube.app.watchwhile.WatchWhileActivity", ytShortsRoot
        )
        assertTrue(ytShorts.detected)
        assertEquals("YouTube", ytShorts.platform)

        val tiktok = ReelBlocker.detectShortVideoSurface(
            context, "com.zhiliaoapp.musically", "com.ss.android.ugc.aweme.main.MainActivity", null
        )
        assertTrue(tiktok.detected)
        assertEquals("TikTok", tiktok.platform)

        assertTrue(ReelBlocker.isShortVideoUrl("https://www.youtube.com/shorts/abc123"))
        assertFalse(ReelBlocker.isShortVideoUrl("https://www.youtube.com/watch?v=abc123"))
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
    fun multiDayReelsTrendRelaxesAfterUsageDropAndReelHandlerRedirectsWithoutBlockingWholeApp() = runBlocking {
        val dayMs = 86_400_000L
        val baseMs = 1_760_000_000_000L
        val dao = LifeMonitorDatabase.getInstance(context).inAppActivityDailyDao()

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
                    subActivity = "REELS",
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
            it.targetPackage == "com.instagram.android" && it.subActivity == "REELS"
        }
        assertTrue("Expected ACTIVITY_BACK_BLOCK for multi-day rising Reels", reelsRule != null && reelsRule.interventionType == "ACTIVITY_BACK_BLOCK")

        // ReelActionHandler redirects away from Reels while AppBlocker keeps Instagram overall allowed
        val igReelsRoot = buildRootWithChildId("com.instagram.android", "com.instagram.android:id/clips_video_container")
        val detection = ReelBlocker.detectShortVideoSurface(context, "com.instagram.android", "MainActivity", igReelsRoot, evalNow)
        assertTrue(detection.detected)

        val backCalls = AtomicInteger(0)
        val handled = ReelActionHandler.handleDetection(
            context = context,
            packageName = "com.instagram.android",
            rootNode = igReelsRoot,
            detection = detection,
            performBack = { backCalls.incrementAndGet() },
            performHome = {},
            nowMs = evalNow + 2_000L
        )
        assertTrue(handled)
        assertTrue(backCalls.get() >= 1)
        assertFalse(AppBlocker.evaluateApp(context, "com.instagram.android", evalNow).blocked)

        // Sustained drop across days 6 & 7 automatically relaxes the trend
        listOf(10L, 8L).forEachIndexed { offset, m ->
            val t = baseMs + (6 + offset) * dayMs
            val dKey = LifeMonitorPreferences.dateKey(t)
            dao.upsert(
                InAppActivityDailyEntity(
                    id = "$dKey|com.instagram.android|REELS",
                    dateKey = dKey,
                    packageName = "com.instagram.android",
                    appLabel = "Instagram",
                    subActivity = "REELS",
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
        assertFalse(reportAfter.activeInterventions.any { it.targetPackage == "com.instagram.android" && it.subActivity == "REELS" })
    }

    @Test
    fun wholeAppMessengerOveruseAndGuardianBlockEnforcesAppRestrict() = runBlocking {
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
        val rule = report.activeInterventions.firstOrNull {
            it.targetPackage == "com.facebook.orca" && (it.subActivity == "ALL_APP" || it.subActivity == "ALL")
        }
        assertTrue("Expected FULL_APP_RESTRICT for sustained Messenger overuse", rule != null && rule.interventionType == "FULL_APP_RESTRICT")

        GuardianRepository.getInstance(context).blockApp(
            packageName = "com.facebook.orca",
            appLabel = "Messenger",
            reason = rule!!.reason
        )
        val decision = AppBlocker.evaluateApp(context, "com.facebook.orca", nowMs = baseMs + 4 * dayMs + 4_000_000L)
        assertTrue(decision.blocked)
        assertEquals("MANUAL_RULE", decision.source)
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
