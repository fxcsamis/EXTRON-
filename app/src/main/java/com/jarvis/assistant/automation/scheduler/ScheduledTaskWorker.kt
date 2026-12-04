package com.jarvis.assistant.automation.scheduler

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.WorkerParameters
import com.jarvis.assistant.background.JarvisConversationService
import com.jarvis.assistant.data.memory.MemoryDatabase
import com.jarvis.assistant.longmem.LongMemory
import com.jarvis.assistant.offline.OfflineCommands
import com.jarvis.assistant.remote.TelegramBridge
import com.jarvis.assistant.remote.TelegramRemote
import com.jarvis.assistant.ui.home.MainActivity

/**
 * WorkManager CoroutineWorker that executes a scheduled ARKITAK prompt/task or reminder,
 * records execution history back to Room, and schedules the next occurrence for recurring tasks.
 */
class ScheduledTaskWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    companion object {
        private const val TAG = "ScheduledTaskWorker"
        const val KEY_TASK_ID = "task_id"
        private const val CHANNEL_ID = "arkitak_scheduled_tasks"

        @Volatile
        internal var daoProvider: (Context) -> ScheduledTaskDao = { ctx ->
            MemoryDatabase.getInstance(ctx).scheduledTaskDao()
        }

        @Volatile
        internal var executionHook: (suspend (Context, ScheduledTaskEntity) -> String)? = null

        internal fun resetForTest() {
            daoProvider = { ctx -> MemoryDatabase.getInstance(ctx).scheduledTaskDao() }
            executionHook = null
        }
    }

    override suspend fun doWork(): Result {
        val taskId = inputData.getString(KEY_TASK_ID).orEmpty().trim()
        if (taskId.isEmpty()) {
            Log.w(TAG, "ScheduledTaskWorker started without KEY_TASK_ID.")
            return Result.failure()
        }

        val dao = daoProvider(applicationContext)
        val task = dao.getById(taskId)
        if (task == null) {
            Log.i(TAG, "Scheduled task '$taskId' no longer exists; skipping.")
            return Result.success()
        }
        if (task.status != ScheduledTaskEntity.STATUS_ACTIVE) {
            Log.i(TAG, "Scheduled task '$taskId' is ${task.status}; skipping execution.")
            return Result.success()
        }

        val now = System.currentTimeMillis()
        val outcomeMessage = try {
            val hook = executionHook
            if (hook != null) {
                hook(applicationContext, task)
            } else {
                executeDefault(applicationContext, task)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Scheduled task '$taskId' execution failed: ${e.message}")
            val failed = task.copy(
                lastRunAtMs = now,
                runCount = task.runCount + 1,
                lastStatus = "ERROR: ${e.message?.take(120) ?: e.javaClass.simpleName}",
                updatedAtMs = now
            )
            dao.update(failed)
            rescheduleIfRecurring(dao, failed, now)
            return Result.success()
        }

        val updated = task.copy(
            lastRunAtMs = now,
            runCount = task.runCount + 1,
            lastStatus = "OK: ${outcomeMessage.take(120)}",
            updatedAtMs = now
        )

        val isRecurring = task.kind != CronScheduleParser.Kind.ONE_SHOT.name
        if (isRecurring) {
            val nextMs = CronScheduleParser.computeNextRunMs(task.scheduleSpec, fromEpochMs = now)
            if (nextMs != null && nextMs > now) {
                val withNext = updated.copy(nextRunAtMs = nextMs)
                dao.update(withNext)
                ScheduledTaskManager.enqueueUniqueWorkForTask(
                    applicationContext,
                    withNext,
                    nowMs = now,
                    policy = ExistingWorkPolicy.APPEND_OR_REPLACE
                )
            } else {
                dao.update(updated.copy(status = ScheduledTaskEntity.STATUS_COMPLETED, nextRunAtMs = 0L))
            }
        } else {
            dao.update(updated.copy(status = ScheduledTaskEntity.STATUS_COMPLETED, nextRunAtMs = 0L))
        }

        try {
            LongMemory.audit(applicationContext, "scheduled_task_run", true, "${task.id}: ${task.title.take(60)}")
        } catch (_: Exception) {
        }
        return Result.success()
    }

    private suspend fun rescheduleIfRecurring(dao: ScheduledTaskDao, task: ScheduledTaskEntity, now: Long) {
        if (task.kind == CronScheduleParser.Kind.ONE_SHOT.name) {
            dao.update(task.copy(status = ScheduledTaskEntity.STATUS_COMPLETED, nextRunAtMs = 0L))
            return
        }
        val nextMs = CronScheduleParser.computeNextRunMs(task.scheduleSpec, fromEpochMs = now) ?: return
        val nextTask = task.copy(nextRunAtMs = nextMs)
        dao.update(nextTask)
        ScheduledTaskManager.enqueueUniqueWorkForTask(
            applicationContext,
            nextTask,
            nowMs = now,
            policy = ExistingWorkPolicy.APPEND_OR_REPLACE
        )
    }

    private suspend fun executeDefault(ctx: Context, task: ScheduledTaskEntity): String {
        postTaskNotification(ctx, task)

        val offlineReply = try {
            OfflineCommands.handle(ctx, task.promptOrCommand, null)
        } catch (_: Exception) {
            null
        }

        if (offlineReply == null && JarvisConversationService.isSessionOn.value) {
            try {
                JarvisConversationService.sendTextMessage(
                    "[Scheduled Task Triggered: ${task.title}] ${task.promptOrCommand}"
                )
            } catch (_: Exception) {
            }
        }

        if (task.deliverViaTelegram) {
            val token = try { TelegramRemote.token(ctx) } catch (_: Exception) { "" }
            val chatId = try { TelegramRemote.chatId(ctx) } catch (_: Exception) { "" }
            if (token.isNotBlank() && chatId.isNotBlank()) {
                val tgText = buildString {
                    append("Scheduled task '${task.title}' (${task.id}) triggered:\n")
                    append(task.promptOrCommand)
                    if (!offlineReply.isNullOrBlank()) {
                        append("\nResult: ").append(offlineReply)
                    }
                }
                try {
                    TelegramBridge.sendMessage(token, chatId, tgText)
                } catch (_: Exception) {
                }
            }
        }

        return offlineReply ?: "Delivered notification & prompt trigger"
    }

    private fun postTaskNotification(ctx: Context, task: ScheduledTaskEntity) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ctx.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "ARKITAK Scheduled Tasks",
                    NotificationManager.IMPORTANCE_HIGH
                )
            )
            val openIntent = PendingIntent.getActivity(
                ctx,
                task.id.hashCode(),
                Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notif = NotificationCompat.Builder(ctx, CHANNEL_ID)
                .setSmallIcon(com.jarvis.assistant.R.drawable.ic_stat_arkitak)
                .setContentTitle(task.title.ifBlank { "Scheduled Task" })
                .setContentText(task.promptOrCommand.take(140))
                .setStyle(NotificationCompat.BigTextStyle().bigText(task.promptOrCommand))
                .setContentIntent(openIntent)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .build()
            NotificationManagerCompat.from(ctx).notify(5200 + (task.id.hashCode() and 0x0FFF), notif)
        } catch (e: Exception) {
            Log.w(TAG, "Notification skipped: ${e.message}")
        }
    }
}
