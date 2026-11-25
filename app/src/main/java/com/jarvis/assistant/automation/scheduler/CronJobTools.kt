package com.jarvis.assistant.automation.scheduler

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Gemini / Voice / Telegram tool bridge for Hermes-style scheduled & cron automation backed by
 * Android [ScheduledTaskManager] + WorkManager + Room.
 */
object CronJobTools {

    val TOOL_NAMES = setOf(
        "schedule_task",
        "list_scheduled_tasks",
        "pause_scheduled_task",
        "resume_scheduled_task",
        "cancel_scheduled_task"
    )

    private fun ok(message: String) = JSONObject().put("success", true).put("message", message)
    private fun fail(message: String) = JSONObject().put("success", false).put("message", message)

    private fun toJson(t: ScheduledTaskEntity): JSONObject = JSONObject()
        .put("id", t.id)
        .put("title", t.title)
        .put("prompt", t.promptOrCommand)
        .put("schedule", t.scheduleSpec)
        .put("kind", t.kind)
        .put("status", t.status)
        .put("next_run", CronScheduleParser.formatTimestamp(t.nextRunAtMs))
        .put("next_run_ms", t.nextRunAtMs)
        .put("last_run", CronScheduleParser.formatTimestamp(t.lastRunAtMs))
        .put("run_count", t.runCount)
        .put("last_status", t.lastStatus)

    suspend fun handle(name: String, context: Context, args: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        val ctx = context.applicationContext
        try {
            when (name) {
                "schedule_task" -> {
                    val prompt = args.optString("prompt").ifBlank { args.optString("command") }.trim()
                    val schedule = args.optString("schedule").trim()
                    val title = args.optString("title").trim()
                    val telegram = args.optBoolean("deliver_via_telegram", true)
                    val res = ScheduledTaskManager.scheduleTask(ctx, title, prompt, schedule, telegram)
                    val (task, workId) = res.getOrElse { return@withContext fail(it.message ?: "Failed to schedule task.") }
                    ok("Scheduled '${task.title}' (id=${task.id}, ${task.kind}) for ${CronScheduleParser.formatTimestamp(task.nextRunAtMs)}.")
                        .put("task", toJson(task))
                        .put("work_id", workId.toString())
                }
                "list_scheduled_tasks" -> {
                    val includeInactive = args.optBoolean("include_inactive", true)
                    val tasks = ScheduledTaskManager.listTasks(ctx, includeInactive)
                    val arr = JSONArray()
                    tasks.forEach { arr.put(toJson(it)) }
                    val msg = if (tasks.isEmpty()) {
                        "There are no scheduled tasks yet."
                    } else {
                        "${tasks.size} scheduled task(s): " + tasks.take(6).joinToString("; ") {
                            "${it.id} '${it.title}' [${it.status}, next=${CronScheduleParser.formatTimestamp(it.nextRunAtMs)}]"
                        }
                    }
                    ok(msg).put("count", tasks.size).put("tasks", arr)
                }
                "pause_scheduled_task" -> {
                    val id = args.optString("task_id").ifBlank { args.optString("id") }.trim()
                    if (id.isEmpty()) return@withContext fail("Provide task_id to pause.")
                    val task = ScheduledTaskManager.pauseTask(ctx, id)
                        .getOrElse { return@withContext fail(it.message ?: "Failed to pause task.") }
                    ok("Paused scheduled task '${task.title}' (id=${task.id}).").put("task", toJson(task))
                }
                "resume_scheduled_task" -> {
                    val id = args.optString("task_id").ifBlank { args.optString("id") }.trim()
                    if (id.isEmpty()) return@withContext fail("Provide task_id to resume.")
                    val (task, _) = ScheduledTaskManager.resumeTask(ctx, id)
                        .getOrElse { return@withContext fail(it.message ?: "Failed to resume task.") }
                    ok("Resumed '${task.title}' (id=${task.id}); next run at ${CronScheduleParser.formatTimestamp(task.nextRunAtMs)}.")
                        .put("task", toJson(task))
                }
                "cancel_scheduled_task" -> {
                    val id = args.optString("task_id").ifBlank { args.optString("id") }.trim()
                    if (id.isEmpty()) return@withContext fail("Provide task_id to cancel.")
                    val task = ScheduledTaskManager.cancelTask(ctx, id)
                        .getOrElse { return@withContext fail(it.message ?: "Failed to cancel task.") }
                    ok("Cancelled scheduled task '${task.title}' (id=${task.id}).").put("task", toJson(task))
                }
                else -> fail("Unknown cron/scheduler tool: $name")
            }
        } catch (e: Exception) {
            fail("${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun tool(
        name: String,
        desc: String,
        props: List<Triple<String, String, String>> = emptyList(),
        required: List<String> = emptyList()
    ): JSONObject {
        val p = JSONObject()
        props.forEach { (k, t, d) -> p.put(k, JSONObject().put("type", t).put("description", d)) }
        val params = JSONObject().put("type", "OBJECT").put("properties", p)
        if (required.isNotEmpty()) params.put("required", JSONArray(required))
        return JSONObject().put("name", name).put("description", desc).put("parameters", params)
    }

    fun declarations(): List<JSONObject> = listOf(
        tool(
            "schedule_task",
            "Schedules a durable recurring or one-shot background task or reminder that survives app restarts and device reboots via WorkManager and Room. Accepts 5-field cron ('0 9 * * *', '0/15 * * * *', '30 18 * * 1-5'), intervals ('every 30 minutes', 'every 2 hours', 'daily at 09:00'), or one-shots ('in 15 minutes', 'at 20:00').",
            listOf(
                Triple("prompt", "STRING", "The prompt, action, or reminder message to run when triggered"),
                Triple("schedule", "STRING", "Cron expression, interval ('every 30 minutes', 'daily at 09:00'), or one-shot ('in 15 minutes', 'at 18:30')"),
                Triple("title", "STRING", "Optional short title for the scheduled task"),
                Triple("deliver_via_telegram", "BOOLEAN", "Also notify Telegram when triggered if linked (default true)")
            ),
            listOf("prompt", "schedule")
        ),
        tool(
            "list_scheduled_tasks",
            "Lists all scheduled/cron tasks with their id, schedule, status (ACTIVE, PAUSED, COMPLETED, CANCELLED), next run time, and run count.",
            listOf(Triple("include_inactive", "BOOLEAN", "Include paused, completed, and cancelled tasks (default true)"))
        ),
        tool(
            "pause_scheduled_task",
            "Pauses an active scheduled task without deleting it so it does not fire until resumed.",
            listOf(Triple("task_id", "STRING", "The scheduled task id")),
            listOf("task_id")
        ),
        tool(
            "resume_scheduled_task",
            "Resumes a paused scheduled task and schedules its next WorkManager execution.",
            listOf(Triple("task_id", "STRING", "The scheduled task id")),
            listOf("task_id")
        ),
        tool(
            "cancel_scheduled_task",
            "Cancels a scheduled task and stops future WorkManager runs.",
            listOf(Triple("task_id", "STRING", "The scheduled task id")),
            listOf("task_id")
        )
    )
}
