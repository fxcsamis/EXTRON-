package com.jarvis.assistant.automation.agent

import android.content.Context
import com.jarvis.assistant.automation.tools.ArkitakToolCatalog
import com.jarvis.assistant.automation.tools.ArkitakToolDispatcher
import com.jarvis.assistant.data.preferences.AppPreferences
import com.jarvis.assistant.gaming.data.GamingPreferencesStore
import com.jarvis.assistant.gaming.data.GamingRunMode
import com.jarvis.assistant.gaming.thermal.SmartCoolingEngine
import com.jarvis.assistant.lifemonitor.ActivityMonitoringEngine
import com.jarvis.assistant.lifemonitor.DisciplineEventEntity
import com.jarvis.assistant.lifemonitor.FocusAndDisciplineController
import com.jarvis.assistant.lifemonitor.LifeMonitorDatabase
import com.jarvis.assistant.lifemonitor.LifeMonitorPreferences
import com.jarvis.assistant.lifemonitor.LongTermBehaviorAnalyzer
import com.jarvis.assistant.longmem.LongMemory
import com.jarvis.assistant.terminal.GeminiText
import com.jarvis.assistant.thermal.ThermalMonitor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Hermes Full Closed-Loop Autonomous Intelligence Engine.
 *
 * Operates completely independently of Gemini Live WebSocket availability via WorkManager:
 * 1. Perception: Collects and persists digital activity & sleep context (when permitted & unpaused).
 * 2. Longitudinal Reasoning: Runs multi-day/multi-week behavioral trend analysis + auto-relax/escalation.
 * 3. Strike & Focus Enforcement: Recomputes strike discipline and caches live intervention guards.
 * 4. Thermal Protection: Monitors battery/SoC temperature and steps down Gaming Mode under heat.
 * 5. Audit & Transparency: Records every cycle to Room `DisciplineEventEntity` and `LongMemory.audit`.
 */
object AutonomousIntelligenceEngine {

    private const val PREFS = "arkitak_autonomous_intel"
    private const val K_ENABLED = "auto_intel_enabled"
    private const val K_LAST_CYCLE_MS = "last_cycle_at_ms"
    private const val K_LAST_CYCLE_JSON = "last_cycle_json"
    private const val K_CYCLE_HISTORY = "cycle_history_json"
    private const val K_LAST_LLM_REFLECT_MS = "last_llm_reflect_at_ms"
    private const val LLM_REFLECT_COOLDOWN_MS = 60L * 60_000L
    private const val MAX_HISTORY = 20

    private fun prefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean(K_ENABLED, true)

    fun setEnabled(ctx: Context, enabled: Boolean) {
        prefs(ctx).edit().putBoolean(K_ENABLED, enabled).apply()
    }

    suspend fun runAutonomousCycle(
        ctx: Context,
        nowMs: Long = System.currentTimeMillis()
    ): JSONObject = withContext(Dispatchers.IO) {
        val app = ctx.applicationContext
        if (!isEnabled(app)) {
            return@withContext JSONObject()
                .put("success", true)
                .put("enabled", false)
                .put("skipped", true)
                .put("message", "Autonomous Intelligence is disabled by user preference.")
        }

        val paused = LifeMonitorPreferences.isMonitoringPaused(app)
        val usageGranted = ActivityMonitoringEngine.hasUsageAccessPermission(app)
        var usageSynced = false
        if (!paused && usageGranted) {
            runCatching {
                ActivityMonitoringEngine.syncTodayAndPersist(app, nowMs)
                usageSynced = true
            }
        }

        val behaviorReport = LongTermBehaviorAnalyzer.runAnalysisAndUpdateInterventions(
            ctx = app,
            windowDays = LongTermBehaviorAnalyzer.DEFAULT_WINDOW_DAYS,
            minDaysForDecision = LongTermBehaviorAnalyzer.DEFAULT_MIN_DAYS_FOR_DECISION,
            nowMs = nowMs
        )
        FocusAndDisciplineController.refreshActiveInterventionsCache(behaviorReport.activeInterventions)

        val strikeJson = FocusAndDisciplineController.evaluateStrikeDiscipline(app, nowMs = nowMs)

        val thermalSnap = ThermalMonitor.snapshot(app)
        val thermalLevel = ThermalMonitor.levelOf(thermalSnap)
        val gamingPrefs = GamingPreferencesStore.getInstance(app)
        val activeRunMode = gamingPrefs.activeRunMode.value
        var coolingTriggered = false
        var coolingNote = "Thermal normal (${thermalSnap.tempC}C)"
        if (thermalLevel >= ThermalMonitor.Level.HOT) {
            val report = SmartCoolingEngine.runSmartCoolingPass(
                context = app,
                aggressive = thermalLevel >= ThermalMonitor.Level.SEVERE
            )
            coolingTriggered = true
            coolingNote = "Cooling triggered at ${thermalLevel.name}: ${report.actionsTaken.joinToString("; ")}"
        }

        val summary = buildString {
            append("Autonomous cycle: daysObserved=${behaviorReport.distinctDaysObserved}")
            append(", baseline=${behaviorReport.normalBaselineMinutes}m")
            append(", daysOverBaseline=${behaviorReport.daysOverNormalBaseline}")
            if (behaviorReport.postBaselineDeepAnalysisActive) append(" (POST-5H DEEP ANALYSIS)")
            append(", activeInterventions=${behaviorReport.activeInterventions.size}")
            append(", relaxed=${behaviorReport.relaxedCount}")
            append(", escalated=${behaviorReport.escalatedCount}")
            append(", strike=${strikeJson.optInt("strikeLevel", 0)}/4")
            append(", thermal=${thermalLevel.name}(${String.format(Locale.US, "%.1f", thermalSnap.tempC)}C)")
            if (activeRunMode != GamingRunMode.BALANCED) append(", gameMode=${activeRunMode.name}")
            if (coolingTriggered) append(", cooling=RUN")
        }

        val cycleObj = JSONObject()
            .put("success", true)
            .put("enabled", true)
            .put("timestampMs", nowMs)
            .put("usageSynced", usageSynced)
            .put("monitoringPaused", paused)
            .put("distinctDaysObserved", behaviorReport.distinctDaysObserved)
            .put("normalBaselineMinutes", behaviorReport.normalBaselineMinutes)
            .put("avgDailyScreenTimeMinutes", behaviorReport.avgDailyScreenTimeMinutes)
            .put("daysOverNormalBaseline", behaviorReport.daysOverNormalBaseline)
            .put("postBaselineDeepAnalysis", behaviorReport.postBaselineDeepAnalysisActive)
            .put("trendsAnalyzed", behaviorReport.trends.size)
            .put("activeInterventions", behaviorReport.activeInterventions.size)
            .put("relaxedCount", behaviorReport.relaxedCount)
            .put("escalatedCount", behaviorReport.escalatedCount)
            .put("strikeLevel", strikeJson.optInt("strikeLevel", 0))
            .put("thermalLevel", thermalLevel.name)
            .put("batteryTempC", thermalSnap.tempC.toDouble())
            .put("coolingTriggered", coolingTriggered)
            .put("coolingNote", coolingNote)
            .put("message", summary)

        runCatching {
            LifeMonitorDatabase.getInstance(app).disciplineEventDao().insert(
                DisciplineEventEntity(
                    timestampMs = nowMs,
                    dateKey = LifeMonitorPreferences.dateKey(nowMs),
                    eventType = "AUTO_INTEL_CYCLE",
                    title = "Autonomous Intelligence Cycle",
                    details = summary,
                    distractionBlockedCount = behaviorReport.activeInterventions.size
                )
            )
        }
        // Optional bounded AI reflection when elevated risk/heat/post-5h triggers and API key is configured
        val strikeLevel = strikeJson.optInt("strikeLevel", 0)
        val shouldReflect = (behaviorReport.postBaselineDeepAnalysisActive ||
            strikeLevel >= 2 ||
            behaviorReport.escalatedCount > 0 ||
            thermalLevel >= ThermalMonitor.Level.HOT)
        val lastReflectAt = prefs(app).getLong(K_LAST_LLM_REFLECT_MS, 0L)
        val apiKey = runCatching { AppPreferences(app).apiKey.trim() }.getOrDefault("")
        if (shouldReflect && apiKey.isNotBlank() && (nowMs - lastReflectAt) >= LLM_REFLECT_COOLDOWN_MS) {
            runCatching {
                val reflection = GeminiText.chatWithTools(
                    ctx = app,
                    apiKey = apiKey,
                    system = "You are ARKITAK's silent background Autonomous Intelligence engine. Review the telemetry below. Only if genuinely helpful, call `feedback_note` or `remember_fact` with one concise adaptive observation (1-2 lines), then finish cleanly. Do not disturb audio or UI.",
                    turns = listOf("user" to "Cycle summary: $summary\nCooling: $coolingNote"),
                    tools = ArkitakToolCatalog.allFunctionDeclarationsArray(),
                    maxToolRounds = 3
                ) { toolName, toolArgs ->
                    ArkitakToolDispatcher.execute(
                        ctx = app,
                        name = toolName,
                        args = toolArgs,
                        origin = ArkitakToolDispatcher.Origin.AUTONOMOUS_AGENT,
                        ownerVerified = true
                    )
                }
                if (!reflection.text.isNullOrBlank() || reflection.toolCalls.isNotEmpty()) {
                    prefs(app).edit().putLong(K_LAST_LLM_REFLECT_MS, nowMs).apply()
                    reflection.text?.trim()?.takeIf { it.isNotBlank() }?.let { note ->
                        cycleObj.put("aiReflection", note.take(280))
                    }
                }
            }
        }

        LongMemory.audit(app, "autonomous_intelligence", true, summary)
        persistCycle(app, nowMs, cycleObj)
        cycleObj
    }

    suspend fun handleToolCommand(ctx: Context, args: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        val app = ctx.applicationContext
        val action = args.optString("action", "status").trim().lowercase(Locale.ROOT)
        when (action) {
            "enable" -> {
                setEnabled(app, true)
                AutonomousIntelligenceWorker.schedulePeriodic(app)
                JSONObject()
                    .put("success", true)
                    .put("enabled", true)
                    .put("message", "Autonomous Intelligence enabled and periodic worker scheduled.")
            }
            "disable" -> {
                setEnabled(app, false)
                JSONObject()
                    .put("success", true)
                    .put("enabled", false)
                    .put("message", "Autonomous Intelligence paused.")
            }
            "run_cycle", "run", "analyze" -> runAutonomousCycle(app)
            "history" -> {
                val arr = loadHistory(app)
                JSONObject()
                    .put("success", true)
                    .put("count", arr.length())
                    .put("history", arr)
                    .put("message", "${arr.length()} autonomous cycle(s) recorded.")
            }
            else -> statusJson(app)
        }
    }

    fun statusJson(ctx: Context): JSONObject {
        val app = ctx.applicationContext
        val p = prefs(app)
        val lastMs = p.getLong(K_LAST_CYCLE_MS, 0L)
        val lastObj = try {
            p.getString(K_LAST_CYCLE_JSON, null)?.let { JSONObject(it) }
        } catch (_: Exception) {
            null
        }
        val historyLen = loadHistory(app).length()
        val enabled = isEnabled(app)
        val msg = if (lastObj != null) {
            "Enabled=$enabled | Last cycle: ${lastObj.optString("message")}"
        } else {
            "Enabled=$enabled | Autonomous worker scheduled (no completed cycle recorded yet)."
        }
        return JSONObject()
            .put("success", true)
            .put("enabled", enabled)
            .put("lastCycleAtMs", lastMs)
            .put("historyCount", historyLen)
            .apply { if (lastObj != null) put("lastCycle", lastObj) }
            .put("message", msg)
    }

    private fun persistCycle(app: Context, nowMs: Long, cycleObj: JSONObject) {
        val arr = loadHistory(app)
        arr.put(
            JSONObject()
                .put("timestampMs", nowMs)
                .put("activeInterventions", cycleObj.optInt("activeInterventions", 0))
                .put("relaxedCount", cycleObj.optInt("relaxedCount", 0))
                .put("escalatedCount", cycleObj.optInt("escalatedCount", 0))
                .put("strikeLevel", cycleObj.optInt("strikeLevel", 0))
                .put("thermalLevel", cycleObj.optString("thermalLevel", "NORMAL"))
                .put("message", cycleObj.optString("message", ""))
        )
        val trimmed = JSONArray()
        val start = (arr.length() - MAX_HISTORY).coerceAtLeast(0)
        for (i in start until arr.length()) {
            arr.optJSONObject(i)?.let { trimmed.put(it) }
        }
        prefs(app).edit()
            .putLong(K_LAST_CYCLE_MS, nowMs)
            .putString(K_LAST_CYCLE_JSON, cycleObj.toString())
            .putString(K_CYCLE_HISTORY, trimmed.toString())
            .apply()
    }

    private fun loadHistory(app: Context): JSONArray = try {
        JSONArray(prefs(app).getString(K_CYCLE_HISTORY, "[]"))
    } catch (_: Exception) {
        JSONArray()
    }
}
