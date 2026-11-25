package com.jarvis.assistant.automation.tools

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.jarvis.assistant.automation.accessibility.LockStateTaskPolicy
import com.jarvis.assistant.automation.scheduler.CronJobTools
import com.jarvis.assistant.automation.scheduler.ScheduledTaskEntity
import com.jarvis.assistant.automation.scheduler.ScheduledTaskManager
import com.jarvis.assistant.automation.scheduler.ScheduledTaskWorker
import com.jarvis.assistant.data.memory.MemoryDatabase
import com.jarvis.assistant.longmem.LongMemory
import com.jarvis.assistant.longmem.LongMemoryTools
import com.jarvis.assistant.remote.TelegramAgent
import kotlinx.coroutines.runBlocking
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
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HermesStep1ToolIntegrationTest {

    private lateinit var context: Context
    private lateinit var db: MemoryDatabase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        val wmConfig = Configuration.Builder()
            .setExecutor(SynchronousExecutor())
            .build()
        WorkManagerTestInitHelper.initializeTestWorkManager(context, wmConfig)

        db = Room.inMemoryDatabaseBuilder(context, MemoryDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        ScheduledTaskManager.daoProvider = { db.scheduledTaskDao() }
        ScheduledTaskManager.workManagerProvider = { WorkManager.getInstance(context) }
        ScheduledTaskWorker.daoProvider = { db.scheduledTaskDao() }
        File(context.filesDir, "ARKITAK_MEMORY").deleteRecursively()
    }

    @After
    fun tearDown() {
        ScheduledTaskManager.resetForTest()
        ScheduledTaskWorker.resetForTest()
        db.close()
        File(context.filesDir, "ARKITAK_MEMORY").deleteRecursively()
    }

    @Test
    fun allStep1ToolsAreDeclaredAndLockSafe() {
        val declNames = ArkitakToolCatalog.allDeclarations().map { it.optString("name") }.toSet()
        val expected = listOf(
            "schedule_task",
            "list_scheduled_tasks",
            "pause_scheduled_task",
            "resume_scheduled_task",
            "cancel_scheduled_task",
            "search_past_conversations",
            "analyze_image"
        )
        expected.forEach { name ->
            assertTrue("Missing tool declaration: $name", name in declNames)
            assertFalse("Expected $name to be lock-safe", LockStateTaskPolicy.requiresUnlockedPhone(name))
        }
        assertTrue(TelegramAgent.isBackgroundCapableTask(context, "schedule_task daily reminder"))
        assertTrue(TelegramAgent.isBackgroundCapableTask(context, "search_past_conversations project deadline"))
        assertTrue(TelegramAgent.isBackgroundCapableTask(context, "analyze_image attached photo"))
    }

    @Test
    fun cronJobToolsLifecycleAndConversationSearchToolWorkEndToEnd() = runBlocking {
        val scheduled = CronJobTools.handle(
            "schedule_task",
            context,
            JSONObject()
                .put("title", "Hydrate check")
                .put("prompt", "Remind me to drink water")
                .put("schedule", "every 30 minutes")
        )
        assertTrue(scheduled.optBoolean("success"))
        val taskId = scheduled.getJSONObject("task").getString("id")

        val listed = CronJobTools.handle("list_scheduled_tasks", context, JSONObject())
        assertEquals(1, listed.optInt("count"))

        val paused = CronJobTools.handle("pause_scheduled_task", context, JSONObject().put("task_id", taskId))
        assertTrue(paused.optBoolean("success"))
        assertEquals(ScheduledTaskEntity.STATUS_PAUSED, paused.getJSONObject("task").getString("status"))

        val resumed = CronJobTools.handle("resume_scheduled_task", context, JSONObject().put("task_id", taskId))
        assertTrue(resumed.optBoolean("success"))
        assertEquals(ScheduledTaskEntity.STATUS_ACTIVE, resumed.getJSONObject("task").getString("status"))

        val cancelled = CronJobTools.handle("cancel_scheduled_task", context, JSONObject().put("task_id", taskId))
        assertTrue(cancelled.optBoolean("success"))
        assertEquals(ScheduledTaskEntity.STATUS_CANCELLED, cancelled.getJSONObject("task").getString("status"))

        // Verify search_past_conversations tool JSON output
        LongMemory.appendTurn(context, "Check flight confirmation PNR99", "Your flight departs tomorrow morning.")
        val searchRes = LongMemoryTools.handle(
            "search_past_conversations",
            context,
            JSONObject().put("query", "flight confirmation").put("date_range", "today")
        )
        assertTrue(searchRes.optBoolean("success"))
        assertTrue(searchRes.optBoolean("found"))
        assertEquals(1, searchRes.optInt("count"))
    }
}
