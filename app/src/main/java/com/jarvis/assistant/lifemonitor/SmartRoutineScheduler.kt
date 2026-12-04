package com.jarvis.assistant.lifemonitor

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.jarvis.assistant.background.JarvisConversationService
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import java.util.Locale

/**
 * Phases 3, 5 & 9 — System Scheduler, Mission Store & OS Trigger Bridge.
 *
 * ZERO forced hardcoded routines:
 * Lets ARKITAK or the user create/modify/reschedule any missions, routines, classes, office blocks,
 * sleep targets, or trigger hours, while registering lightweight system AlarmManager triggers
 * (e.g., 3:00 PM English Session & pre-bedtime wind-down) and injecting verified triggers into
 * ARKITAK's live conversation brain when active.
 */
object SmartRoutineScheduler {

    private const val TAG = "SmartRoutineScheduler"
    const val CHANNEL_ID = "arkitak_life_automation"
    private const val REQ_BASE_ENGLISH = 9101
    private const val REQ_BASE_NIGHT = 9102
    private const val REQ_BASE_TASK_START = 9200
    private const val REQ_BASE_TASK_END = 9400
    private const val REQ_BASE_TASK_REMIND = 9600

    /**
     * Marks initialization cleanly without forcing unwanted static study/fake tasks onto the user.
     * System-level triggers (3:00 PM English & Night Wind-Down using user preferences) still schedule
     * via AlarmManager unless paused or reconfigured by ARKITAK/owner.
     */
    suspend fun ensureDefaultsSeeded(ctx: Context) {
        val app = ctx.applicationContext
        if (!LifeMonitorPreferences.isDefaultsSeeded(app)) {
            LifeMonitorPreferences.markDefaultsSeeded(app)
        }
    }

    suspend fun addOrUpdateTask(
        ctx: Context,
        title: String,
        category: String,
        startHour: Int,
        startMinute: Int,
        durationMinutes: Int,
        reminderLeadMinutes: Int = 10,
        autoFocusMode: String = "NONE",
        existingId: Long = 0L
    ): JSONObject {
        val app = ctx.applicationContext
        val normCat = category.trim().uppercase(Locale.US).ifBlank { "GENERAL" }
        val startMin = (startHour.coerceIn(0, 23) * 60) + startMinute.coerceIn(0, 59)
        val focus = when {
            autoFocusMode != "NONE" && autoFocusMode.isNotBlank() -> autoFocusMode.uppercase(Locale.US)
            normCat == "CLASS" -> com.arkitak.guardian.core.GuardianConstants.FOCUS_PROFILE_CLASS
            normCat == "OFFICE" -> com.arkitak.guardian.core.GuardianConstants.FOCUS_PROFILE_OFFICE
            normCat == "STUDY" -> com.arkitak.guardian.core.GuardianConstants.FOCUS_PROFILE_STUDY
            else -> "NONE"
        }
        val entity = RoutineTaskEntity(
            id = existingId,
            title = title.trim().ifBlank { "$normCat Mission" },
            category = normCat,
            startMinuteOfDay = startMin,
            durationMinutes = durationMinutes.coerceIn(5, 720),
            reminderLeadMinutes = reminderLeadMinutes.coerceIn(0, 60),
            enabled = true,
            autoFocusMode = focus
        )
        val id = LifeMonitorDatabase.getInstance(app).routineTaskDao().upsert(entity)
        if (normCat == "ENGLISH") {
            LifeMonitorPreferences.setEnglishSchedule(app, startHour, startMinute)
        } else if (normCat == "SLEEP") {
            LifeMonitorPreferences.setTargetBedtimeMinute(app, startMin)
        }
        rescheduleAllAlarms(app)
        return JSONObject()
            .put("success", true)
            .put("taskId", id)
            .put("title", entity.title)
            .put("category", normCat)
            .put("scheduledTime", formatMin(startMin))
            .put("autoFocusMode", focus)
            .put("message", "Scheduled '${entity.title}' (${normCat}) at ${formatMin(startMin)} for ${entity.durationMinutes}m.")
    }

    suspend fun markTaskCompleted(ctx: Context, taskId: Long, nowMs: Long = System.currentTimeMillis()): JSONObject {
        val dao = LifeMonitorDatabase.getInstance(ctx.applicationContext).routineTaskDao()
        val task = dao.getById(taskId)
            ?: return JSONObject().put("success", false).put("message", "Task ID $taskId not found.")
        val today = LifeMonitorPreferences.dateKey(nowMs)
        dao.upsert(
            task.copy(
                lastCompletedDateKey = today,
                completedCount = task.completedCount + 1,
                rescheduledMinuteOfDay = -1,
                missReason = ""
            )
        )
        if (com.arkitak.guardian.focus.FocusEngine.getStatus(ctx, nowMs).isActive) {
            com.arkitak.guardian.focus.FocusEngine.endFocus(ctx, confirmed = true, reason = "Task completed", nowMs = nowMs)
        }
        return JSONObject()
            .put("success", true)
            .put("taskId", task.id)
            .put("title", task.title)
            .put("completedCount", task.completedCount + 1)
            .put("message", "Completed '${task.title}' (total=${task.completedCount + 1}).")
    }

    /**
     * Records missed task & reason, grants respectful excuse if health/emergency reason detected,
     * and computes open candidate slots so ARKITAK can converse empathetically and reschedule.
     */
    suspend fun markTaskMissedAndSuggestReschedule(
        ctx: Context,
        taskId: Long,
        reason: String = "",
        newHour: Int? = null,
        newMinute: Int? = null,
        nowMs: Long = System.currentTimeMillis()
    ): JSONObject {
        val app = ctx.applicationContext
        val dao = LifeMonitorDatabase.getInstance(app).routineTaskDao()
        val task = dao.getById(taskId)
            ?: return JSONObject().put("success", false).put("message", "Task ID $taskId not found.")
        val today = LifeMonitorPreferences.dateKey(nowMs)

        val cal = Calendar.getInstance().apply { timeInMillis = nowMs }
        val currentMin = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        val suggestedMin = if (newHour != null && newMinute != null) {
            newHour.coerceIn(0, 23) * 60 + newMinute.coerceIn(0, 59)
        } else {
            ((currentMin + 45) / 15 * 15).coerceAtMost(22 * 60 + 30)
        }

        val cleanReason = reason.trim()
        val excuseKeywords = listOf("sick", "ill", "fever", "emergency", "hospital", "অসুস্থ", "জ্বর", "জরুরি", "ব্যস্ত")
        val excuseGranted = excuseKeywords.any { cleanReason.contains(it, ignoreCase = true) }
        if (excuseGranted) {
            LifeMonitorPreferences.setExcuse(app, cleanReason, nowMs + 12L * 60 * 60_000L)
            com.arkitak.guardian.strike.StrikeModeEngine.grantEmergencyException(
                app, durationMinutes = 12 * 60, reason = cleanReason, nowMs = nowMs
            )
        }

        dao.upsert(
            task.copy(
                lastMissedDateKey = today,
                missCount = task.missCount + 1,
                rescheduledMinuteOfDay = suggestedMin,
                missReason = cleanReason
            )
        )
        rescheduleAllAlarms(app)

        return JSONObject()
            .put("success", true)
            .put("taskId", task.id)
            .put("title", task.title)
            .put("missReason", cleanReason)
            .put("excuseGranted", excuseGranted)
            .put("suggestedTime", formatMin(suggestedMin))
            .put("suggestedMinuteOfDay", suggestedMin)
            .put("message", "Recorded missed '${task.title}' (reason='${cleanReason.ifBlank { "unspecified" }}', excuseGranted=$excuseGranted). Open slot=${formatMin(suggestedMin)}.")
    }

    suspend fun deleteTask(ctx: Context, taskId: Long): JSONObject {
        val dao = LifeMonitorDatabase.getInstance(ctx.applicationContext).routineTaskDao()
        dao.deleteById(taskId)
        rescheduleAllAlarms(ctx)
        return JSONObject().put("success", true).put("message", "Deleted routine/mission task $taskId.")
    }

    suspend fun configureTriggers(
        ctx: Context,
        englishHour: Int? = null,
        englishMinute: Int? = null,
        bedtimeHour: Int? = null,
        bedtimeMinute: Int? = null,
        wakeupHour: Int? = null,
        wakeupMinute: Int? = null
    ): JSONObject {
        val app = ctx.applicationContext
        if (englishHour != null) {
            LifeMonitorPreferences.setEnglishSchedule(app, englishHour, englishMinute ?: 0)
        }
        if (bedtimeHour != null) {
            LifeMonitorPreferences.setTargetBedtimeMinute(app, bedtimeHour.coerceIn(0, 23) * 60 + (bedtimeMinute ?: 0).coerceIn(0, 59))
        }
        if (wakeupHour != null) {
            LifeMonitorPreferences.setTargetWakeupMinute(app, wakeupHour.coerceIn(0, 23) * 60 + (wakeupMinute ?: 0).coerceIn(0, 59))
        }
        rescheduleAllAlarms(app)
        val (eh, em) = LifeMonitorPreferences.getEnglishSchedule(app)
        val bed = LifeMonitorPreferences.getTargetBedtimeMinute(app)
        val wake = LifeMonitorPreferences.getTargetWakeupMinute(app)
        return JSONObject()
            .put("success", true)
            .put("englishTriggerTime", formatMin(eh * 60 + em))
            .put("targetBedtime", formatMin(bed))
            .put("targetWakeup", formatMin(wake))
            .put("message", "System triggers updated: English=${formatMin(eh * 60 + em)}, Bedtime=${formatMin(bed)}, Wake=${formatMin(wake)}.")
    }

    suspend fun listScheduleJson(ctx: Context, nowMs: Long = System.currentTimeMillis()): JSONObject {
        val app = ctx.applicationContext
        ensureDefaultsSeeded(app)
        val today = LifeMonitorPreferences.dateKey(nowMs)
        val tasks = LifeMonitorDatabase.getInstance(app).routineTaskDao().getAll()
        val arr = JSONArray()
        tasks.forEach { t ->
            val effectiveMin = if (t.rescheduledMinuteOfDay >= 0) t.rescheduledMinuteOfDay else t.startMinuteOfDay
            val status = when {
                t.lastCompletedDateKey == today -> "COMPLETED"
                t.lastMissedDateKey == today -> "MISSED_RESCHEDULED"
                !t.enabled -> "PAUSED"
                else -> "UPCOMING"
            }
            arr.put(
                JSONObject()
                    .put("id", t.id)
                    .put("title", t.title)
                    .put("category", t.category)
                    .put("scheduledTime", formatMin(effectiveMin))
                    .put("durationMinutes", t.durationMinutes)
                    .put("reminderLeadMinutes", t.reminderLeadMinutes)
                    .put("autoFocusMode", t.autoFocusMode)
                    .put("status", status)
                    .put("completedCount", t.completedCount)
                    .put("missCount", t.missCount)
            )
        }
        val (eh, em) = LifeMonitorPreferences.getEnglishSchedule(app)
        return JSONObject()
            .put("success", true)
            .put("dateKey", today)
            .put("englishTriggerTime", formatMin(eh * 60 + em))
            .put("targetBedtime", formatMin(LifeMonitorPreferences.getTargetBedtimeMinute(app)))
            .put("count", arr.length())
            .put("tasks", arr)
            .put("message", "Routine store has ${arr.length()} mission/task(s); 3:00 PM English trigger=${formatMin(eh * 60 + em)}.")
    }

    suspend fun rescheduleAllAlarms(ctx: Context) {
        val app = ctx.applicationContext
        if (LifeMonitorPreferences.isMonitoringPaused(app)) return
        ensureDefaultsSeeded(app)
        val am = app.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return

        val (engH, engM) = LifeMonitorPreferences.getEnglishSchedule(app)
        scheduleDailyExactOrWindow(
            app, am, REQ_BASE_ENGLISH,
            engH, engM,
            LifeAutomationReceiver.ACTION_ENGLISH_3PM,
            taskId = 0L, title = "Daily English Coaching Trigger"
        )

        val bedtimeMin = LifeMonitorPreferences.getTargetBedtimeMinute(app)
        val nightPrepMin = (bedtimeMin - 25).let { if (it < 0) it + 1440 else it }
        scheduleDailyExactOrWindow(
            app, am, REQ_BASE_NIGHT,
            nightPrepMin / 60, nightPrepMin % 60,
            LifeAutomationReceiver.ACTION_NIGHT_ROUTINE,
            taskId = 0L, title = "Pre-Bedtime Wind-Down Trigger"
        )

        val tasks = LifeMonitorDatabase.getInstance(app).routineTaskDao().getAll().filter { it.enabled }
        tasks.take(15).forEachIndexed { idx, t ->
            val min = if (t.rescheduledMinuteOfDay >= 0) t.rescheduledMinuteOfDay else t.startMinuteOfDay
            val h = min / 60
            val m = min % 60
            if (t.category == "CLASS" || t.category == "OFFICE" || t.category == "STUDY") {
                scheduleDailyExactOrWindow(
                    app, am, REQ_BASE_TASK_START + idx,
                    h, m,
                    LifeAutomationReceiver.ACTION_TASK_START,
                    taskId = t.id, title = t.title, category = t.category, durationMinutes = t.durationMinutes
                )
                val endMin = (min + t.durationMinutes) % 1440
                scheduleDailyExactOrWindow(
                    app, am, REQ_BASE_TASK_END + idx,
                    endMin / 60, endMin % 60,
                    LifeAutomationReceiver.ACTION_TASK_END,
                    taskId = t.id, title = t.title, category = t.category, durationMinutes = t.durationMinutes
                )
            } else if (t.reminderLeadMinutes > 0 && t.category != "ENGLISH" && t.category != "SLEEP") {
                val remMin = (min - t.reminderLeadMinutes).let { if (it < 0) it + 1440 else it }
                scheduleDailyExactOrWindow(
                    app, am, REQ_BASE_TASK_REMIND + idx,
                    remMin / 60, remMin % 60,
                    LifeAutomationReceiver.ACTION_TASK_REMINDER,
                    taskId = t.id, title = t.title, category = t.category, durationMinutes = t.durationMinutes
                )
            }
        }
    }

    private fun scheduleDailyExactOrWindow(
        ctx: Context,
        am: AlarmManager,
        reqCode: Int,
        hour: Int,
        minute: Int,
        action: String,
        taskId: Long = 0L,
        title: String = "",
        category: String = "",
        durationMinutes: Int = 60
    ) {
        try {
            val triggerAt = nextOccurrenceMs(hour, minute)
            val intent = Intent(ctx, LifeAutomationReceiver::class.java).apply {
                this.action = action
                putExtra(LifeAutomationReceiver.EXTRA_TASK_ID, taskId)
                putExtra(LifeAutomationReceiver.EXTRA_TITLE, title)
                putExtra(LifeAutomationReceiver.EXTRA_CATEGORY, category)
                putExtra(LifeAutomationReceiver.EXTRA_DURATION_MIN, durationMinutes)
            }
            val pi = PendingIntent.getBroadcast(
                ctx, reqCode, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()
            if (canExact) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Alarm scheduling failed for $action: ${e.message}")
        }
    }

    private fun nextOccurrenceMs(hour: Int, minute: Int, nowMs: Long = System.currentTimeMillis()): Long {
        val cal = Calendar.getInstance().apply {
            timeInMillis = nowMs
            set(Calendar.HOUR_OF_DAY, hour.coerceIn(0, 23))
            set(Calendar.MINUTE, minute.coerceIn(0, 59))
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= nowMs + 15_000L) {
                add(Calendar.DAY_OF_YEAR, 1)
            }
        }
        return cal.timeInMillis
    }

    fun postAutomationNotification(
        ctx: Context,
        notifId: Int,
        title: String,
        body: String,
        openDashboard: Boolean = true,
        proactivePromptIfLive: String? = null
    ) {
        val app = ctx.applicationContext
        try {
            val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "ARKITAK Daily Life & Focus", NotificationManager.IMPORTANCE_HIGH)
            )
            val targetIntent = Intent(app, DailyLifeDashboardActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val pi = PendingIntent.getActivity(
                app, notifId, targetIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val n = NotificationCompat.Builder(app, CHANNEL_ID)
                .setSmallIcon(com.jarvis.assistant.R.drawable.ic_stat_arkitak)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setContentIntent(pi)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .build()
            NotificationManagerCompat.from(app).notify(notifId, n)
        } catch (e: Throwable) {
            Log.w(TAG, "Notification error: ${e.message}")
        }

        // Phase 5: Proactive AI prompt sent ONLY when live session is genuinely active
        if (!proactivePromptIfLive.isNullOrBlank() && JarvisConversationService.isSessionOn.value) {
            try {
                JarvisConversationService.sendTextMessage(proactivePromptIfLive)
            } catch (_: Throwable) {
            }
        }
    }

    fun formatMin(minuteOfDay: Int): String {
        val h24 = (minuteOfDay / 60).coerceIn(0, 23)
        val m = (minuteOfDay % 60).coerceIn(0, 59)
        val amPm = if (h24 >= 12) "PM" else "AM"
        val h12 = when {
            h24 == 0 -> 12
            h24 > 12 -> h24 - 12
            else -> h24
        }
        return String.format(Locale.US, "%d:%02d %s", h12, m, amPm)
    }
}
