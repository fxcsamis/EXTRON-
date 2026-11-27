package com.jarvis.assistant.gaming.data

import android.content.Context
import kotlinx.coroutines.flow.Flow

class GamingRepository(context: Context) {
    private val db = GamingDatabase.getInstance(context.applicationContext)
    private val profileDao = db.gameProfileDao()
    private val sessionDao = db.gamingSessionDao()
    private val logDao = db.activityLogDao()
    private val thermalDao = db.thermalEventDao()
    private val frozenDao = db.frozenAppStateDao()

    fun observeProfiles(): Flow<List<GameProfileEntity>> = profileDao.observeAll()
    suspend fun getProfiles(): List<GameProfileEntity> = profileDao.getAll()
    suspend fun getProfile(pkg: String): GameProfileEntity? = profileDao.getByPackage(pkg)
    suspend fun saveProfile(profile: GameProfileEntity) = profileDao.upsert(profile)
    suspend fun deleteProfile(pkg: String) = profileDao.delete(pkg)

    fun observeSessions(limit: Int = 100): Flow<List<GamingSessionEntity>> = sessionDao.observeRecent(limit)
    suspend fun getAllSessions(): List<GamingSessionEntity> = sessionDao.getAll()
    suspend fun getSessionById(id: String): GamingSessionEntity? = sessionDao.getById(id)
    suspend fun saveSession(session: GamingSessionEntity) = sessionDao.upsert(session)
    suspend fun clearSessions() = sessionDao.clearAll()

    fun observeActivityLogs(limit: Int = 250): Flow<List<ActivityLogEntity>> = logDao.observeRecent(limit)
    suspend fun getRecentLogs(limit: Int = 250): List<ActivityLogEntity> = logDao.getRecent(limit)
    suspend fun addLog(
        category: String,
        title: String,
        detail: String,
        success: Boolean,
        privilegeMode: String
    ) {
        logDao.insert(
            ActivityLogEntity(
                category = category,
                title = title,
                detail = detail,
                success = success,
                privilegeMode = privilegeMode
            )
        )
    }

    suspend fun clearActivityLogs() = logDao.clearAll()

    fun observeThermalEvents(limit: Int = 200): Flow<List<ThermalEventEntity>> = thermalDao.observeRecent(limit)
    suspend fun getThermalEvents(limit: Int = 200): List<ThermalEventEntity> = thermalDao.getRecent(limit)
    suspend fun addThermalEvent(event: ThermalEventEntity) = thermalDao.insert(event)
    suspend fun clearThermalEvents() = thermalDao.clearAll()

    fun observeFrozenApps(): Flow<List<FrozenAppStateEntity>> = frozenDao.observeAll()
    suspend fun getCurrentlyFrozenApps(): List<FrozenAppStateEntity> = frozenDao.getCurrentlyFrozen()
    suspend fun getAllFrozenRecords(): List<FrozenAppStateEntity> = frozenDao.getAll()
    suspend fun upsertFrozenStates(items: List<FrozenAppStateEntity>) = frozenDao.upsertAll(items)
    suspend fun upsertFrozenState(item: FrozenAppStateEntity) = frozenDao.upsert(item)
    suspend fun markAllFrozenRestored() = frozenDao.markAllRestored()

    companion object {
        @Volatile
        private var instance: GamingRepository? = null

        fun getInstance(context: Context): GamingRepository =
            instance ?: synchronized(this) {
                instance ?: GamingRepository(context.applicationContext).also { instance = it }
            }
    }
}
