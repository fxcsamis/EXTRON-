package com.jarvis.assistant.automation.scheduler

import android.content.Context
import android.util.Log
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.jarvis.assistant.data.memory.MemoryDatabase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScheduledTaskInstrumentedTest {

    private lateinit var context: Context
    private lateinit var db: MemoryDatabase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        val wmConfig = Configuration.Builder()
            .setMinimumLoggingLevel(Log.DEBUG)
            .setExecutor(SynchronousExecutor())
            .build()
        WorkManagerTestInitHelper.initializeTestWorkManager(context, wmConfig)

        db = Room.inMemoryDatabaseBuilder(context, MemoryDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        ScheduledTaskManager.daoProvider = { db.scheduledTaskDao() }
        ScheduledTaskManager.workManagerProvider = { WorkManager.getInstance(context) }
        ScheduledTaskWorker.daoProvider = { db.scheduledTaskDao() }
        ScheduledTaskWorker.executionHook = { _, task -> "Executed ${task.title}" }
    }

    @After
    fun tearDown() {
        ScheduledTaskManager.resetForTest()
        ScheduledTaskWorker.resetForTest()
        db.close()
    }

    @Test
    fun workManagerTestDriverExecutesWorkerUpdatesRoomAndReschedulesNextRun() = runBlocking {
        val (created, workId) = ScheduledTaskManager.scheduleTask(
            ctx = context,
            title = "Emulator Cron Job",
            promptOrCommand = "Check daily telemetry",
            scheduleSpec = "every 15 minutes",
            deliverViaTelegram = false
        ).getOrThrow()

        assertEquals(ScheduledTaskEntity.STATUS_ACTIVE, created.status)
        assertEquals(0, created.runCount)

        val testDriver = WorkManagerTestInitHelper.getTestDriver(context)
        assertNotNull(testDriver)

        val wm = WorkManager.getInstance(context)
        assertEquals(WorkInfo.State.ENQUEUED, wm.getWorkInfoById(workId).get().state)

        // Trigger the initial delay on real Android WorkManager engine inside emulator.
        // ScheduledTaskWorker is a CoroutineWorker (runs doWork() on Dispatchers.Default), so await terminal state.
        testDriver!!.setInitialDelayMet(workId)

        var finishedInfo = wm.getWorkInfoById(workId).get()
        val finishDeadlineMs = System.currentTimeMillis() + 10_000L
        while (!finishedInfo.state.isFinished && System.currentTimeMillis() < finishDeadlineMs) {
            kotlinx.coroutines.delay(50L)
            finishedInfo = wm.getWorkInfoById(workId).get()
        }
        assertEquals(WorkInfo.State.SUCCEEDED, finishedInfo.state)

        val afterRun = db.scheduledTaskDao().getById(created.id)
        assertNotNull(afterRun)
        assertEquals(1, afterRun!!.runCount)
        assertTrue(afterRun.lastRunAtMs > 0L)
        assertTrue(afterRun.lastStatus.startsWith("OK:"))
        assertEquals(ScheduledTaskEntity.STATUS_ACTIVE, afterRun.status)
        assertTrue(afterRun.nextRunAtMs > afterRun.lastRunAtMs)

        // Verify pause, resume, and cancel update Room & WorkManager tags cleanly
        val paused = ScheduledTaskManager.pauseTask(context, created.id).getOrThrow()
        assertEquals(ScheduledTaskEntity.STATUS_PAUSED, paused.status)

        val (resumed, resumedWorkId) = ScheduledTaskManager.resumeTask(context, created.id).getOrThrow()
        assertEquals(ScheduledTaskEntity.STATUS_ACTIVE, resumed.status)
        assertEquals(WorkInfo.State.ENQUEUED, wm.getWorkInfoById(resumedWorkId).get().state)

        val cancelled = ScheduledTaskManager.cancelTask(context, created.id).getOrThrow()
        assertEquals(ScheduledTaskEntity.STATUS_CANCELLED, cancelled.status)
        var cancelledInfo = wm.getWorkInfoById(resumedWorkId).get()
        val cancelDeadlineMs = System.currentTimeMillis() + 5_000L
        while (!cancelledInfo.state.isFinished && System.currentTimeMillis() < cancelDeadlineMs) {
            kotlinx.coroutines.delay(50L)
            cancelledInfo = wm.getWorkInfoById(resumedWorkId).get()
        }
        assertEquals(WorkInfo.State.CANCELLED, cancelledInfo.state)
    }

    @Test
    fun migration1To2CreatesScheduledTasksTableWhilePreservingMemories() {
        val dbName = "migration_test_memory.db"
        context.deleteDatabase(dbName)
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbName)
                .callback(object : SupportSQLiteOpenHelper.Callback(1) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL(
                            "CREATE TABLE IF NOT EXISTS `memories` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `category` TEXT NOT NULL, `key` TEXT NOT NULL, `value` TEXT NOT NULL, `rawText` TEXT NOT NULL, `timestamp` INTEGER NOT NULL)"
                        )
                        db.execSQL(
                            "INSERT INTO `memories` (`category`, `key`, `value`, `rawText`, `timestamp`) VALUES ('Notes', 'k1', 'v1', 'Survives v1->v2 migration', 123456)"
                        )
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
                })
                .build()
        )
        helper.writableDatabase.close()

        val upgraded = Room.databaseBuilder(context, MemoryDatabase::class.java, dbName)
            .addMigrations(MemoryDatabase.MIGRATION_1_2)
            .allowMainThreadQueries()
            .build()
        try {
            runBlocking {
                val memories = upgraded.memoryDao().getAllMemories()
                assertEquals(1, memories.size)
                assertEquals("Survives v1->v2 migration", memories.first().rawText)

                val tasks = upgraded.scheduledTaskDao().getAll()
                assertEquals(0, tasks.size)
            }
        } finally {
            upgraded.close()
            context.deleteDatabase(dbName)
        }
    }
}
