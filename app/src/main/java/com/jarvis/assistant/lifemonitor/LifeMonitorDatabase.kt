package com.jarvis.assistant.lifemonitor

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "activity_sessions")
data class ActivitySessionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val dateKey: String,
    val packageName: String,
    val appLabel: String,
    val category: String,
    val startTimeMs: Long,
    val endTimeMs: Long,
    val durationMs: Long,
    val hourOfDay: Int,
    val isNightUsage: Boolean
)

@Entity(tableName = "daily_sleep_summaries")
data class DailySleepSummaryEntity(
    @PrimaryKey val dateKey: String,
    val estimatedBedtimeMs: Long,
    val estimatedSleepStartMs: Long,
    val estimatedWakeupMs: Long,
    val firstPhoneUnlockMs: Long,
    val lastScreenOffMs: Long,
    val totalScreenTimeMs: Long,
    val nightScreenTimeMs: Long,
    val socialMinutes: Int,
    val reelsMinutes: Int,
    val gamingMinutes: Int,
    val studyMinutes: Int,
    val peakHour: Int,
    val topAppsJson: String,
    val routineDriftMinutes: Int,
    val consistencyScore: Int,
    val confidenceLevel: String,
    val confidenceReason: String,
    val morningGreeted: Boolean,
    val morningGreetingText: String,
    val updatedAtMs: Long
)

@Entity(tableName = "routine_tasks")
data class RoutineTaskEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val title: String,
    val category: String, // SLEEP, STUDY, ENGLISH, CLASS, OFFICE, BREAK, GENERAL
    val startMinuteOfDay: Int,
    val durationMinutes: Int,
    val reminderLeadMinutes: Int = 10,
    val daysOfWeekCsv: String = "1,2,3,4,5,6,7", // Calendar.SUNDAY..SATURDAY
    val enabled: Boolean = true,
    val autoFocusMode: String = "NONE", // NONE, CLASS, OFFICE, PANIC_FOCUS
    val lastCompletedDateKey: String = "",
    val lastMissedDateKey: String = "",
    val missCount: Int = 0,
    val completedCount: Int = 0,
    val rescheduledMinuteOfDay: Int = -1,
    val missReason: String = "",
    val createdAtMs: Long = System.currentTimeMillis()
)

@Entity(tableName = "english_word_progress")
data class EnglishWordProgressEntity(
    @PrimaryKey val word: String,
    val bengaliMeaning: String,
    val pronunciationBn: String,
    val exampleSentence: String,
    val exampleMeaningBn: String,
    val learnedDateKey: String,
    val reviewedCount: Int = 0,
    val quizCorrectCount: Int = 0,
    val quizAttemptCount: Int = 0,
    val lastReviewedAtMs: Long = System.currentTimeMillis(),
    val masteryLevel: Int = 1 // 1..5
)

@Entity(tableName = "discipline_events")
data class DisciplineEventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val timestampMs: Long,
    val dateKey: String,
    val eventType: String,
    val title: String,
    val details: String,
    val reason: String = "",
    val focusMinutes: Int = 0,
    val distractionBlockedCount: Int = 0
)

@Dao
interface ActivitySessionDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(sessions: List<ActivitySessionEntity>)

    @Query("SELECT * FROM activity_sessions WHERE dateKey = :dateKey ORDER BY durationMs DESC")
    suspend fun getForDate(dateKey: String): List<ActivitySessionEntity>

    @Query("SELECT * FROM activity_sessions WHERE dateKey >= :fromDateKey ORDER BY dateKey ASC, durationMs DESC")
    suspend fun getFromDate(fromDateKey: String): List<ActivitySessionEntity>

    @Query("SELECT * FROM activity_sessions WHERE dateKey = :dateKey ORDER BY durationMs DESC")
    fun observeForDate(dateKey: String): Flow<List<ActivitySessionEntity>>

    @Query("DELETE FROM activity_sessions WHERE dateKey = :dateKey")
    suspend fun deleteForDate(dateKey: String)

    @Query("DELETE FROM activity_sessions")
    suspend fun clearAll()
}

@Dao
interface DailySleepSummaryDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(summary: DailySleepSummaryEntity)

    @Query("SELECT * FROM daily_sleep_summaries WHERE dateKey = :dateKey LIMIT 1")
    suspend fun getByDate(dateKey: String): DailySleepSummaryEntity?

    @Query("SELECT * FROM daily_sleep_summaries WHERE dateKey = :dateKey LIMIT 1")
    fun observeByDate(dateKey: String): Flow<DailySleepSummaryEntity?>

    @Query("SELECT * FROM daily_sleep_summaries ORDER BY dateKey DESC LIMIT :limit")
    suspend fun getRecent(limit: Int = 14): List<DailySleepSummaryEntity>

    @Query("DELETE FROM daily_sleep_summaries")
    suspend fun clearAll()
}

@Dao
interface RoutineTaskDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(task: RoutineTaskEntity): Long

    @Query("SELECT * FROM routine_tasks ORDER BY startMinuteOfDay ASC")
    suspend fun getAll(): List<RoutineTaskEntity>

    @Query("SELECT * FROM routine_tasks ORDER BY startMinuteOfDay ASC")
    fun observeAll(): Flow<List<RoutineTaskEntity>>

    @Query("SELECT * FROM routine_tasks WHERE id = :id LIMIT 1")
    suspend fun getById(id: Long): RoutineTaskEntity?

    @Query("DELETE FROM routine_tasks WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM routine_tasks")
    suspend fun clearAll()
}

@Dao
interface EnglishWordDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(words: List<EnglishWordProgressEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(word: EnglishWordProgressEntity)

    @Query("SELECT * FROM english_word_progress ORDER BY lastReviewedAtMs DESC")
    suspend fun getAll(): List<EnglishWordProgressEntity>

    @Query("SELECT * FROM english_word_progress WHERE learnedDateKey = :dateKey ORDER BY word ASC")
    suspend fun getByDate(dateKey: String): List<EnglishWordProgressEntity>

    @Query("SELECT * FROM english_word_progress WHERE word = :word LIMIT 1")
    suspend fun getByWord(word: String): EnglishWordProgressEntity?

    @Query("DELETE FROM english_word_progress")
    suspend fun clearAll()
}

@Dao
interface DisciplineEventDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(event: DisciplineEventEntity): Long

    @Query("SELECT * FROM discipline_events WHERE dateKey = :dateKey ORDER BY timestampMs DESC")
    suspend fun getForDate(dateKey: String): List<DisciplineEventEntity>

    @Query("SELECT * FROM discipline_events ORDER BY timestampMs DESC LIMIT :limit")
    suspend fun getRecent(limit: Int = 50): List<DisciplineEventEntity>

    @Query("DELETE FROM discipline_events")
    suspend fun clearAll()
}

@Entity(tableName = "in_app_activity_daily")
data class InAppActivityDailyEntity(
    @PrimaryKey val id: String, // "$dateKey|$packageName|$subActivity"
    val dateKey: String,
    val packageName: String,
    val appLabel: String,
    val subActivity: String, // REELS, STORIES, SHORTS, FEED, EXPLORE, MESSAGING, CALLS, VIDEO_WATCH, GAMEPLAY, STUDY, GENERAL
    val durationMs: Long,
    val nightDurationMs: Long,
    val sessionCount: Int,
    val blockedBounceCount: Int = 0,
    val updatedAtMs: Long = System.currentTimeMillis()
)

@Entity(tableName = "behavioral_interventions")
data class BehavioralInterventionEntity(
    @PrimaryKey val id: String, // "$targetPackage|$subActivity"
    val targetPackage: String,
    val targetLabel: String,
    val subActivity: String, // REELS, STORIES, SHORTS, FEED, MESSAGING, ALL
    val interventionType: String, // NONE, NUDGE, ACTIVITY_BACK_BLOCK, FULL_APP_RESTRICT
    val status: String, // OBSERVING, ACTIVE, RELAXED, ESCALATED, DISMISSED
    val windowDaysAnalyzed: Int,
    val baselineAvgMinutes: Double,
    val recentAvgMinutes: Double,
    val trendSlopePercent: Double,
    val currentAvgMinutesAfter: Double = 0.0,
    val reason: String,
    val createdAtMs: Long,
    val lastEvaluatedMs: Long,
    val nextEvaluationMs: Long
)

@Dao
interface InAppActivityDailyDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: InAppActivityDailyEntity)

    @Query("SELECT * FROM in_app_activity_daily WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): InAppActivityDailyEntity?

    @Query("SELECT * FROM in_app_activity_daily WHERE dateKey = :dateKey ORDER BY durationMs DESC")
    suspend fun getForDate(dateKey: String): List<InAppActivityDailyEntity>

    @Query("SELECT * FROM in_app_activity_daily WHERE dateKey >= :fromDateKey ORDER BY dateKey ASC, durationMs DESC")
    suspend fun getFromDate(fromDateKey: String): List<InAppActivityDailyEntity>

    @Query("SELECT * FROM in_app_activity_daily ORDER BY dateKey DESC, durationMs DESC")
    suspend fun getAll(): List<InAppActivityDailyEntity>

    @Query("DELETE FROM in_app_activity_daily")
    suspend fun clearAll()
}

@Dao
interface BehavioralInterventionDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: BehavioralInterventionEntity)

    @Query("SELECT * FROM behavioral_interventions WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): BehavioralInterventionEntity?

    @Query("SELECT * FROM behavioral_interventions ORDER BY lastEvaluatedMs DESC")
    suspend fun getAll(): List<BehavioralInterventionEntity>

    @Query("SELECT * FROM behavioral_interventions WHERE status IN ('ACTIVE', 'ESCALATED') ORDER BY lastEvaluatedMs DESC")
    suspend fun getActive(): List<BehavioralInterventionEntity>

    @Query("SELECT * FROM behavioral_interventions WHERE targetPackage = :pkg")
    suspend fun getForPackage(pkg: String): List<BehavioralInterventionEntity>

    @Query("DELETE FROM behavioral_interventions")
    suspend fun clearAll()
}

@Database(
    entities = [
        ActivitySessionEntity::class,
        DailySleepSummaryEntity::class,
        RoutineTaskEntity::class,
        EnglishWordProgressEntity::class,
        DisciplineEventEntity::class,
        InAppActivityDailyEntity::class,
        BehavioralInterventionEntity::class
    ],
    version = 2,
    exportSchema = false
)
abstract class LifeMonitorDatabase : RoomDatabase() {
    abstract fun activitySessionDao(): ActivitySessionDao
    abstract fun dailySleepSummaryDao(): DailySleepSummaryDao
    abstract fun routineTaskDao(): RoutineTaskDao
    abstract fun englishWordDao(): EnglishWordDao
    abstract fun disciplineEventDao(): DisciplineEventDao
    abstract fun inAppActivityDailyDao(): InAppActivityDailyDao
    abstract fun behavioralInterventionDao(): BehavioralInterventionDao

    companion object {
        private const val DB_NAME = "arkitak_life_monitor.db"

        val MIGRATION_1_2: Migration = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `in_app_activity_daily` (
                        `id` TEXT NOT NULL,
                        `dateKey` TEXT NOT NULL,
                        `packageName` TEXT NOT NULL,
                        `appLabel` TEXT NOT NULL,
                        `subActivity` TEXT NOT NULL,
                        `durationMs` INTEGER NOT NULL,
                        `nightDurationMs` INTEGER NOT NULL,
                        `sessionCount` INTEGER NOT NULL,
                        `blockedBounceCount` INTEGER NOT NULL,
                        `updatedAtMs` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `behavioral_interventions` (
                        `id` TEXT NOT NULL,
                        `targetPackage` TEXT NOT NULL,
                        `targetLabel` TEXT NOT NULL,
                        `subActivity` TEXT NOT NULL,
                        `interventionType` TEXT NOT NULL,
                        `status` TEXT NOT NULL,
                        `windowDaysAnalyzed` INTEGER NOT NULL,
                        `baselineAvgMinutes` REAL NOT NULL,
                        `recentAvgMinutes` REAL NOT NULL,
                        `trendSlopePercent` REAL NOT NULL,
                        `currentAvgMinutesAfter` REAL NOT NULL,
                        `reason` TEXT NOT NULL,
                        `createdAtMs` INTEGER NOT NULL,
                        `lastEvaluatedMs` INTEGER NOT NULL,
                        `nextEvaluationMs` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )
            }
        }

        @Volatile
        private var instance: LifeMonitorDatabase? = null

        fun getInstance(context: Context): LifeMonitorDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    LifeMonitorDatabase::class.java,
                    DB_NAME
                )
                    .addMigrations(MIGRATION_1_2)
                    .build()
                    .also { instance = it }
            }
        }

        internal suspend fun wipeAllLocalData(context: Context) {
            val db = getInstance(context)
            db.activitySessionDao().clearAll()
            db.dailySleepSummaryDao().clearAll()
            db.routineTaskDao().clearAll()
            db.englishWordDao().clearAll()
            db.disciplineEventDao().clearAll()
            db.inAppActivityDailyDao().clearAll()
            db.behavioralInterventionDao().clearAll()
            LifeMonitorPreferences.clearAllPreferences(context)
        }
    }
}
