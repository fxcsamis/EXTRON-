package com.jarvis.assistant.lifemonitor

import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.jarvis.assistant.databinding.ActivityDailyLifeDashboardBinding
import com.jarvis.assistant.ui.popup.HudDialogBuilder
import com.jarvis.assistant.ui.popup.HudPopup
import com.jarvis.assistant.util.ThemeManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class DailyLifeDashboardActivity : AppCompatActivity() {

    private lateinit var binding: ActivityDailyLifeDashboardBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeManager.applyTheme(this)
        super.onCreate(savedInstanceState)
        binding = ActivityDailyLifeDashboardBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ThemeManager.applyDynamicBackground(binding.root)

        binding.btnBack.setOnClickListener { finish() }

        binding.switchMonitoringActive.setOnCheckedChangeListener { _, isChecked ->
            val targetPaused = !isChecked
            if (LifeMonitorPreferences.isMonitoringPaused(this) != targetPaused) {
                LifeMonitorPreferences.setMonitoringPaused(this, targetPaused)
                refreshDashboard()
            }
        }

        binding.btnGrantUsageAccess.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
            } catch (_: Throwable) {
                HudPopup.toast(this, "Open Settings > Usage Access and enable ARKITAK.")
            }
        }

        binding.btnWipeLifeData.setOnClickListener {
            HudDialogBuilder(this)
                .setTitle("Clear Local Activity Data")
                .setMessage("সব লোকাল Activity, Sleep, Schedule ও English Learning ইতিহাস মুছে ফেলবে? (অন্য মেমোরি অপরিবর্তিত থাকবে)")
                .setPositiveButton("Clear All") { _, _ ->
                    lifecycleScope.launch {
                        withContext(Dispatchers.IO) { LifeMonitorDatabase.wipeAllLocalData(this@DailyLifeDashboardActivity) }
                        HudPopup.toast(this@DailyLifeDashboardActivity, "Local activity history cleared.")
                        refreshDashboard()
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        binding.btnDailyReport.setOnClickListener {
            lifecycleScope.launch {
                val rep = withContext(Dispatchers.IO) { DailyWeeklyReportEngine.buildDailyReport(this@DailyLifeDashboardActivity) }
                showTextDialog("Daily Activity Report", rep.optString("message"))
            }
        }

        binding.btnWeeklyReport.setOnClickListener {
            lifecycleScope.launch {
                val rep = withContext(Dispatchers.IO) { DailyWeeklyReportEngine.buildWeeklyReport(this@DailyLifeDashboardActivity) }
                showTextDialog("Weekly Analysis Report", rep.optString("message"))
            }
        }

        binding.btnRunBehaviorAnalysis.setOnClickListener {
            lifecycleScope.launch {
                val rep = withContext(Dispatchers.IO) {
                    LongTermBehaviorAnalyzer.runAnalysisAndUpdateInterventions(this@DailyLifeDashboardActivity)
                }
                showTextDialog("Multi-Day Behavioral Analysis", rep.summaryMessage)
                refreshDashboard()
            }
        }

        binding.btnStartClassFocus.setOnClickListener {
            lifecycleScope.launch {
                val res = withContext(Dispatchers.IO) {
                    com.arkotak.guardian.focus.FocusEngine.startFocus(
                        context = this@DailyLifeDashboardActivity,
                        profile = com.arkotak.guardian.core.GuardianConstants.FOCUS_PROFILE_CLASS,
                        durationMinutes = 60
                    )
                }
                HudPopup.toast(this@DailyLifeDashboardActivity, res.message)
                refreshDashboard()
            }
        }

        binding.btnStartOfficeFocus.setOnClickListener {
            lifecycleScope.launch {
                val res = withContext(Dispatchers.IO) {
                    com.arkotak.guardian.focus.FocusEngine.startFocus(
                        context = this@DailyLifeDashboardActivity,
                        profile = com.arkotak.guardian.core.GuardianConstants.FOCUS_PROFILE_OFFICE,
                        durationMinutes = 120
                    )
                }
                HudPopup.toast(this@DailyLifeDashboardActivity, res.message)
                refreshDashboard()
            }
        }

        binding.btnStartPanicFocus.setOnClickListener {
            lifecycleScope.launch {
                val res = withContext(Dispatchers.IO) {
                    com.arkotak.guardian.focus.FocusEngine.startFocus(
                        context = this@DailyLifeDashboardActivity,
                        profile = com.arkotak.guardian.core.GuardianConstants.FOCUS_PROFILE_DEEP_WORK_50,
                        durationMinutes = 45
                    )
                }
                HudPopup.toast(this@DailyLifeDashboardActivity, res.message)
                refreshDashboard()
            }
        }

        binding.btnEmergencyOverride.setOnClickListener {
            lifecycleScope.launch {
                val res = withContext(Dispatchers.IO) {
                    com.arkotak.guardian.focus.FocusEngine.endFocus(
                        context = this@DailyLifeDashboardActivity,
                        confirmed = true,
                        reason = "Dashboard Override"
                    )
                }
                withContext(Dispatchers.IO) {
                    com.arkotak.guardian.strike.StrikeModeEngine.grantEmergencyException(
                        context = this@DailyLifeDashboardActivity,
                        durationMinutes = 60,
                        reason = "Dashboard Emergency Override"
                    )
                }
                HudPopup.toast(this@DailyLifeDashboardActivity, res.message)
                refreshDashboard()
            }
        }

        binding.btnCheckStrike.setOnClickListener {
            lifecycleScope.launch {
                val st = withContext(Dispatchers.IO) {
                    com.arkotak.guardian.strike.StrikeModeEngine.evaluateStrike(this@DailyLifeDashboardActivity)
                }
                val body = "Stage: ${st.stage.label}\nUsage: ${st.todayScreenTimeMinutes}m / ${st.dailyLimitMinutes}m (${st.usagePercent}%)\nShield Score: ${st.shieldScore}/100"
                showTextDialog("Arkotak Guardian Strike Status", body)
                refreshDashboard()
            }
        }

        binding.btnStartEnglishSession.setOnClickListener {
            lifecycleScope.launch {
                val rep = withContext(Dispatchers.IO) {
                    EnglishTutorEngine.getProgressReport(this@DailyLifeDashboardActivity)
                }
                val recent = rep.optJSONArray("recentWords")
                val body = buildString {
                    append(rep.optString("summary")).append("\n\n")
                    if (recent != null && recent.length() > 0) {
                        append("Recent Logged Words (taught dynamically by ARKITAK):\n")
                        for (i in 0 until recent.length()) {
                            val w = recent.getJSONObject(i)
                            append("• ${w.optString("word")} — ${w.optString("bengaliMeaning")} (mastery ${w.optInt("masteryLevel")}/5)\n")
                        }
                    } else {
                        append("No words logged yet. Ask ARKITAK in voice/chat to start your 3:00 PM English Coaching session!")
                    }
                }
                showTextDialog("English Learning Progress", body)
                refreshDashboard()
            }
        }

        binding.btnAddRoutineTask.setOnClickListener { showAddTaskDialog() }
    }

    override fun onResume() {
        super.onResume()
        refreshDashboard()
    }

    private fun refreshDashboard() {
        val paused = LifeMonitorPreferences.isMonitoringPaused(this)
        val usageGranted = ActivityMonitoringEngine.hasUsageAccessPermission(this)
        binding.switchMonitoringActive.isChecked = !paused
        binding.btnGrantUsageAccess.visibility = if (usageGranted) View.GONE else View.VISIBLE
        binding.tvMonitoringStatus.text = when {
            paused -> "Paused by user (No data collected)"
            !usageGranted -> "Usage Access missing — tap 'Grant Usage Access'"
            else -> "Active • Local Room + Screen/Unlock Tracking ON"
        }

        val focus = com.arkotak.guardian.focus.FocusEngine.getStatus(this)
        val snap = com.arkotak.guardian.data.GuardianRepository.getInstance(this).dataStore.getHotSnapshot()
        binding.tvFocusStrikeStatus.text = buildString {
            append(if (focus.isActive) "Active Focus: ${focus.profileName} (${focus.remainingMinutes()}m left)" else "Focus: Idle")
            append("\nGuardian Strike: ${if (snap.strikeModeEnabled) "${snap.strikeDailyLimitMinutes}m/day cap" else "Disabled"}")
            if (snap.strikeExceptionUntilMs > System.currentTimeMillis() && snap.strikeExceptionReason.isNotBlank()) {
                append(" • Excused (${snap.strikeExceptionReason})")
            }
        }

        lifecycleScope.launch {
            val (summary, english, tasks) = withContext(Dispatchers.IO) {
                SmartRoutineScheduler.ensureDefaultsSeeded(this@DailyLifeDashboardActivity)
                Triple(
                    ActivityMonitoringEngine.syncTodayAndPersist(this@DailyLifeDashboardActivity),
                    EnglishTutorEngine.getProgressReport(this@DailyLifeDashboardActivity),
                    LifeMonitorDatabase.getInstance(this@DailyLifeDashboardActivity).routineTaskDao().getAll()
                )
            }
            val activeInterventions = withContext(Dispatchers.IO) {
                LifeMonitorDatabase.getInstance(this@DailyLifeDashboardActivity).behavioralInterventionDao().getActive()
            }

            val tf = SimpleDateFormat("hh:mm a", Locale.US)
            val sleepStr = if (summary.estimatedSleepStartMs > 0) tf.format(Date(summary.estimatedSleepStartMs)) else "Unconfirmed"
            val wakeStr = if (summary.estimatedWakeupMs > 0) tf.format(Date(summary.estimatedWakeupMs)) else "Unconfirmed"
            val totalMin = (summary.totalScreenTimeMs / 60_000L).toInt()
            val normalBaselineMin = LifeMonitorPreferences.getNormalDailyScreenTimeMinutes(this@DailyLifeDashboardActivity)
            val baselineState = if (totalMin > normalBaselineMin) {
                "+${totalMin - normalBaselineMin}m over ${normalBaselineMin / 60}h -> Deep Analysis ON"
            } else {
                "within ${normalBaselineMin / 60}h (${normalBaselineMin}m) normal baseline"
            }
            binding.tvSleepSummary.text =
                "Sleep: $sleepStr (${summary.confidenceLevel}) • Wake: $wakeStr\n" +
                    "Today Screen Time: ${totalMin}m ($baselineState)\n" +
                    "Social: ${summary.socialMinutes}m | Reels: ${summary.reelsMinutes}m | Games: ${summary.gamingMinutes}m\n" +
                    summary.confidenceReason

            binding.tvBehaviorTrendsStatus.text = if (activeInterventions.isEmpty()) {
                "No active trend interventions yet (5h baseline monitoring • multi-day minimum ${LongTermBehaviorAnalyzer.DEFAULT_MIN_DAYS_FOR_DECISION} days)."
            } else {
                activeInterventions.joinToString("\n") {
                    "• ${it.targetLabel} [${it.subActivity}] -> ${it.interventionType} (${it.status})"
                }
            }

            binding.tvEnglishProgress.text = english.optString("summary")
            renderRoutineTasks(tasks)
        }
    }

    private fun renderRoutineTasks(tasks: List<RoutineTaskEntity>) {
        val list = binding.layoutRoutineList
        list.removeAllViews()
        val today = LifeMonitorPreferences.dateKey()
        val dp = resources.displayMetrics.density
        tasks.forEach { task ->
            val effectiveMin = if (task.rescheduledMinuteOfDay >= 0) task.rescheduledMinuteOfDay else task.startMinuteOfDay
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, (8 * dp).toInt(), 0, (10 * dp).toInt())
            }
            val titleView = TextView(this).apply {
                val mark = when {
                    task.lastCompletedDateKey == today -> "✓ "
                    task.lastMissedDateKey == today -> "↻ "
                    else -> "• "
                }
                text = "$mark${task.title} (${task.category}) — ${SmartRoutineScheduler.formatMin(effectiveMin)} (${task.durationMinutes}m)"
                textSize = 14f
            }
            val btnRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            val btnDone = Button(this).apply {
                text = "Done"
                isAllCaps = false
                minimumHeight = (48 * dp).toInt()
                setOnClickListener {
                    lifecycleScope.launch {
                        val r = withContext(Dispatchers.IO) { SmartRoutineScheduler.markTaskCompleted(this@DailyLifeDashboardActivity, task.id) }
                        HudPopup.toast(this@DailyLifeDashboardActivity, r.optString("message"))
                        refreshDashboard()
                    }
                }
            }
            val btnMiss = Button(this).apply {
                text = "Reschedule"
                isAllCaps = false
                minimumHeight = (48 * dp).toInt()
                setOnClickListener {
                    lifecycleScope.launch {
                        val r = withContext(Dispatchers.IO) {
                            SmartRoutineScheduler.markTaskMissedAndSuggestReschedule(
                                this@DailyLifeDashboardActivity, task.id, "Rescheduled by user"
                            )
                        }
                        HudPopup.toast(this@DailyLifeDashboardActivity, r.optString("message"), long = true)
                        refreshDashboard()
                    }
                }
            }
            btnRow.addView(btnDone)
            btnRow.addView(btnMiss)
            row.addView(titleView)
            row.addView(btnRow)
            list.addView(row)
        }
    }

    private fun showAddTaskDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (16 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
        }
        val etTitle = EditText(this).apply { hint = "Task Title (e.g., Physics Class)" }
        val spinnerCat = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@DailyLifeDashboardActivity,
                android.R.layout.simple_spinner_dropdown_item,
                listOf("CLASS", "OFFICE", "STUDY", "ENGLISH", "BREAK", "SLEEP")
            )
        }
        val etHour = EditText(this).apply {
            hint = "Start Hour (0-23, e.g., 10)"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
        }
        val etMinute = EditText(this).apply {
            hint = "Start Minute (0-59, default 0)"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
        }
        val etDur = EditText(this).apply {
            hint = "Duration minutes (e.g., 60)"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
        }
        box.addView(etTitle)
        box.addView(spinnerCat)
        box.addView(etHour)
        box.addView(etMinute)
        box.addView(etDur)

        HudDialogBuilder(this)
            .setTitle("Add Smart Routine Slot")
            .setView(box)
            .setPositiveButton("Save") { _, _ ->
                val title = etTitle.text?.toString().orEmpty().trim()
                val cat = spinnerCat.selectedItem?.toString() ?: "STUDY"
                val h = etHour.text?.toString()?.toIntOrNull() ?: 10
                val m = etMinute.text?.toString()?.toIntOrNull() ?: 0
                val dur = etDur.text?.toString()?.toIntOrNull() ?: 60
                lifecycleScope.launch {
                    val res = withContext(Dispatchers.IO) {
                        SmartRoutineScheduler.addOrUpdateTask(
                            this@DailyLifeDashboardActivity, title, cat, h, m, dur
                        )
                    }
                    HudPopup.toast(this@DailyLifeDashboardActivity, res.optString("message"))
                    refreshDashboard()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showTextDialog(title: String, body: String) {
        HudDialogBuilder(this)
            .setTitle(title)
            .setMessage(body)
            .setPositiveButton("Close", null)
            .show()
    }
}
