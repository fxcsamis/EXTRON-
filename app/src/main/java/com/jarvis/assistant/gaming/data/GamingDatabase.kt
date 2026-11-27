package com.jarvis.assistant.gaming.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [
        GameProfileEntity::class,
        GamingSessionEntity::class,
        ActivityLogEntity::class,
        ThermalEventEntity::class,
        FrozenAppStateEntity::class
    ],
    version = 1,
    exportSchema = false
)
abstract class GamingDatabase : RoomDatabase() {
    abstract fun gameProfileDao(): GameProfileDao
    abstract fun gamingSessionDao(): GamingSessionDao
    abstract fun activityLogDao(): ActivityLogDao
    abstract fun thermalEventDao(): ThermalEventDao
    abstract fun frozenAppStateDao(): FrozenAppStateDao

    companion object {
        private const val DATABASE_NAME = "arkitak_gaming.db"

        @Volatile
        private var instance: GamingDatabase? = null

        fun getInstance(context: Context): GamingDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    GamingDatabase::class.java,
                    DATABASE_NAME
                ).build().also { instance = it }
            }
    }
}
