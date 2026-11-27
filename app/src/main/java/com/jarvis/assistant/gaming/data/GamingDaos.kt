package com.jarvis.assistant.gaming.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface GameProfileDao {
    @Query("SELECT * FROM game_profiles ORDER BY updatedAtMs DESC")
    fun observeAll(): Flow<List<GameProfileEntity>>

    @Query("SELECT * FROM game_profiles ORDER BY updatedAtMs DESC")
    suspend fun getAll(): List<GameProfileEntity>

    @Query("SELECT * FROM game_profiles WHERE packageName = :pkg LIMIT 1")
    suspend fun getByPackage(pkg: String): GameProfileEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(profile: GameProfileEntity)

    @Query("DELETE FROM game_profiles WHERE packageName = :pkg")
    suspend fun delete(pkg: String)
}

@Dao
interface GamingSessionDao {
    @Query("SELECT * FROM gaming_sessions ORDER BY startTimeMs DESC LIMIT :limit")
    fun observeRecent(limit: Int = 100): Flow<List<GamingSessionEntity>>

    @Query("SELECT * FROM gaming_sessions ORDER BY startTimeMs DESC")
    suspend fun getAll(): List<GamingSessionEntity>

    @Query("SELECT * FROM gaming_sessions WHERE sessionId = :id LIMIT 1")
    suspend fun getById(id: String): GamingSessionEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(session: GamingSessionEntity)

    @Query("DELETE FROM gaming_sessions")
    suspend fun clearAll()
}

@Dao
interface ActivityLogDao {
    @Query("SELECT * FROM gaming_activity_logs ORDER BY timestampMs DESC LIMIT :limit")
    fun observeRecent(limit: Int = 250): Flow<List<ActivityLogEntity>>

    @Query("SELECT * FROM gaming_activity_logs ORDER BY timestampMs DESC LIMIT :limit")
    suspend fun getRecent(limit: Int = 250): List<ActivityLogEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(log: ActivityLogEntity)

    @Query("DELETE FROM gaming_activity_logs")
    suspend fun clearAll()
}

@Dao
interface ThermalEventDao {
    @Query("SELECT * FROM thermal_events ORDER BY timestampMs DESC LIMIT :limit")
    fun observeRecent(limit: Int = 200): Flow<List<ThermalEventEntity>>

    @Query("SELECT * FROM thermal_events ORDER BY timestampMs DESC LIMIT :limit")
    suspend fun getRecent(limit: Int = 200): List<ThermalEventEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(event: ThermalEventEntity)

    @Query("DELETE FROM thermal_events")
    suspend fun clearAll()
}

@Dao
interface FrozenAppStateDao {
    @Query("SELECT * FROM frozen_app_states ORDER BY frozenAtMs DESC")
    fun observeAll(): Flow<List<FrozenAppStateEntity>>

    @Query("SELECT * FROM frozen_app_states WHERE status = 'FROZEN'")
    suspend fun getCurrentlyFrozen(): List<FrozenAppStateEntity>

    @Query("SELECT * FROM frozen_app_states")
    suspend fun getAll(): List<FrozenAppStateEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(items: List<FrozenAppStateEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: FrozenAppStateEntity)

    @Query("DELETE FROM frozen_app_states WHERE packageName = :pkg")
    suspend fun delete(pkg: String)

    @Query("UPDATE frozen_app_states SET status = 'RESTORED' WHERE status = 'FROZEN'")
    suspend fun markAllRestored()
}
