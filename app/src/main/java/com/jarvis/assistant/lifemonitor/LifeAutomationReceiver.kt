package com.jarvis.assistant.lifemonitor

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Receives real device screen, unlock, and charging events for Phase 1 & Phase 2 telemetry.
 * Passes raw verified wake telemetry to live ARKITAK instead of speaking canned greetings.
 */
class LifeEventReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val ctx = context.applicationContext
        if (LifeMonitorPreferences.isMonitoringPaused(ctx)) return
        val now = System.currentTimeMillis()
        when (intent?.action) {
            Intent.ACTION_USER_PRESENT -> {
                LifeMonitorPreferences.recordUnlock(ctx, now)
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        val summary = ActivityMonitoringEngine.syncTodayAndPersist(ctx, now)
                        val wake = SleepIntelligenceEngine.evaluateWakeupSignal(
                            ctx, summary, userUnlockedDeviceNow = true, nowMs = now
                        )
                        if (wake.shouldTriggerNow) {
                            val t = wake.telemetryContextJson
                            val firstTask = t.optString("firstTaskTitle").let {
                                if (it.isNotBlank()) " First task: $it (${t.optString("firstTaskTime")})." else ""
                            }
                            SmartRoutineScheduler.postAutomationNotification(
                                ctx,
                                notifId = 5101,
                                title = "Morning Wake Verified",
                                body = "Sleep est: ${t.optString("estimatedSleepTime")} [${t.optString("sleepConfidence")}].$firstTask",
                                proactivePromptIfLive = "[SYSTEM WAKE TRIGGER]: The owner just unlocked the device in the morning. Craft your own warm, fresh Good Morning greeting dynamically using this telemetry JSON: $t"
                            )
                        }
                    } catch (_: Throwable) {
                    }
                }
            }
            Intent.ACTION_SCREEN_ON -> LifeMonitorPreferences.recordScreenOn(ctx, now)
            Intent.ACTION_SCREEN_OFF -> LifeMonitorPreferences.recordScreenOff(ctx, now)
            Intent.ACTION_POWER_CONNECTED -> LifeMonitorPreferences.recordChargeState(ctx, true, now)
            Intent.ACTION_POWER_DISCONNECTED -> LifeMonitorPreferences.recordChargeState(ctx, false, now)
        }
    }
}

/**
 * Fires scheduled OS AlarmManager triggers (Phase 9) and injects live context into ARKITAK
 * so the AI itself conducts the English session, Focus guidance, or Night wind-down dynamically.
 */
class LifeAutomationReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_ENGLISH_3PM = "com.jarvis.assistant.life.ENGLISH_3PM"
        const val ACTION_NIGHT_ROUTINE = "com.jarvis.assistant.life.NIGHT_ROUTINE"
        const val ACTION_TASK_START = "com.jarvis.assistant.life.TASK_START"
        const val ACTION_TASK_END = "com.jarvis.assistant.life.TASK_END"
        const val ACTION_TASK_REMINDER = "com.jarvis.assistant.life.TASK_REMINDER"

        const val EXTRA_TASK_ID = "task_id"
        const val EXTRA_TITLE = "task_title"
        const val EXTRA_CATEGORY = "task_category"
        const val EXTRA_DURATION_MIN = "task_duration"
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val ctx = context.applicationContext
        if (LifeMonitorPreferences.isMonitoringPaused(ctx)) return
        val action = intent?.action ?: return
        val taskId = intent.getLongExtra(EXTRA_TASK_ID, 0L)
        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        val category = intent.getStringExtra(EXTRA_CATEGORY).orEmpty()
        val durationMin = intent.getIntExtra(EXTRA_DURATION_MIN, 60)

        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val now = System.currentTimeMillis()
                val dateKey = LifeMonitorPreferences.dateKey(now)
                when (action) {
                    ACTION_ENGLISH_3PM -> {
                        val ctxJson = EnglishTutorEngine.getSessionContext(ctx, requestedCount = 6, nowMs = now)
                        SmartRoutineScheduler.postAutomationNotification(
                            ctx,
                            notifId = 5102,
                            title = "3:00 PM English Coaching Ready",
                            body = "Open ARKITAK to practice fresh vocabulary, pronunciation, sentences & revision quiz.",
                            proactivePromptIfLive = "[SYSTEM 3:00 PM ENGLISH TRIGGER]: It is scheduled English learning time. Check prior word history from this telemetry ($ctxJson), choose 5-10 fresh words yourself (not previously learned), explain Bangla meanings + pronunciation + examples, ask the user to make sentences, quiz due revision words, and log words/results using english_tutor."
                        )
                    }

                    ACTION_TASK_START -> {
                        val mode = when (category.uppercase()) {
                            "CLASS" -> com.arkitak.guardian.core.GuardianConstants.FOCUS_PROFILE_CLASS
                            "OFFICE" -> com.arkitak.guardian.core.GuardianConstants.FOCUS_PROFILE_OFFICE
                            "STUDY" -> com.arkitak.guardian.core.GuardianConstants.FOCUS_PROFILE_STUDY
                            else -> com.arkitak.guardian.core.GuardianConstants.FOCUS_PROFILE_CUSTOM
                        }
                        com.arkitak.guardian.focus.FocusEngine.startFocus(
                            context = ctx,
                            profile = mode,
                            durationMinutes = durationMin,
                            nowMs = now
                        )
                        SmartRoutineScheduler.postAutomationNotification(
                            ctx,
                            notifId = 5103 + (taskId.toInt() and 0xFF),
                            title = "$mode Focus Active",
                            body = "$title ($durationMin min) Guardian focus active.",
                            proactivePromptIfLive = "[SYSTEM FOCUS START TRIGGER]: Routine '$title' ($mode, ${durationMin}m) just started and Arkitak Guardian focus is active. Inform the owner concisely."
                        )
                    }

                    ACTION_TASK_END -> {
                        val isClass = category.uppercase() == "CLASS"
                        val endRes = com.arkitak.guardian.focus.FocusEngine.endFocus(
                            context = ctx,
                            confirmed = !isClass,
                            completedNormally = !isClass,
                            reason = "Routine slot '$title' finished",
                            nowMs = now
                        )
                        val awaiting = endRes.requiresConfirmation
                        SmartRoutineScheduler.postAutomationNotification(
                            ctx,
                            notifId = 5203 + (taskId.toInt() and 0xFF),
                            title = if (awaiting) "Class End Confirmation Needed" else "Focus Block Complete",
                            body = if (awaiting) "Tap to confirm if '$title' has finished." else "'$title' focus session completed.",
                            proactivePromptIfLive = if (awaiting) {
                                "[SYSTEM CLASS END TRIGGER]: Scheduled duration for '$title' ended. Ask the owner naturally whether class actually ended before calling guardian_end_focus(confirmed=true)."
                            } else null
                        )
                    }

                    ACTION_TASK_REMINDER -> {
                        SmartRoutineScheduler.postAutomationNotification(
                            ctx,
                            notifId = 5303 + (taskId.toInt() and 0xFF),
                            title = "Upcoming: $title",
                            body = "Starts shortly.",
                            proactivePromptIfLive = "[SYSTEM TASK REMINDER]: '$title' is starting soon. Remind the owner naturally."
                        )
                    }

                    ACTION_NIGHT_ROUTINE -> {
                        val daily = DailyWeeklyReportEngine.buildDailyReport(ctx, now)
                        LifeMonitorDatabase.getInstance(ctx).disciplineEventDao().insert(
                            DisciplineEventEntity(
                                timestampMs = now,
                                dateKey = dateKey,
                                eventType = "NIGHT_ROUTINE",
                                title = "Pre-Bedtime Trigger",
                                details = daily.optString("message")
                            )
                        )
                        SmartRoutineScheduler.postAutomationNotification(
                            ctx,
                            notifId = 5109,
                            title = "Sleep Wind-Down Time",
                            body = "Bedtime approaching — tap to review today's summary & tomorrow's plan.",
                            proactivePromptIfLive = "[SYSTEM NIGHT TRIGGER]: Bedtime is approaching. Review today's factual telemetry ($daily), advise screen wind-down & help set tomorrow's priorities dynamically."
                        )
                    }
                }
                SmartRoutineScheduler.rescheduleAllAlarms(ctx)
            } catch (_: Throwable) {
            } finally {
                pending.finish()
            }
        }
    }
}
