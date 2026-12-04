package com.arkitak.guardian.data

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

@Entity(tableName = "guardian_app_rules")
data class AppBlockRuleEntity(
    @PrimaryKey val packageName: String,
    val appLabel: String,
    val category: String = GuardianAppCategory.SOCIAL_MEDIA.name,
    val isBlocked: Boolean = false,
    val blockedUntilMs: Long = 0L, // 0 = permanent until removed
    val dailyLimitMinutes: Int = 0, // 0 = no quota
    val launchLimitPerDay: Int = 0, // 0 = unlimited launches
    val cooldownSeconds: Int = 0,
    val scheduleStartMinute: Int = -1,
    val scheduleEndMinute: Int = -1,
    val scheduleDaysCsv: String = "",
    val strictLocked: Boolean = false,
    val unbypassableUntilMs: Long = 0L, // > now means cannot be unblocked until expiry
    val addictionLocked: Boolean = false,
    val lockReasonType: String = "",
    val reason: String = "",
    val updatedAtMs: Long = System.currentTimeMillis()
)

@Entity(tableName = "guardian_app_allowlist")
data class AppAllowlistEntity(
    @PrimaryKey val packageName: String,
    val appLabel: String,
    val isPermanent: Boolean = true,
    val expiresAtMs: Long = 0L,
    val reason: String = ""
)

@Entity(tableName = "guardian_website_rules")
data class WebsiteRuleEntity(
    @PrimaryKey val domain: String,
    val category: String = "custom",
    val isAllowlist: Boolean = false,
    val packId: String = "custom",
    val isEnabled: Boolean = true,
    val createdAtMs: Long = System.currentTimeMillis()
)

@Entity(tableName = "guardian_keyword_rules")
data class KeywordRuleEntity(
    @PrimaryKey val keyword: String,
    val packId: String = "custom",
    val isEnabled: Boolean = true,
    val createdAtMs: Long = System.currentTimeMillis()
)

@Entity(tableName = "guardian_schedules")
data class ScheduleRuleEntity(
    @PrimaryKey val id: String,
    val title: String,
    val domainType: String, // APP, WEBSITE, KEYWORD, REELS, FOCUS_MODE
    val targetsCsv: String = "",
    val ruleType: String = ScheduleRuleType.BLOCK.name, // BLOCK or CHEAT
    val recurrence: String = ScheduleRecurrence.DAILY.name, // DAILY, WEEKLY, ALWAYS, HOURLY
    val startMinute: Int = 540, // 09:00
    val endMinute: Int = 1020,  // 17:00
    val selectedDaysCsv: String = "1,2,3,4,5,6,7",
    val durationMinutes: Int = 60,
    val activeUntilMs: Long = 0L,
    val isEnabled: Boolean = true,
    val focusProfile: String = "POMODORO_25",
    val isStrict: Boolean = false,
    val createdAtMs: Long = System.currentTimeMillis()
)

@Entity(tableName = "guardian_focus_sessions")
data class FocusSessionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val profileName: String,
    val durationMinutes: Int,
    val breakMinutes: Int,
    val startedAtMs: Long,
    val endedAtMs: Long,
    val completed: Boolean,
    val isStrict: Boolean,
    val notes: String = ""
)

@Entity(tableName = "guardian_strike_events")
data class StrikeEventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val dateKey: String,
    val timestampMs: Long,
    val thresholdPercent: Int,
    val dailyUsageMinutes: Int,
    val limitMinutes: Int,
    val actionTaken: String,
    val categoriesRestrictedCsv: String,
    val reason: String
)

@Entity(tableName = "guardian_audit_logs")
data class BlockingAuditEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val dateKey: String,
    val timestampMs: Long,
    val domainType: String, // APP, REELS, WEBSITE, KEYWORD, FOCUS_MODE, STRIKE_MODE, AGENT_TOOL, SECURITY
    val target: String,
    val action: String,
    val source: String, // ACCESSIBILITY, DNS_VPN, AGENT_TOOL, SCHEDULER, UI
    val details: String = ""
)

@Dao
interface GuardianAppRuleDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(rule: AppBlockRuleEntity)

    @Query("SELECT * FROM guardian_app_rules ORDER BY appLabel ASC")
    fun observeAll(): Flow<List<AppBlockRuleEntity>>

    @Query("SELECT * FROM guardian_app_rules ORDER BY appLabel ASC")
    suspend fun getAll(): List<AppBlockRuleEntity>

    @Query("SELECT * FROM guardian_app_rules WHERE packageName = :pkg LIMIT 1")
    suspend fun getByPackage(pkg: String): AppBlockRuleEntity?

    @Query("DELETE FROM guardian_app_rules WHERE packageName = :pkg")
    suspend fun deleteByPackage(pkg: String)

    @Query("DELETE FROM guardian_app_rules")
    suspend fun clearAll()
}

@Dao
interface GuardianAllowlistDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: AppAllowlistEntity)

    @Query("SELECT * FROM guardian_app_allowlist ORDER BY appLabel ASC")
    fun observeAll(): Flow<List<AppAllowlistEntity>>

    @Query("SELECT * FROM guardian_app_allowlist")
    suspend fun getAll(): List<AppAllowlistEntity>

    @Query("DELETE FROM guardian_app_allowlist WHERE packageName = :pkg")
    suspend fun deleteByPackage(pkg: String)

    @Query("DELETE FROM guardian_app_allowlist")
    suspend fun clearAll()
}

@Dao
interface GuardianWebsiteRuleDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(rule: WebsiteRuleEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(rules: List<WebsiteRuleEntity>)

    @Query("SELECT * FROM guardian_website_rules ORDER BY domain ASC")
    fun observeAll(): Flow<List<WebsiteRuleEntity>>

    @Query("SELECT * FROM guardian_website_rules ORDER BY domain ASC")
    suspend fun getAll(): List<WebsiteRuleEntity>

    @Query("DELETE FROM guardian_website_rules WHERE domain = :domain")
    suspend fun deleteByDomain(domain: String)

    @Query("DELETE FROM guardian_website_rules WHERE packId = :packId")
    suspend fun deleteByPack(packId: String)

    @Query("DELETE FROM guardian_website_rules")
    suspend fun clearAll()
}

@Dao
interface GuardianKeywordRuleDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(rule: KeywordRuleEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(rules: List<KeywordRuleEntity>)

    @Query("SELECT * FROM guardian_keyword_rules ORDER BY keyword ASC")
    fun observeAll(): Flow<List<KeywordRuleEntity>>

    @Query("SELECT * FROM guardian_keyword_rules ORDER BY keyword ASC")
    suspend fun getAll(): List<KeywordRuleEntity>

    @Query("DELETE FROM guardian_keyword_rules WHERE keyword = :keyword")
    suspend fun deleteByKeyword(keyword: String)

    @Query("DELETE FROM guardian_keyword_rules")
    suspend fun clearAll()
}

@Dao
interface GuardianScheduleDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(rule: ScheduleRuleEntity)

    @Query("SELECT * FROM guardian_schedules ORDER BY startMinute ASC")
    fun observeAll(): Flow<List<ScheduleRuleEntity>>

    @Query("SELECT * FROM guardian_schedules ORDER BY startMinute ASC")
    suspend fun getAll(): List<ScheduleRuleEntity>

    @Query("SELECT * FROM guardian_schedules WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): ScheduleRuleEntity?

    @Query("DELETE FROM guardian_schedules WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM guardian_schedules")
    suspend fun clearAll()
}

@Dao
interface GuardianFocusSessionDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(session: FocusSessionEntity): Long

    @Query("SELECT * FROM guardian_focus_sessions ORDER BY startedAtMs DESC LIMIT :limit")
    fun observeRecent(limit: Int = 50): Flow<List<FocusSessionEntity>>

    @Query("SELECT * FROM guardian_focus_sessions ORDER BY startedAtMs DESC LIMIT :limit")
    suspend fun getRecent(limit: Int = 50): List<FocusSessionEntity>

    @Query("DELETE FROM guardian_focus_sessions")
    suspend fun clearAll()
}

@Dao
interface GuardianStrikeEventDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(event: StrikeEventEntity): Long

    @Query("SELECT * FROM guardian_strike_events ORDER BY timestampMs DESC LIMIT :limit")
    fun observeRecent(limit: Int = 50): Flow<List<StrikeEventEntity>>

    @Query("SELECT * FROM guardian_strike_events ORDER BY timestampMs DESC LIMIT :limit")
    suspend fun getRecent(limit: Int = 50): List<StrikeEventEntity>

    @Query("SELECT * FROM guardian_strike_events WHERE dateKey = :dateKey ORDER BY timestampMs DESC")
    suspend fun getForDate(dateKey: String): List<StrikeEventEntity>

    @Query("DELETE FROM guardian_strike_events")
    suspend fun clearAll()
}

@Dao
interface GuardianAuditDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entry: BlockingAuditEntity): Long

    @Query("SELECT * FROM guardian_audit_logs WHERE dateKey = :dateKey ORDER BY timestampMs DESC")
    suspend fun getForDate(dateKey: String): List<BlockingAuditEntity>

    @Query("SELECT * FROM guardian_audit_logs ORDER BY timestampMs DESC LIMIT :limit")
    fun observeRecent(limit: Int = 100): Flow<List<BlockingAuditEntity>>

    @Query("SELECT * FROM guardian_audit_logs ORDER BY timestampMs DESC LIMIT :limit")
    suspend fun getRecent(limit: Int = 100): List<BlockingAuditEntity>

    @Query("SELECT COUNT(*) FROM guardian_audit_logs WHERE dateKey = :dateKey AND domainType IN ('APP', 'WEBSITE', 'KEYWORD', 'REELS', 'STRIKE_MODE')")
    suspend fun countInterceptionsForDate(dateKey: String): Int

    @Query("DELETE FROM guardian_audit_logs")
    suspend fun clearAll()
}

@Database(
    entities = [
        AppBlockRuleEntity::class,
        AppAllowlistEntity::class,
        WebsiteRuleEntity::class,
        KeywordRuleEntity::class,
        ScheduleRuleEntity::class,
        FocusSessionEntity::class,
        StrikeEventEntity::class,
        BlockingAuditEntity::class
    ],
    version = 2,
    exportSchema = false
)
abstract class GuardianDatabase : RoomDatabase() {
    abstract fun appRuleDao(): GuardianAppRuleDao
    abstract fun allowlistDao(): GuardianAllowlistDao
    abstract fun websiteRuleDao(): GuardianWebsiteRuleDao
    abstract fun keywordRuleDao(): GuardianKeywordRuleDao
    abstract fun scheduleDao(): GuardianScheduleDao
    abstract fun focusSessionDao(): GuardianFocusSessionDao
    abstract fun strikeEventDao(): GuardianStrikeEventDao
    abstract fun auditDao(): GuardianAuditDao

    companion object {
        private const val DB_NAME = "arkitak_guardian.db"

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE guardian_app_rules ADD COLUMN unbypassableUntilMs INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE guardian_app_rules ADD COLUMN addictionLocked INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE guardian_app_rules ADD COLUMN lockReasonType TEXT NOT NULL DEFAULT ''")
            }
        }

        @Volatile
        private var instance: GuardianDatabase? = null

        fun getInstance(context: Context): GuardianDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    GuardianDatabase::class.java,
                    DB_NAME
                ).addMigrations(MIGRATION_1_2)
                    .allowMainThreadQueries()
                    .build()
                    .also { instance = it }
            }
        }

        internal fun closeAndResetForTest() {
            synchronized(this) {
                runCatching { instance?.close() }
                instance = null
            }
        }
    }
}
