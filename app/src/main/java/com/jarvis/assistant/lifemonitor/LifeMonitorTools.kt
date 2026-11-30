package com.jarvis.assistant.lifemonitor

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Monitor, Guardian, Persistence & Enforcement Tools for ARKITAK.
 *
 * Exposes purely real OS telemetry, Room storage, AlarmManager scheduling, and reversible
 * Focus/Notification guardian controls so ARKITAK's AI brain develops skills, generates lessons,
 * designs custom missions, and adapts coaching dynamically without hardcoded scripts.
 */
object LifeMonitorTools {

    val TOOL_NAMES: Set<String> = setOf(
        "life_activity_monitor",
        "routine_scheduler",
        "english_tutor",
        "focus_discipline_mode"
    )

    suspend fun handle(name: String, ctx: Context, args: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        val app = ctx.applicationContext
        try {
            when (name) {
                "life_activity_monitor" -> handleActivityMonitor(app, args)
                "routine_scheduler" -> handleRoutineScheduler(app, args)
                "english_tutor" -> handleEnglishTutor(app, args)
                "focus_discipline_mode" -> handleFocusDiscipline(app, args)
                else -> JSONObject().put("success", false).put("message", "Unknown tool: $name")
            }
        } catch (e: Throwable) {
            JSONObject().put("success", false).put("message", "${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private suspend fun handleActivityMonitor(ctx: Context, args: JSONObject): JSONObject {
        val action = args.optString("action", "summary").trim().lowercase()
        val usageGranted = ActivityMonitoringEngine.hasUsageAccessPermission(ctx)
        return when (action) {
            "status" -> {
                val paused = LifeMonitorPreferences.isMonitoringPaused(ctx)
                val focus = LifeMonitorPreferences.getActiveFocusState(ctx)
                val missing = mutableListOf<String>()
                if (!usageGranted) missing += "usage_access"
                if (!com.jarvis.assistant.automation.notifications.ArkitakNotificationListenerService.isEnabled(ctx)) {
                    missing += "notification_access"
                }
                JSONObject()
                    .put("success", true)
                    .put("monitoringActive", !paused && usageGranted)
                    .put("monitoringPaused", paused)
                    .put("usageAccessGranted", usageGranted)
                    .put("activeFocusMode", focus.mode)
                    .put("strikeLevel", LifeMonitorPreferences.getStrikeLevel(ctx))
                    .put("normalBaselineMinutes", LifeMonitorPreferences.getNormalDailyScreenTimeMinutes(ctx))
                    .put("missingPermissions", JSONArray(missing))
                    .put(
                        "message",
                        "paused=$paused, usageGranted=$usageGranted, focusMode=${focus.mode}, strikeLevel=${LifeMonitorPreferences.getStrikeLevel(ctx)}, normalBaseline=${LifeMonitorPreferences.getNormalDailyScreenTimeMinutes(ctx)}m, missing=$missing"
                    )
            }
            "pause_monitoring" -> {
                LifeMonitorPreferences.setMonitoringPaused(ctx, true)
                JSONObject().put("success", true).put("monitoringPaused", true).put("message", "Local activity monitoring paused.")
            }
            "resume_monitoring" -> {
                LifeMonitorPreferences.setMonitoringPaused(ctx, false)
                SmartRoutineScheduler.rescheduleAllAlarms(ctx)
                JSONObject().put("success", true).put("monitoringPaused", false).put("message", "Local activity monitoring resumed and alarms scheduled.")
            }
            "clear_data" -> {
                if (!args.optBoolean("confirmed", false)) {
                    return JSONObject()
                        .put("success", false)
                        .put("requires_confirmation", true)
                        .put("message", "Explicit owner confirmation required (confirmed=true) before wiping local Room activity data.")
                }
                LifeMonitorDatabase.wipeAllLocalData(ctx)
                JSONObject().put("success", true).put("message", "All local Room activity, sleep, schedule, and English progress data cleared.")
            }
            "sleep_report" -> {
                val summary = ActivityMonitoringEngine.syncTodayAndPersist(ctx)
                val weekly = SleepIntelligenceEngine.compareWeeklySleep(ctx)
                weekly.put("success", true)
                    .put("todayConfidence", summary.confidenceLevel)
                    .put("todayReason", summary.confidenceReason)
                    .put("firstUnlockMs", summary.firstPhoneUnlockMs)
            }
            "weekly_report" -> DailyWeeklyReportEngine.buildWeeklyReport(ctx)
            "daily_report", "summary" -> DailyWeeklyReportEngine.buildDailyReport(ctx)
            "behavior_trends", "run_behavior_analysis" -> {
                val windowDays = args.optInt("window_days", LongTermBehaviorAnalyzer.DEFAULT_WINDOW_DAYS)
                val minDays = args.optInt("min_days", LongTermBehaviorAnalyzer.DEFAULT_MIN_DAYS_FOR_DECISION)
                LongTermBehaviorAnalyzer.runAnalysisAndUpdateInterventions(ctx, windowDays, minDays).toJson()
            }
            "active_interventions" -> {
                val active = LifeMonitorDatabase.getInstance(ctx).behavioralInterventionDao().getActive()
                FocusAndDisciplineController.refreshActiveInterventionsCache(active)
                val arr = JSONArray().apply { active.forEach { put(LongTermBehaviorAnalyzer.interventionToJson(it)) } }
                JSONObject()
                    .put("success", true)
                    .put("count", active.size)
                    .put("interventions", arr)
                    .put("message", if (active.isEmpty()) "No active behavioral interventions." else "${active.size} active intervention(s).")
            }
            "in_app_breakdown" -> {
                val dateKey = args.optString("date_key", LifeMonitorPreferences.dateKey())
                val rows = LifeMonitorDatabase.getInstance(ctx).inAppActivityDailyDao().getForDate(dateKey)
                val arr = JSONArray().apply {
                    rows.forEach { r ->
                        put(
                            JSONObject()
                                .put("packageName", r.packageName)
                                .put("appLabel", r.appLabel)
                                .put("subActivity", r.subActivity)
                                .put("minutes", r.durationMs / 60_000L)
                                .put("nightMinutes", r.nightDurationMs / 60_000L)
                                .put("sessions", r.sessionCount)
                                .put("blockedBounces", r.blockedBounceCount)
                        )
                    }
                }
                JSONObject()
                    .put("success", true)
                    .put("dateKey", dateKey)
                    .put("items", arr)
                    .put("message", "${rows.size} in-app activity slice(s) recorded for $dateKey.")
            }
            "relax_intervention" -> LongTermBehaviorAnalyzer.relaxOrDismissIntervention(
                ctx = ctx,
                idOrPackage = args.optString("target", args.optString("package", "")),
                dismiss = false,
                reason = args.optString("reason", "")
            )
            "dismiss_intervention" -> LongTermBehaviorAnalyzer.relaxOrDismissIntervention(
                ctx = ctx,
                idOrPackage = args.optString("target", args.optString("package", "")),
                dismiss = true,
                reason = args.optString("reason", "")
            )
            else -> DailyWeeklyReportEngine.buildDailyReport(ctx)
        }
    }

    private suspend fun handleRoutineScheduler(ctx: Context, args: JSONObject): JSONObject {
        val action = args.optString("action", "list").trim().lowercase()
        return when (action) {
            "add_task", "design_mission" -> SmartRoutineScheduler.addOrUpdateTask(
                ctx = ctx,
                title = args.optString("title", "Focus / Mission Slot"),
                category = args.optString("category", "GENERAL"),
                startHour = args.optInt("hour", 19),
                startMinute = args.optInt("minute", 0),
                durationMinutes = args.optInt("duration_minutes", 60),
                reminderLeadMinutes = args.optInt("reminder_lead_minutes", 10),
                autoFocusMode = args.optString("auto_focus_mode", "NONE"),
                existingId = args.optLong("task_id", 0L)
            )
            "complete_task" -> SmartRoutineScheduler.markTaskCompleted(ctx, args.optLong("task_id", 0L))
            "miss_task", "reschedule_task" -> SmartRoutineScheduler.markTaskMissedAndSuggestReschedule(
                ctx = ctx,
                taskId = args.optLong("task_id", 0L),
                reason = args.optString("reason", ""),
                newHour = if (args.has("hour")) args.optInt("hour") else null,
                newMinute = if (args.has("minute")) args.optInt("minute") else null
            )
            "delete_task" -> SmartRoutineScheduler.deleteTask(ctx, args.optLong("task_id", 0L))
            "configure_triggers" -> SmartRoutineScheduler.configureTriggers(
                ctx = ctx,
                englishHour = if (args.has("english_hour")) args.optInt("english_hour") else null,
                englishMinute = if (args.has("english_minute")) args.optInt("english_minute") else null,
                bedtimeHour = if (args.has("bedtime_hour")) args.optInt("bedtime_hour") else null,
                bedtimeMinute = if (args.has("bedtime_minute")) args.optInt("bedtime_minute") else null,
                wakeupHour = if (args.has("wakeup_hour")) args.optInt("wakeup_hour") else null,
                wakeupMinute = if (args.has("wakeup_minute")) args.optInt("wakeup_minute") else null
            )
            "trigger_morning_check" -> {
                val summary = ActivityMonitoringEngine.syncTodayAndPersist(ctx)
                val wake = SleepIntelligenceEngine.evaluateWakeupSignal(
                    ctx, summary, userUnlockedDeviceNow = args.optBoolean("unlocked_now", false)
                )
                JSONObject()
                    .put("success", wake.shouldTriggerNow)
                    .put("telemetry", wake.telemetryContextJson)
                    .put("message", wake.reason)
            }
            else -> SmartRoutineScheduler.listScheduleJson(ctx)
        }
    }

    private suspend fun handleEnglishTutor(ctx: Context, args: JSONObject): JSONObject {
        val action = args.optString("action", "get_session_context").trim().lowercase()
        return when (action) {
            "get_session_context", "start_session", "get_quiz" -> EnglishTutorEngine.getSessionContext(
                ctx, requestedCount = args.optInt("count", 6)
            )
            "record_taught_words" -> {
                val arr = args.optJSONArray("words") ?: JSONArray()
                EnglishTutorEngine.recordTaughtWords(ctx, arr)
            }
            "record_practice_result", "mark_quiz_answer" -> EnglishTutorEngine.recordPracticeResult(
                ctx = ctx,
                word = args.optString("word", ""),
                isCorrect = args.optBoolean("correct", true),
                note = args.optString("note", ""),
                bengaliMeaning = args.optString("bengali_meaning", ""),
                pronunciationBn = args.optString("pronunciation_bn", ""),
                exampleSentence = args.optString("example", ""),
                exampleMeaningBn = args.optString("example_meaning_bn", "")
            )
            "progress" -> EnglishTutorEngine.getProgressReport(ctx)
            else -> EnglishTutorEngine.getSessionContext(ctx)
        }
    }

    private fun collectTargetApps(args: JSONObject): List<String> {
        val targets = LinkedHashSet<String>()
        listOf("app_name", "app", "package", "package_name", "target").forEach { key ->
            val v = args.optString(key, "").trim()
            if (v.isNotEmpty()) targets += v
        }
        listOf("packages", "apps", "app_names").forEach { key ->
            val arr = args.optJSONArray(key)
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val v = arr.optString(i).trim()
                    if (v.isNotEmpty()) targets += v
                }
            }
        }
        return targets.toList()
    }

    private suspend fun handleFocusDiscipline(ctx: Context, args: JSONObject): JSONObject {
        val action = args.optString("action", "status").trim().lowercase()
        return when (action) {
            "status", "overlay_status" -> {
                val st = LifeMonitorPreferences.getActiveFocusState(ctx)
                val excuse = LifeMonitorPreferences.getActiveExcuse(ctx)
                val manual = LifeMonitorPreferences.getManualBlockedApps(ctx)
                val manualArr = JSONArray().apply {
                    manual.values.forEach { entry ->
                        put(
                            JSONObject()
                                .put("packageName", entry.packageName)
                                .put("appLabel", entry.appLabel)
                                .put("reason", entry.reason)
                                .put("untilMs", entry.untilMs)
                        )
                    }
                }
                val exempt = LifeMonitorPreferences.getFocusExemptPackages(ctx)
                val overlayShowing = InstantBlockShieldOverlay.isShowing()
                val overlayPkg = InstantBlockShieldOverlay.currentBlockedPackage()
                JSONObject()
                    .put("success", true)
                    .put("activeFocus", st.isActive)
                    .put("mode", st.mode)
                    .put("title", st.title)
                    .put("awaitingEndConfirmation", st.awaitingEndConfirmation)
                    .put("strikeLevel", LifeMonitorPreferences.getStrikeLevel(ctx))
                    .put("activeExcuse", excuse.orEmpty())
                    .put("overlayShowing", overlayShowing)
                    .put("overlayPackage", overlayPkg)
                    .put("manuallyBlockedApps", manualArr)
                    .put("focusExemptPackages", JSONArray(exempt.toList()))
                    .put("distractionPackages", JSONArray(LifeMonitorPreferences.getDistractionPackages(ctx).toList()))
                    .put("dailyLimitMinutes", LifeMonitorPreferences.getDailyDistractionLimitMinutes(ctx))
                    .put("normalBaselineMinutes", LifeMonitorPreferences.getNormalDailyScreenTimeMinutes(ctx))
                    .put(
                        "message",
                        "focus=${st.mode}, overlayShowing=$overlayShowing ($overlayPkg), manualLocks=${manual.values.joinToString { it.appLabel }.ifBlank { "none" }}, strike=${LifeMonitorPreferences.getStrikeLevel(ctx)}, normalBaseline=${LifeMonitorPreferences.getNormalDailyScreenTimeMinutes(ctx)}m, excuse=${excuse.orEmpty()}"
                    )
            }
            "start_class" -> FocusAndDisciplineController.startFocusSession(
                ctx,
                FocusAndDisciplineController.MODE_CLASS,
                args.optString("title", "Class Session"),
                args.optInt("duration_minutes", 60),
                args.optLong("task_id", 0L),
                requireEndConfirmation = true
            )
            "end_class" -> FocusAndDisciplineController.endFocusSession(
                ctx,
                confirmedByUser = args.optBoolean("confirmed", false)
            )
            "start_office" -> FocusAndDisciplineController.startFocusSession(
                ctx,
                FocusAndDisciplineController.MODE_OFFICE,
                args.optString("title", "Office Focus Block"),
                args.optInt("duration_minutes", 120),
                args.optLong("task_id", 0L),
                requireEndConfirmation = false
            )
            "end_office" -> FocusAndDisciplineController.endFocusSession(ctx, confirmedByUser = true)
            "start_panic_focus" -> FocusAndDisciplineController.startFocusSession(
                ctx,
                FocusAndDisciplineController.MODE_PANIC_FOCUS,
                args.optString("title", "High-Focus Session"),
                args.optInt("duration_minutes", 45),
                args.optLong("task_id", 0L),
                requireEndConfirmation = false
            )
            "end_panic_focus", "stop_focus", "end_focus" -> FocusAndDisciplineController.endFocusSession(
                ctx,
                confirmedByUser = true,
                isEmergencyOverride = args.optBoolean("emergency_override", false),
                overrideReason = args.optString("reason", "Owner ended focus mode")
            )
            "block_app", "block_apps" -> {
                val targets = collectTargetApps(args)
                if (targets.isEmpty()) {
                    JSONObject()
                        .put("success", false)
                        .put("message", "Specify app_name or package to block.")
                } else {
                    FocusAndDisciplineController.blockSpecificApps(
                        ctx = ctx,
                        rawTargets = targets,
                        durationMinutes = args.optInt("duration_minutes", 0),
                        reason = args.optString("reason", "")
                    )
                }
            }
            "unblock_app", "unblock_apps" -> {
                val targets = collectTargetApps(args)
                if (args.optBoolean("all", false)) {
                    FocusAndDisciplineController.unblockAllBlockedApps(
                        ctx = ctx,
                        reason = args.optString("reason", "")
                    )
                } else {
                    FocusAndDisciplineController.unblockSpecificApps(
                        ctx = ctx,
                        rawTargets = targets,
                        reason = args.optString("reason", "")
                    )
                }
            }
            "dismiss_overlay", "hide_overlay", "remove_overlay" -> {
                val activePkg = InstantBlockShieldOverlay.currentBlockedPackage()
                val alsoUnblock = args.optBoolean("unblock_current", false)
                if (alsoUnblock && activePkg.isNotBlank()) {
                    FocusAndDisciplineController.unblockSpecificApps(
                        ctx = ctx,
                        rawTargets = listOf(activePkg),
                        reason = args.optString("reason", "Owner requested overlay removal")
                    )
                } else {
                    if (activePkg.isNotBlank()) {
                        InstantBlockShieldOverlay.suppressTransientEventsForPackage(activePkg, 2500L)
                    }
                    InstantBlockShieldOverlay.dismiss()
                    FocusBlockerActivity.finishIfActiveFor()
                    JSONObject()
                        .put("success", true)
                        .put("overlayShowing", InstantBlockShieldOverlay.isShowing())
                        .put("overlayDismissed", !InstantBlockShieldOverlay.isShowing())
                        .put("previousPackage", activePkg)
                        .put("message", "Blocking overlay dismissed cleanly.")
                }
            }
            "emergency_override" -> FocusAndDisciplineController.endFocusSession(
                ctx,
                confirmedByUser = true,
                isEmergencyOverride = true,
                overrideReason = args.optString("reason", "Owner requested emergency override")
            )
            "strike_check" -> FocusAndDisciplineController.evaluateStrikeDiscipline(
                ctx,
                explicitLevel = if (args.has("strike_level")) args.optInt("strike_level") else null
            )
            "grant_excuse" -> FocusAndDisciplineController.grantExcuse(
                ctx,
                reason = args.optString("reason", "Personal emergency / rest"),
                hours = args.optInt("hours", 12)
            )
            "configure_distractions" -> {
                val arr = args.optJSONArray("packages")
                if (arr != null && arr.length() > 0) {
                    val set = LinkedHashSet<String>()
                    for (i in 0 until arr.length()) {
                        val pkg = arr.optString(i).trim()
                        if (pkg.isNotEmpty()) set += pkg
                    }
                    if (set.isNotEmpty()) LifeMonitorPreferences.setDistractionPackages(ctx, set)
                }
                if (args.has("daily_limit_minutes")) {
                    LifeMonitorPreferences.setDailyDistractionLimitMinutes(ctx, args.optInt("daily_limit_minutes", 90))
                }
                if (args.has("normal_screentime_minutes")) {
                    LifeMonitorPreferences.setNormalDailyScreenTimeMinutes(
                        ctx,
                        args.optInt("normal_screentime_minutes", LifeMonitorPreferences.DEFAULT_NORMAL_SCREENTIME_MINUTES)
                    )
                }
                JSONObject()
                    .put("success", true)
                    .put("distractionPackages", JSONArray(LifeMonitorPreferences.getDistractionPackages(ctx).toList()))
                    .put("dailyLimitMinutes", LifeMonitorPreferences.getDailyDistractionLimitMinutes(ctx))
                    .put("normalBaselineMinutes", LifeMonitorPreferences.getNormalDailyScreenTimeMinutes(ctx))
                    .put("message", "Distraction guard packages, daily limit & 5h normal screentime baseline updated.")
            }
            else -> JSONObject().put("success", false).put("message", "Unsupported action: $action")
        }
    }

    private fun decl(
        name: String,
        desc: String,
        props: List<Triple<String, String, String>>,
        required: List<String> = emptyList(),
        arrayItems: Map<String, JSONObject> = emptyMap()
    ): JSONObject {
        val p = JSONObject()
        props.forEach { (k, type, d) ->
            val propObj = JSONObject().put("type", type).put("description", d)
            arrayItems[k]?.let { propObj.put("items", it) }
            p.put(k, propObj)
        }
        val params = JSONObject().put("type", "OBJECT").put("properties", p)
        if (required.isNotEmpty()) params.put("required", JSONArray(required))
        return JSONObject().put("name", name).put("description", desc).put("parameters", params)
    }

    fun declarations(): List<JSONObject> = listOf(
        decl(
            "life_activity_monitor",
            "Read-only OS telemetry sensor & longitudinal behavioral trend analyzer: daily/weekly usage, sleep/inactivity windows, in-app sub-activity breakdown (Reels/Shorts/Stories/DMs), multi-day trend interventions, relax/dismiss controls, and privacy pause/wipe.",
            listOf(
                Triple("action", "STRING", "status, summary, daily_report, weekly_report, sleep_report, behavior_trends, run_behavior_analysis, active_interventions, in_app_breakdown, relax_intervention, dismiss_intervention, pause_monitoring, resume_monitoring, clear_data"),
                Triple("window_days", "INTEGER", "Longitudinal analysis window in days (7-30, default 14)"),
                Triple("min_days", "INTEGER", "Minimum active days before restriction decision (3-14, default 5)"),
                Triple("target", "STRING", "Intervention ID or package name for relax_intervention/dismiss_intervention"),
                Triple("date_key", "STRING", "yyyy-MM-dd date filter for in_app_breakdown"),
                Triple("reason", "STRING", "Optional reason for relax_intervention/dismiss_intervention"),
                Triple("confirmed", "BOOLEAN", "Required true only after explicit user confirmation for clear_data")
            ),
            listOf("action")
        ),
        decl(
            "routine_scheduler",
            "Mission & AlarmManager schedule store: create/design custom missions, classes, office blocks, trigger times (English/Sleep), track completion or missed-task rescheduling, and inspect wake telemetry.",
            listOf(
                Triple("action", "STRING", "list, add_task, design_mission, complete_task, miss_task, reschedule_task, delete_task, configure_triggers, trigger_morning_check"),
                Triple("title", "STRING", "Mission or task title"),
                Triple("category", "STRING", "SLEEP, STUDY, ENGLISH, CLASS, OFFICE, MISSION, BREAK, GENERAL"),
                Triple("hour", "INTEGER", "Start hour 0-23"),
                Triple("minute", "INTEGER", "Start minute 0-59"),
                Triple("duration_minutes", "INTEGER", "Duration in minutes"),
                Triple("task_id", "INTEGER", "Existing task ID"),
                Triple("reason", "STRING", "User reason for missing/rescheduling"),
                Triple("auto_focus_mode", "STRING", "NONE, CLASS, OFFICE, STUDY, PANIC_FOCUS"),
                Triple("unlocked_now", "BOOLEAN", "True when triggered immediately on verified unlock")
            ),
            listOf("action")
        ),
        decl(
            "english_tutor",
            "Room progress & history tracker for ARKITAK's AI-led English coaching: fetches previously learned/due words so AI avoids repeats and creates fresh lessons, logs taught words, and records sentence/quiz outcomes.",
            listOf(
                Triple("action", "STRING", "get_session_context, record_taught_words, record_practice_result, progress"),
                Triple("count", "INTEGER", "Requested batch size 5-10"),
                Triple("words", "ARRAY", "Word lesson objects generated by AI to save"),
                Triple("word", "STRING", "Target English word for record_practice_result"),
                Triple("correct", "BOOLEAN", "AI evaluation result (true/false) for record_practice_result"),
                Triple("note", "STRING", "Short feedback/evaluation note to log")
            ),
            listOf("action"),
            arrayItems = mapOf(
                "words" to JSONObject()
                    .put("type", "OBJECT")
                    .put(
                        "properties",
                        JSONObject()
                            .put("word", JSONObject().put("type", "STRING").put("description", "English word"))
                            .put("bengali_meaning", JSONObject().put("type", "STRING").put("description", "Bengali meaning"))
                            .put("pronunciation_bn", JSONObject().put("type", "STRING").put("description", "Bengali pronunciation hint"))
                            .put("example", JSONObject().put("type", "STRING").put("description", "Example English sentence"))
                            .put("example_meaning_bn", JSONObject().put("type", "STRING").put("description", "Bengali translation of example"))
                    )
                    .put("required", JSONArray(listOf("word", "bengali_meaning")))
            )
        ),
        decl(
            "focus_discipline_mode",
            "System guardian & enforcement tool: Targeted single-app lock/unlock (block_app/unblock_app — locks ONLY the requested app(s) like YouTube without touching other apps!), overlay inspection/dismissal (overlay_status/dismiss_overlay), Class Mode, Office Mode, Temporary High-Focus Panic Mode (start_panic_focus/end_panic_focus), Strike telemetry/level, excuse exemptions, and distraction package guard.",
            listOf(
                Triple("action", "STRING", "status, overlay_status, dismiss_overlay, block_app, block_apps, unblock_app, unblock_apps, start_class, end_class, start_office, end_office, start_panic_focus, end_panic_focus, stop_focus, emergency_override, strike_check, grant_excuse, configure_distractions"),
                Triple("app_name", "STRING", "Target app name for block_app / unblock_app (e.g. 'YouTube', 'TikTok', 'Instagram')"),
                Triple("package", "STRING", "Optional exact Android package name for block_app / unblock_app"),
                Triple("packages", "ARRAY", "Optional list of app names or package names for block_apps / unblock_apps / configure_distractions"),
                Triple("all", "BOOLEAN", "True to unblock all manual locks when using unblock_apps"),
                Triple("unblock_current", "BOOLEAN", "True with dismiss_overlay to also unblock the currently shielded app"),
                Triple("title", "STRING", "Session title"),
                Triple("duration_minutes", "INTEGER", "Duration in minutes (0 or omitted for block_app means until unblocked)"),
                Triple("task_id", "INTEGER", "Optional routine task ID"),
                Triple("confirmed", "BOOLEAN", "Explicit owner confirmation for end_class"),
                Triple("strike_level", "INTEGER", "Optional explicit level 0-4 decided by AI"),
                Triple("reason", "STRING", "Reason for block_app, unblock_app, emergency_override, or grant_excuse"),
                Triple("hours", "INTEGER", "Excuse duration in hours"),
                Triple("daily_limit_minutes", "INTEGER", "Daily distraction limit in minutes"),
                Triple("normal_screentime_minutes", "INTEGER", "User normal daily screen time baseline in minutes (default 300 = 5h)")
            ),
            listOf("action"),
            arrayItems = mapOf("packages" to JSONObject().put("type", "STRING"))
        )
    )
}
