package com.jarvis.assistant.automation.scheduler

import android.content.Context
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.jarvis.assistant.data.memory.MemoryDatabase
import com.jarvis.assistant.data.memory.MemorySecretScanner
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Coordinates durable scheduled/cron tasks across Room ([ScheduledTaskDao]) and Android [WorkManager].
 *
 * Every active recurring or one-shot task schedules a unique [OneTimeWorkRequest] for its exact
 * next trigger epoch via [CronScheduleParser], which survives app kills & reboots via [WorkManager]
 * plus explicit boot re-verification in [BootReceiver] -> [rescheduleActiveOnBoot].
 */
object ScheduledTaskManager {

    const val WORK_TAG = "arkitak_scheduled_task"

    @Volatile
    internal var daoProvider: (Context) -> ScheduledTaskDao = { ctx ->
        MemoryDatabase.getInstance(ctx).scheduledTaskDao()
    }

    @Volatile
    internal var workManagerProvider: (Context) -> WorkManager = { ctx ->
        WorkManager.getInstance(ctx.applicationContext)
    }

    internal fun resetForTest() {
        daoProvider = { ctx -> MemoryDatabase.getInstance(ctx).scheduledTaskDao() }
        workManagerProvider = { ctx -> WorkManager.getInstance(ctx.applicationContext) }
    }

    fun buildWorkRequest(task: ScheduledTaskEntity, nowMs: Long = System.currentTimeMillis()): OneTimeWorkRequest {
        val delayMs = (task.nextRunAtMs - nowMs).coerceAtLeast(1_000L)
        return OneTimeWorkRequestBuilder<ScheduledTaskWorker>()
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .addTag(WORK_TAG)
            .addTag("task:${task.id}")
            .setInputData(
                Data.Builder()
                    .putString(ScheduledTaskWorker.KEY_TASK_ID, task.id)
                    .build()
            )
            .build()
    }

    fun enqueueUniqueWorkForTask(
        ctx: Context,
        task: ScheduledTaskEntity,
        nowMs: Long = System.currentTimeMillis(),
        policy: ExistingWorkPolicy = ExistingWorkPolicy.REPLACE
    ): UUID {
        val request = buildWorkRequest(task, nowMs)
        workManagerProvider(ctx).enqueueUniqueWork(
            task.workName,
            policy,
            request
        )
        return request.id
    }

    suspend fun scheduleTask(
        ctx: Context,
        title: String,
        promptOrCommand: String,
        scheduleSpec: String,
        deliverViaTelegram: Boolean = true,
        nowMs: Long = System.currentTimeMillis()
    ): Result<Pair<ScheduledTaskEntity, UUID>> {
        val cleanPrompt = promptOrCommand.trim()
        if (cleanPrompt.isEmpty()) {
            return Result.failure(IllegalArgumentException("Prompt or command cannot be empty."))
        }
        val cleanTitle = title.trim().ifEmpty { cleanPrompt.take(48) }
        if (MemorySecretScanner.looksLikeSecret(cleanPrompt) || MemorySecretScanner.looksLikeSecret(cleanTitle)) {
            return Result.failure(IllegalArgumentException("Refused: secrets (passwords, PINs, card numbers, API keys, gov IDs) cannot be stored in scheduled tasks."))
        }

        val parsed = CronScheduleParser.parse(scheduleSpec, fromEpochMs = nowMs).getOrElse {
            return Result.failure(it)
        }
        val nextRunMs = CronScheduleParser.computeNextRunMs(parsed, fromEpochMs = nowMs)
            ?: return Result.failure(IllegalArgumentException("Could not compute next run time for '$scheduleSpec'."))

        if (parsed.kind == CronScheduleParser.Kind.ONE_SHOT && nextRunMs <= nowMs) {
            return Result.failure(IllegalArgumentException("Scheduled time must be in the future."))
        }

        val id = UUID.randomUUID().toString().take(8)
        val task = ScheduledTaskEntity(
            id = id,
            title = cleanTitle,
            promptOrCommand = cleanPrompt,
            scheduleSpec = parsed.canonicalSpec,
            kind = parsed.kind.name,
            status = ScheduledTaskEntity.STATUS_ACTIVE,
            nextRunAtMs = nextRunMs,
            lastRunAtMs = 0L,
            runCount = 0,
            lastStatus = "pending",
            workName = "arkitak_cron_$id",
            deliverViaTelegram = deliverViaTelegram,
            createdAtMs = nowMs,
            updatedAtMs = nowMs
        )

        daoProvider(ctx).insert(task)
        val workId = enqueueUniqueWorkForTask(ctx, task, nowMs)
        return Result.success(task to workId)
    }

    suspend fun listTasks(ctx: Context, includeInactive: Boolean = true): List<ScheduledTaskEntity> {
        val all = daoProvider(ctx).getAll()
        return if (includeInactive) all else all.filter { it.status == ScheduledTaskEntity.STATUS_ACTIVE }
    }

    suspend fun pauseTask(ctx: Context, taskId: String): Result<ScheduledTaskEntity> {
        val cleanId = taskId.trim()
        val dao = daoProvider(ctx)
        val task = dao.getById(cleanId)
            ?: return Result.failure(IllegalArgumentException("No scheduled task found with id '$cleanId'."))
        if (task.status == ScheduledTaskEntity.STATUS_CANCELLED || task.status == ScheduledTaskEntity.STATUS_COMPLETED) {
            return Result.failure(IllegalArgumentException("Task '$cleanId' is already ${task.status.lowercase()} and cannot be paused."))
        }
        val wm = workManagerProvider(ctx)
        wm.cancelUniqueWork(task.workName)
        wm.cancelAllWorkByTag("task:${task.id}")
        val updated = task.copy(
            status = ScheduledTaskEntity.STATUS_PAUSED,
            lastStatus = "PAUSED",
            updatedAtMs = System.currentTimeMillis()
        )
        dao.update(updated)
        return Result.success(updated)
    }

    suspend fun resumeTask(
        ctx: Context,
        taskId: String,
        nowMs: Long = System.currentTimeMillis()
    ): Result<Pair<ScheduledTaskEntity, UUID>> {
        val cleanId = taskId.trim()
        val dao = daoProvider(ctx)
        val task = dao.getById(cleanId)
            ?: return Result.failure(IllegalArgumentException("No scheduled task found with id '$cleanId'."))
        if (task.status == ScheduledTaskEntity.STATUS_CANCELLED) {
            return Result.failure(IllegalArgumentException("Task '$cleanId' was cancelled and cannot be resumed."))
        }
        if (task.status == ScheduledTaskEntity.STATUS_COMPLETED && task.kind == CronScheduleParser.Kind.ONE_SHOT.name) {
            return Result.failure(IllegalArgumentException("One-shot task '$cleanId' already completed."))
        }
        val nextMs = if (task.kind == CronScheduleParser.Kind.ONE_SHOT.name && task.nextRunAtMs > nowMs) {
            task.nextRunAtMs
        } else {
            CronScheduleParser.computeNextRunMs(task.scheduleSpec, fromEpochMs = nowMs)
                ?: (nowMs + 60_000L)
        }
        val updated = task.copy(
            status = ScheduledTaskEntity.STATUS_ACTIVE,
            nextRunAtMs = nextMs,
            lastStatus = "RESUMED",
            updatedAtMs = nowMs
        )
        dao.update(updated)
        val workId = enqueueUniqueWorkForTask(ctx, updated, nowMs)
        return Result.success(updated to workId)
    }

    suspend fun cancelTask(ctx: Context, taskId: String): Result<ScheduledTaskEntity> {
        val cleanId = taskId.trim()
        val dao = daoProvider(ctx)
        val task = dao.getById(cleanId)
            ?: return Result.failure(IllegalArgumentException("No scheduled task found with id '$cleanId'."))
        val wm = workManagerProvider(ctx)
        wm.cancelUniqueWork(task.workName)
        wm.cancelAllWorkByTag("task:${task.id}")
        val updated = task.copy(
            status = ScheduledTaskEntity.STATUS_CANCELLED,
            nextRunAtMs = 0L,
            lastStatus = "CANCELLED",
            updatedAtMs = System.currentTimeMillis()
        )
        dao.update(updated)
        return Result.success(updated)
    }

    suspend fun rescheduleActiveOnBoot(ctx: Context, nowMs: Long = System.currentTimeMillis()): Int {
        val dao = daoProvider(ctx)
        val active = dao.getByStatus(ScheduledTaskEntity.STATUS_ACTIVE)
        var restored = 0
        for (task in active) {
            val targetMs = if (task.nextRunAtMs > nowMs) {
                task.nextRunAtMs
            } else if (task.kind == CronScheduleParser.Kind.ONE_SHOT.name) {
                nowMs + 2_000L
            } else {
                CronScheduleParser.computeNextRunMs(task.scheduleSpec, fromEpochMs = nowMs) ?: (nowMs + 60_000L)
            }
            val refreshed = if (targetMs != task.nextRunAtMs) {
                task.copy(nextRunAtMs = targetMs, updatedAtMs = nowMs).also { dao.update(it) }
            } else {
                task
            }
            enqueueUniqueWorkForTask(ctx, refreshed, nowMs)
            restored++
        }
        return restored
    }
}
