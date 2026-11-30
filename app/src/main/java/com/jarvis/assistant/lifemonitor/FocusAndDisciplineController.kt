package com.jarvis.assistant.lifemonitor

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Phases 6, 7 & 8 — Guardian & Enforcement Controller for Focus, Strike Levels,
 * Temporary High-Focus Panic Mode, Notification Filtering, and Respectful Excuses.
 *
 * ZERO hardcoded coaching lectures or static plans:
 * Exposes real device/system guard controls + factual strike/distraction telemetry so
 * ARKITAK's AI brain crafts personalized coaching, missions, and recovery plans itself.
 *
 * SAFETY & HONESTY GUARANTEES:
 * - Temporary High-Focus Panic Mode NEVER permanently locks the phone or bypasses Android security.
 * - Emergency calls & Emergency Override remain accessible at all times.
 */
object FocusAndDisciplineController {

    const val MODE_NONE = "NONE"
    const val MODE_CLASS = "CLASS"
    const val MODE_OFFICE = "OFFICE"
    const val MODE_STUDY = "STUDY"
    const val MODE_PANIC_FOCUS = "PANIC_FOCUS"

    private val SAFE_EMERGENCY_PREFIXES = listOf(
        "com.android.dialer",
        "com.google.android.dialer",
        "com.samsung.android.dialer",
        "com.android.phone",
        "com.android.server.telecom",
        "com.android.emergency",
        "com.android.systemui"
    )

    enum class LiveScreenDecision {
        ALLOW,
        EXIT_SUB_ACTIVITY,
        BLOCK_FULL_APP
    }

    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cacheLoaded = AtomicBoolean(false)
    private val activeInterventionsById = ConcurrentHashMap<String, BehavioralInterventionEntity>()

    @Volatile
    private var lastBlockerLaunchMs = 0L

    @Volatile
    private var lastBackBlockMs = 0L

    fun isEmergencyOrSystemApp(
        pkg: String,
        selfPkg: String,
        launcherPackages: Set<String> = emptySet()
    ): Boolean {
        if (pkg.isBlank() || pkg == selfPkg) return true
        if (pkg in launcherPackages) return true
        val lower = pkg.lowercase(Locale.US)
        if ("inputmethod" in lower || "keyboard" in lower || "launcher" in lower ||
            lower == "com.miui.home" || lower.endsWith(".home") || lower == "android"
        ) {
            return true
        }
        return SAFE_EMERGENCY_PREFIXES.any { lower.startsWith(it) }
    }

    fun isPackageBlockedNow(
        ctx: Context,
        pkg: String,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (pkg.isBlank()) return false
        val app = ctx.applicationContext
        val launchers = LifeMonitorPreferences.getLauncherPackages(app)
        if (isEmergencyOrSystemApp(pkg, app.packageName, launchers)) return false

        val manualEntry = LifeMonitorPreferences.getManualBlockedApps(app, nowMs)[pkg]
        if (manualEntry != null && manualEntry.isActive(nowMs)) return true

        val focus = LifeMonitorPreferences.getActiveFocusState(app)
        val strikeLevel = LifeMonitorPreferences.getStrikeLevel(app)
        val excuseActive = LifeMonitorPreferences.getActiveExcuse(app, nowMs) != null
        val distractions = LifeMonitorPreferences.getDistractionPackages(app)
        val exemptPackages = LifeMonitorPreferences.getFocusExemptPackages(app)
        val isDistractionPkg = pkg in distractions && pkg !in exemptPackages
        if (isDistractionPkg && (focus.isActive || (strikeLevel >= 3 && !excuseActive))) {
            return true
        }
        if (excuseActive) return false

        return activeInterventionsById.values.any {
            it.targetPackage == pkg && it.interventionType == "FULL_APP_RESTRICT"
        }
    }

    fun refreshActiveInterventionsCache(interventions: List<BehavioralInterventionEntity>) {
        activeInterventionsById.clear()
        interventions
            .filter { it.status in setOf("ACTIVE", "ESCALATED") && it.interventionType != "NONE" }
            .forEach { activeInterventionsById[it.id] = it }
        cacheLoaded.set(true)
    }

    fun ensureCacheLoadedAsync(ctx: Context) {
        if (cacheLoaded.get()) return
        val app = ctx.applicationContext
        bgScope.launch {
            runCatching {
                val active = LifeMonitorDatabase.getInstance(app).behavioralInterventionDao().getActive()
                refreshActiveInterventionsCache(active)
            }
        }
    }

    suspend fun startFocusSession(
        ctx: Context,
        mode: String,
        title: String,
        durationMinutes: Int,
        taskId: Long = 0L,
        requireEndConfirmation: Boolean = (mode == MODE_CLASS),
        nowMs: Long = System.currentTimeMillis()
    ): JSONObject {
        val app = ctx.applicationContext
        val normMode = when (mode.uppercase(Locale.US)) {
            MODE_CLASS, MODE_OFFICE, MODE_STUDY, MODE_PANIC_FOCUS -> mode.uppercase(Locale.US)
            else -> MODE_PANIC_FOCUS
        }
        val cleanDur = durationMinutes.coerceIn(5, 480)
        val endMs = nowMs + cleanDur * 60_000L

        LifeMonitorPreferences.setActiveFocusState(
            app,
            LifeMonitorPreferences.ActiveFocusState(
                mode = normMode,
                title = title.ifBlank { "$normMode Focus Session" },
                taskId = taskId,
                startedAtMs = nowMs,
                scheduledEndMs = endMs,
                awaitingEndConfirmation = requireEndConfirmation
            )
        )

        val dndEnabled = trySetPriorityDnd(app, enable = true)

        LifeMonitorDatabase.getInstance(app).disciplineEventDao().insert(
            DisciplineEventEntity(
                timestampMs = nowMs,
                dateKey = LifeMonitorPreferences.dateKey(nowMs),
                eventType = "FOCUS_${normMode}_START",
                title = "${normMode}: ${title.ifBlank { "Focus Session" }}",
                details = "Duration ${cleanDur}m, DND priority=$dndEnabled"
            )
        )

        return JSONObject()
            .put("success", true)
            .put("mode", normMode)
            .put("title", title.ifBlank { "$normMode Focus Session" })
            .put("durationMinutes", cleanDur)
            .put("dndPriorityApplied", dndEnabled)
            .put("emergencyOverrideSupported", true)
            .put("message", "$normMode active ($cleanDur min, priorityDnd=$dndEnabled).")
    }

    suspend fun endFocusSession(
        ctx: Context,
        confirmedByUser: Boolean,
        isEmergencyOverride: Boolean = false,
        overrideReason: String = "",
        nowMs: Long = System.currentTimeMillis()
    ): JSONObject {
        val app = ctx.applicationContext
        val state = LifeMonitorPreferences.getActiveFocusState(app)
        if (!state.isActive) {
            val activeOverlayPkg = InstantBlockShieldOverlay.currentBlockedPackage()
            if (activeOverlayPkg.isNotBlank() && !isPackageBlockedNow(app, activeOverlayPkg, nowMs)) {
                InstantBlockShieldOverlay.dismiss()
                FocusBlockerActivity.finishIfActiveFor(activeOverlayPkg)
            }
            val manual = LifeMonitorPreferences.getManualBlockedApps(app, nowMs)
            val manualLabels = manual.values.map { it.appLabel }.distinct()
            val msg = if (manualLabels.isNotEmpty()) {
                "No active Focus session, but targeted app lock is still active for: ${manualLabels.joinToString(", ")}. Call unblock_app or unblock_apps(all=true) to unlock."
            } else {
                "No active Focus or Panic Focus session."
            }
            return JSONObject()
                .put("success", false)
                .put("activeManualLocks", JSONArray(manualLabels))
                .put("overlayShowing", InstantBlockShieldOverlay.isShowing())
                .put("overlayDismissed", !InstantBlockShieldOverlay.isShowing())
                .put("message", msg)
        }

        if (!confirmedByUser && !isEmergencyOverride && state.mode == MODE_CLASS && state.awaitingEndConfirmation) {
            return JSONObject()
                .put("success", false)
                .put("awaiting_confirmation", true)
                .put("mode", state.mode)
                .put("title", state.title)
                .put("message", "Scheduled class duration elapsed; user confirmation required before ending Class Mode.")
        }

        val elapsedMinutes = (((nowMs - state.startedAtMs).coerceAtLeast(60_000L)) / 60_000L).toInt()
        LifeMonitorPreferences.clearActiveFocusState(app)
        trySetPriorityDnd(app, enable = false)

        if (isEmergencyOverride && overrideReason.isNotBlank()) {
            LifeMonitorPreferences.setExcuse(app, overrideReason, nowMs + 4 * 3_600_000L)
        }

        val eventType = if (isEmergencyOverride) "FOCUS_PANIC_OVERRIDE" else "FOCUS_${state.mode}_END"
        val details = if (isEmergencyOverride) {
            "Emergency Override after ${elapsedMinutes}m. Reason: ${overrideReason.ifBlank { "Owner emergency" }}"
        } else {
            "Completed ${elapsedMinutes}m of ${state.title}."
        }

        LifeMonitorDatabase.getInstance(app).disciplineEventDao().insert(
            DisciplineEventEntity(
                timestampMs = nowMs,
                dateKey = LifeMonitorPreferences.dateKey(nowMs),
                eventType = eventType,
                title = "${state.mode} Ended",
                details = details,
                reason = overrideReason,
                focusMinutes = elapsedMinutes
            )
        )

        InstantBlockShieldOverlay.dismiss()
        FocusBlockerActivity.finishIfActiveFor()

        if (!isEmergencyOverride && state.taskId > 0L) {
            val taskDao = LifeMonitorDatabase.getInstance(app).routineTaskDao()
            taskDao.getById(state.taskId)?.let { t ->
                taskDao.upsert(
                    t.copy(
                        lastCompletedDateKey = LifeMonitorPreferences.dateKey(nowMs),
                        completedCount = t.completedCount + 1
                    )
                )
            }
        }

        return JSONObject()
            .put("success", true)
            .put("mode", state.mode)
            .put("focusMinutes", elapsedMinutes)
            .put("emergencyOverride", isEmergencyOverride)
            .put("overlayShowing", InstantBlockShieldOverlay.isShowing())
            .put("overlayDismissed", !InstantBlockShieldOverlay.isShowing())
            .put("message", details)
    }

    suspend fun blockSpecificApps(
        ctx: Context,
        rawTargets: List<String>,
        durationMinutes: Int = 0,
        reason: String = "",
        nowMs: Long = System.currentTimeMillis()
    ): JSONObject {
        val app = ctx.applicationContext
        val launchers = LifeMonitorPreferences.getLauncherPackages(app)
        val resolved = LinkedHashMap<String, String>()
        for (raw in rawTargets) {
            LifeMonitorPreferences.resolveTargetAppPackages(app, raw).forEach { (pkg, label) ->
                if (!isEmergencyOrSystemApp(pkg, app.packageName, launchers)) {
                    resolved[pkg] = label
                }
            }
        }
        if (resolved.isEmpty()) {
            return JSONObject()
                .put("success", false)
                .put("message", "Could not identify which installed app(s) to block from '${rawTargets.joinToString()}'.")
        }

        val cleanDur = durationMinutes.coerceIn(0, 7 * 24 * 60)
        val untilMs = if (cleanDur > 0) nowMs + cleanDur * 60_000L else 0L
        val cleanReason = reason.trim().ifBlank {
            if (cleanDur > 0) "Targeted ${cleanDur}m app lock requested by owner."
            else "Targeted app lock requested by owner."
        }
        val entries = resolved.entries.map { (pkg, label) ->
            LifeMonitorPreferences.ManualBlockEntry(
                packageName = pkg,
                appLabel = label,
                reason = cleanReason,
                blockedAtMs = nowMs,
                untilMs = untilMs
            )
        }
        LifeMonitorPreferences.addManualBlockedApps(app, entries, nowMs)

        // If the blocked app is currently in the foreground, enforce immediately without waiting for next event
        var enforcedForegroundNow = false
        val svc = com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService.instance
        val topNow = svc?.inspectTopForegroundSnapshot()
        if (svc != null && topNow != null && !topNow.isScreenLockedOrOff && topNow.topAppPackage in resolved.keys) {
            enforcedForegroundNow = interceptPackageSynchronouslyIfBlocked(
                ctx = svc,
                pkg = topNow.topAppPackage,
                onPerformHome = {
                    svc.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
                },
                nowMs = nowMs
            )
        }

        val names = resolved.values.distinct().joinToString(", ")
        val pkgsArr = JSONArray(resolved.keys.toList())
        LifeMonitorDatabase.getInstance(app).disciplineEventDao().insert(
            DisciplineEventEntity(
                timestampMs = nowMs,
                dateKey = LifeMonitorPreferences.dateKey(nowMs),
                eventType = "APP_LOCK_ADD",
                title = "Targeted Lock: $names",
                details = "Blocked ONLY ${resolved.keys.joinToString()} (${if (cleanDur > 0) "${cleanDur}m" else "until unblocked"}). Other apps untouched.",
                reason = cleanReason
            )
        )

        return JSONObject()
            .put("success", true)
            .put("blockedPackages", pkgsArr)
            .put("blockedApps", JSONArray(resolved.values.distinct()))
            .put("durationMinutes", cleanDur)
            .put("enforcedForegroundNow", enforcedForegroundNow)
            .put(
                "message",
                "Blocked ONLY $names (${if (cleanDur > 0) "for ${cleanDur}m" else "until you ask to unblock"}). All other apps remain unlocked."
            )
    }

    suspend fun unblockSpecificApps(
        ctx: Context,
        rawTargets: List<String>,
        reason: String = "",
        nowMs: Long = System.currentTimeMillis()
    ): JSONObject {
        val app = ctx.applicationContext
        val normalizedTargets = rawTargets.map { it.trim() }.filter { it.isNotEmpty() }
        val isWildcardAll = normalizedTargets.any {
            it.equals("all", true) || it.equals("everything", true) || it.equals("all apps", true)
        }
        if (isWildcardAll) {
            return unblockAllBlockedApps(app, reason, nowMs)
        }

        val currentManual = LifeMonitorPreferences.getManualBlockedApps(app, nowMs)
        val activeOverlayPkg = InstantBlockShieldOverlay.currentBlockedPackage()
        val lastCtx = LifeMonitorPreferences.getLastBlockContext(app)

        val resolved = LinkedHashMap<String, String>()
        val isGenericOverlayPhrase = normalizedTargets.isEmpty() || normalizedTargets.all { t ->
            val l = t.lowercase(Locale.US)
            l in setOf("overlay", "blocking overlay", "block screen", "shield", "blocker", "this app", "current")
        }
        if (isGenericOverlayPhrase) {
            val inferredPkg = activeOverlayPkg.ifBlank {
                if (currentManual.size == 1) currentManual.keys.first()
                else lastCtx?.packageName.orEmpty()
            }
            if (inferredPkg.isNotBlank()) {
                val inferredLabel = currentManual[inferredPkg]?.appLabel
                    ?: lastCtx?.takeIf { it.packageName == inferredPkg }?.appLabel?.ifBlank { null }
                    ?: resolveAppLabel(app, inferredPkg)
                resolved[inferredPkg] = inferredLabel
            }
        }

        for (raw in normalizedTargets) {
            LifeMonitorPreferences.resolveTargetAppPackages(app, raw).forEach { (pkg, label) ->
                resolved[pkg] = label
            }
            val q = raw.lowercase(Locale.US)
            currentManual.values.forEach { entry ->
                if (entry.packageName.equals(q, true) ||
                    entry.appLabel.lowercase(Locale.US).contains(q)
                ) {
                    resolved[entry.packageName] = entry.appLabel
                }
            }
            activeInterventionsById.values.forEach { rule ->
                if (rule.targetPackage.equals(q, true) ||
                    rule.targetLabel.lowercase(Locale.US).contains(q)
                ) {
                    resolved[rule.targetPackage] = rule.targetLabel
                }
            }
            if (lastCtx != null && lastCtx.packageName.isNotBlank() &&
                (lastCtx.packageName.equals(q, true) || lastCtx.appLabel.lowercase(Locale.US).contains(q))
            ) {
                resolved.putIfAbsent(lastCtx.packageName, lastCtx.appLabel.ifBlank { resolveAppLabel(app, lastCtx.packageName) })
            }
        }
        if (resolved.isEmpty()) {
            InstantBlockShieldOverlay.dismiss()
            FocusBlockerActivity.finishIfActiveFor()
            return JSONObject()
                .put("success", false)
                .put("overlayShowing", InstantBlockShieldOverlay.isShowing())
                .put("overlayDismissed", !InstantBlockShieldOverlay.isShowing())
                .put("message", "Could not find any blocked app matching '${normalizedTargets.joinToString()}'.")
        }

        val targetPkgs = resolved.keys.toList()
        val removedManual = LifeMonitorPreferences.removeManualBlockedApps(app, targetPkgs, nowMs)
        val focus = LifeMonitorPreferences.getActiveFocusState(app)
        if (focus.isActive || LifeMonitorPreferences.getStrikeLevel(app) >= 3) {
            LifeMonitorPreferences.addFocusExemptPackages(app, targetPkgs)
        }

        // Also relax any behavioral interventions targeting those packages
        val dao = LifeMonitorDatabase.getInstance(app).behavioralInterventionDao()
        var relaxedInterventions = 0
        for (pkg in targetPkgs) {
            dao.getForPackage(pkg).filter { it.status in setOf("ACTIVE", "ESCALATED") }.forEach { rule ->
                dao.upsert(rule.copy(status = "RELAXED", lastEvaluatedMs = nowMs))
                relaxedInterventions++
            }
        }
        refreshActiveInterventionsCache(dao.getActive())

        val currentShield = InstantBlockShieldOverlay.currentBlockedPackage()
        if (currentShield.isBlank() || currentShield in targetPkgs || !isPackageBlockedNow(app, currentShield, nowMs)) {
            InstantBlockShieldOverlay.dismiss()
        }
        targetPkgs.forEach { pkg ->
            InstantBlockShieldOverlay.dismiss(pkg)
            FocusBlockerActivity.finishIfActiveFor(pkg)
        }

        val names = resolved.values.distinct().joinToString(", ")
        LifeMonitorDatabase.getInstance(app).disciplineEventDao().insert(
            DisciplineEventEntity(
                timestampMs = nowMs,
                dateKey = LifeMonitorPreferences.dateKey(nowMs),
                eventType = "APP_LOCK_REMOVE",
                title = "Unblocked: $names",
                details = "manualRemoved=$removedManual, focusExempted=$targetPkgs, relaxedInterventions=$relaxedInterventions",
                reason = reason.ifBlank { "Owner requested unblock" }
            )
        )

        return JSONObject()
            .put("success", true)
            .put("unblockedPackages", JSONArray(targetPkgs))
            .put("unblockedApps", JSONArray(resolved.values.distinct()))
            .put("overlayShowing", InstantBlockShieldOverlay.isShowing())
            .put("overlayDismissed", !InstantBlockShieldOverlay.isShowing())
            .put("message", "Unblocked $names.")
    }

    suspend fun unblockAllBlockedApps(
        ctx: Context,
        reason: String = "",
        nowMs: Long = System.currentTimeMillis()
    ): JSONObject {
        val app = ctx.applicationContext
        val manual = LifeMonitorPreferences.getManualBlockedApps(app, nowMs)
        val manualPkgs = manual.keys.toList()
        val manualLabels = manual.values.map { it.appLabel }.distinct()
        LifeMonitorPreferences.clearAllManualBlockedApps(app)

        val focus = LifeMonitorPreferences.getActiveFocusState(app)
        if (focus.isActive || LifeMonitorPreferences.getStrikeLevel(app) >= 3) {
            val allDistractions = LifeMonitorPreferences.getDistractionPackages(app)
            LifeMonitorPreferences.addFocusExemptPackages(app, allDistractions + manualPkgs)
        }

        val dao = LifeMonitorDatabase.getInstance(app).behavioralInterventionDao()
        var relaxedCount = 0
        dao.getActive().filter { it.interventionType == "FULL_APP_RESTRICT" }.forEach { rule ->
            dao.upsert(rule.copy(status = "RELAXED", lastEvaluatedMs = nowMs))
            relaxedCount++
        }
        refreshActiveInterventionsCache(dao.getActive())

        InstantBlockShieldOverlay.dismiss()
        FocusBlockerActivity.finishIfActiveFor()

        LifeMonitorDatabase.getInstance(app).disciplineEventDao().insert(
            DisciplineEventEntity(
                timestampMs = nowMs,
                dateKey = LifeMonitorPreferences.dateKey(nowMs),
                eventType = "APP_LOCK_CLEAR_ALL",
                title = "Cleared All App Locks",
                details = "cleared=${manualPkgs.joinToString()}, relaxedInterventions=$relaxedCount",
                reason = reason.ifBlank { "Owner requested full unblock" }
            )
        )

        return JSONObject()
            .put("success", true)
            .put("unblockedPackages", JSONArray(manualPkgs))
            .put("unblockedApps", JSONArray(manualLabels))
            .put("overlayShowing", InstantBlockShieldOverlay.isShowing())
            .put("overlayDismissed", !InstantBlockShieldOverlay.isShowing())
            .put("message", "Cleared all app locks and removed blocking overlay.")
    }

    fun shouldSuppressNotification(ctx: Context, packageName: String): Boolean {
        if (isEmergencyOrSystemApp(packageName, ctx.packageName, LifeMonitorPreferences.getLauncherPackages(ctx))) return false
        val manual = LifeMonitorPreferences.getManualBlockedApps(ctx)
        if (packageName in manual) return true
        val state = LifeMonitorPreferences.getActiveFocusState(ctx)
        if (!state.isActive) return false
        if (packageName in LifeMonitorPreferences.getFocusExemptPackages(ctx)) return false
        return packageName in LifeMonitorPreferences.getDistractionPackages(ctx)
    }

    fun onForegroundAppChanged(ctx: Context, pkg: String) {
        evaluateLiveScreen(ctx, pkg, InAppActivityClassifier.SUB_ALL, backPerformer = { false })
    }

    /**
     * Ultra-fast synchronous package guard executed BEFORE accessibility tree extraction so a blocked
     * app's interface is covered on frame 0 and can never become visible or interactive.
     * Returns true when a full-app block shield was immediately triggered/kept active.
     */
    fun interceptPackageSynchronouslyIfBlocked(
        ctx: Context,
        pkg: String,
        onPerformHome: (() -> Unit)? = null,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        val decision = evaluateLiveScreen(
            ctx = ctx,
            pkg = pkg,
            subActivity = InAppActivityClassifier.SUB_ALL,
            backPerformer = { false },
            onPerformHome = onPerformHome,
            nowMs = nowMs
        )
        return decision == LiveScreenDecision.BLOCK_FULL_APP
    }

    /**
     * Evaluates the live foreground package and detected in-app sub-activity against targeted manual locks,
     * Focus Mode, Strike Level >= 3, and active multi-day Behavioral Interventions:
     * - Returns [LiveScreenDecision.BLOCK_FULL_APP] and immediately raises [InstantBlockShieldOverlay]
     *   (or [FocusBlockerActivity] fallback) for manual locks, Focus/Strike, or `FULL_APP_RESTRICT`.
     * - Returns [LiveScreenDecision.EXIT_SUB_ACTIVITY] and invokes [backPerformer] (`GLOBAL_ACTION_BACK`)
     *   ONLY on targeted sub-activities (e.g. Reels/Shorts/Stories) while keeping parent app Feed/DMs open.
     */
    fun evaluateLiveScreen(
        ctx: Context,
        pkg: String,
        subActivity: String,
        backPerformer: () -> Boolean,
        onPerformHome: (() -> Unit)? = null,
        nowMs: Long = System.currentTimeMillis()
    ): LiveScreenDecision {
        val app = ctx.applicationContext
        if (isEmergencyOrSystemApp(pkg, app.packageName, LifeMonitorPreferences.getLauncherPackages(app))) {
            return LiveScreenDecision.ALLOW
        }
        ensureCacheLoadedAsync(app)

        // 0. Per-app targeted manual block (independent of global Panic Focus & always enforced until unlocked/expired)
        val manualEntry = LifeMonitorPreferences.getManualBlockedApps(app, nowMs)[pkg]
        if (manualEntry != null && manualEntry.isActive(nowMs)) {
            launchBlockerSynchronously(
                uiCtx = ctx,
                app = app,
                pkg = pkg,
                mode = "APP_LOCK",
                title = "${manualEntry.appLabel} • Locked by ARKITAK",
                reason = manualEntry.reason.ifBlank { "Locked by owner per-app block." },
                endMs = manualEntry.untilMs,
                interventionId = "",
                subActivity = subActivity,
                onPerformHome = onPerformHome,
                nowMs = nowMs
            )
            return LiveScreenDecision.BLOCK_FULL_APP
        }

        val focus = LifeMonitorPreferences.getActiveFocusState(app)
        val strikeLevel = LifeMonitorPreferences.getStrikeLevel(app)
        val excuseActive = LifeMonitorPreferences.getActiveExcuse(app, nowMs) != null
        val distractions = LifeMonitorPreferences.getDistractionPackages(app)
        val exemptPackages = LifeMonitorPreferences.getFocusExemptPackages(app)
        val isDistractionPkg = pkg in distractions && pkg !in exemptPackages

        // 1. Focus Mode or Strike >= 3 always guards whole distraction package (unless exempted by unblock_app)
        if (isDistractionPkg && (focus.isActive || (strikeLevel >= 3 && !excuseActive))) {
            val blockMode = if (focus.isActive) focus.mode else "STRIKE_LIMIT"
            val blockTitle = if (focus.isActive) focus.title else "Digital Discipline Guard"
            val blockReason = if (focus.isActive) {
                "Active ${focus.mode} focus session (${focus.title}) is protecting your attention right now."
            } else {
                "Strike Level $strikeLevel/4 reached due to missed routine tasks and/or daily distraction excess."
            }
            launchBlockerSynchronously(
                uiCtx = ctx,
                app = app,
                pkg = pkg,
                mode = blockMode,
                title = blockTitle,
                reason = blockReason,
                endMs = focus.scheduledEndMs,
                interventionId = "",
                subActivity = subActivity,
                onPerformHome = onPerformHome,
                nowMs = nowMs
            )
            return LiveScreenDecision.BLOCK_FULL_APP
        }

        if (excuseActive) return LiveScreenDecision.ALLOW

        // 2. Check whole-app behavioral restriction
        val fullAppRule = activeInterventionsById.values.firstOrNull {
            it.targetPackage == pkg &&
                it.interventionType == "FULL_APP_RESTRICT" &&
                (it.subActivity == InAppActivityClassifier.SUB_ALL || it.subActivity == subActivity)
        }
        if (fullAppRule != null) {
            launchBlockerSynchronously(
                uiCtx = ctx,
                app = app,
                pkg = pkg,
                mode = "BEHAVIOR_GUARD",
                title = "${fullAppRule.targetLabel} • Multi-Day Behavior Guard",
                reason = fullAppRule.reason,
                endMs = fullAppRule.nextEvaluationMs,
                interventionId = fullAppRule.id,
                subActivity = fullAppRule.subActivity,
                onPerformHome = onPerformHome,
                nowMs = nowMs
            )
            return LiveScreenDecision.BLOCK_FULL_APP
        }

        // 3. Check targeted sub-activity Back-navigation guard (closes Reels/Shorts/Stories only)
        if (subActivity != InAppActivityClassifier.SUB_ALL) {
            val subRule = activeInterventionsById["$pkg|$subActivity"]
            if (subRule != null && subRule.interventionType == "ACTIVITY_BACK_BLOCK") {
                if (nowMs - lastBackBlockMs >= 1200L) {
                    lastBackBlockMs = nowMs
                    runCatching { backPerformer() }
                    SubActivityTracker.recordBlockedBounceAsync(app, pkg, subActivity, nowMs)
                }
                return LiveScreenDecision.EXIT_SUB_ACTIVITY
            }
        }

        return LiveScreenDecision.ALLOW
    }

    private fun resolveAppLabel(app: Context, pkg: String): String {
        return try {
            val pm = app.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        } catch (_: Throwable) {
            pkg.substringAfterLast('.').replaceFirstChar { c ->
                if (c.isLowerCase()) c.titlecase(Locale.US) else c.toString()
            }.ifBlank { pkg }
        }
    }

    private fun launchBlockerSynchronously(
        uiCtx: Context,
        app: Context,
        pkg: String,
        mode: String,
        title: String,
        reason: String,
        endMs: Long,
        interventionId: String = "",
        subActivity: String = "",
        onPerformHome: (() -> Unit)? = null,
        nowMs: Long
    ) {
        val appLabel = resolveAppLabel(app, pkg)
        LifeMonitorPreferences.recordLastBlockContext(
            ctx = app,
            packageName = pkg,
            appLabel = appLabel,
            mode = mode,
            title = title,
            reason = reason,
            endMs = endMs,
            interventionId = interventionId,
            subActivity = subActivity,
            recordedAtMs = nowMs
        )

        // Instant zero-latency Accessibility / System Overlay shield (covers app synchronously in 0 frames)
        val overlayAttached = InstantBlockShieldOverlay.showOrUpdateSynchronously(
            ctx = uiCtx,
            pkg = pkg,
            appLabel = appLabel,
            mode = mode,
            title = title,
            reason = reason,
            endMs = endMs,
            interventionId = interventionId,
            subActivity = subActivity,
            onPerformHome = onPerformHome
        )
        if (overlayAttached) {
            return
        }

        // Fallback to zero-animation FocusBlockerActivity only if WindowManager overlay could not attach
        if (nowMs - lastBlockerLaunchMs < 350L) return
        lastBlockerLaunchMs = nowMs
        try {
            val intent = Intent(app, FocusBlockerActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION
                )
                putExtra(FocusBlockerActivity.EXTRA_BLOCKED_PKG, pkg)
                putExtra(FocusBlockerActivity.EXTRA_BLOCKED_APP_LABEL, appLabel)
                putExtra(FocusBlockerActivity.EXTRA_FOCUS_MODE, mode)
                putExtra(FocusBlockerActivity.EXTRA_FOCUS_TITLE, title)
                putExtra(FocusBlockerActivity.EXTRA_BLOCK_REASON, reason)
                putExtra(FocusBlockerActivity.EXTRA_END_MS, endMs)
                putExtra(FocusBlockerActivity.EXTRA_INTERVENTION_ID, interventionId)
                putExtra(FocusBlockerActivity.EXTRA_SUB_ACTIVITY, subActivity)
            }
            app.startActivity(intent)
        } catch (_: Throwable) {
        }
    }

    /**
     * Computes factual Strike telemetry (Level 0..4) from missed routine records, distraction minutes,
     * and whether total daily screen time exceeded the user's 5-hour (300m) normal baseline.
     * Lets ARKITAK's AI brain choose any custom guidance, adaptation, or explicit strike override.
     */
    suspend fun evaluateStrikeDiscipline(
        ctx: Context,
        explicitLevel: Int? = null,
        nowMs: Long = System.currentTimeMillis()
    ): JSONObject {
        val app = ctx.applicationContext
        val excuse = LifeMonitorPreferences.getActiveExcuse(app, nowMs)
        if (excuse != null && explicitLevel == null) {
            return JSONObject()
                .put("success", true)
                .put("strikeLevel", LifeMonitorPreferences.getStrikeLevel(app))
                .put("excused", true)
                .put("excuseReason", excuse)
                .put("message", "Excused ($excuse); no strike escalation applied.")
        }

        val today = LifeMonitorPreferences.dateKey(nowMs)
        val db = LifeMonitorDatabase.getInstance(app)
        val tasks = db.routineTaskDao().getAll()
        val recentMissed = tasks.sumOf { it.missCount }
        val missedList = JSONArray().apply {
            tasks.filter { it.missCount > 0 }.forEach {
                put("${it.title} (missed=${it.missCount}, reason=${it.missReason})")
            }
        }
        val summary = db.dailySleepSummaryDao().getByDate(today)
        val totalScreenMin = ((summary?.totalScreenTimeMs ?: 0L) / 60_000L).toInt()
        val normalBaselineMin = LifeMonitorPreferences.getNormalDailyScreenTimeMinutes(app)
        val overNormalBaseline = totalScreenMin > normalBaselineMin
        val excessOverBaselineMin = (totalScreenMin - normalBaselineMin).coerceAtLeast(0)

        val distractionMin = (summary?.socialMinutes ?: 0) + (summary?.reelsMinutes ?: 0) + (summary?.gamingMinutes ?: 0)
        val limitMin = LifeMonitorPreferences.getDailyDistractionLimitMinutes(app)
        val overLimit = distractionMin > limitMin
        val post5hDistractionSpike = overNormalBaseline &&
            (excessOverBaselineMin >= 90 && distractionMin >= 60 || distractionMin >= (limitMin * 0.75).toInt())

        val computedLevel = explicitLevel?.coerceIn(0, 4) ?: when {
            recentMissed >= 5 || (overLimit && recentMissed >= 3) || (post5hDistractionSpike && recentMissed >= 2) -> 4
            recentMissed >= 3 || overLimit || post5hDistractionSpike -> 3
            recentMissed >= 2 || (distractionMin >= (limitMin * 0.85).toInt()) || (overNormalBaseline && distractionMin >= 45) -> 2
            recentMissed >= 1 || overNormalBaseline -> 1
            else -> 0
        }

        LifeMonitorPreferences.setStrikeLevel(app, computedLevel)
        if (computedLevel > 0) {
            db.disciplineEventDao().insert(
                DisciplineEventEntity(
                    timestampMs = nowMs,
                    dateKey = today,
                    eventType = "STRIKE_LEVEL_$computedLevel",
                    title = "Strike Level $computedLevel",
                    details = "missedTotal=$recentMissed, distraction=${distractionMin}m/${limitMin}m, totalScreen=${totalScreenMin}m/${normalBaselineMin}m"
                )
            )
        }

        return JSONObject().apply {
            put("success", true)
            put("strikeLevel", computedLevel)
            put("missedTotal", recentMissed)
            put("missedTasks", missedList)
            put("distractionMinutes", distractionMin)
            put("dailyLimitMinutes", limitMin)
            put("overLimit", overLimit)
            put("totalScreenTimeMinutes", totalScreenMin)
            put("normalBaselineMinutes", normalBaselineMin)
            put("overNormalBaseline", overNormalBaseline)
            put("excessOverBaselineMinutes", excessOverBaselineMin)
            put("postBaselineDeepAnalysis", overNormalBaseline)
            put("excused", false)
            put(
                "message",
                "Strike telemetry level=$computedLevel (missed=$recentMissed, distraction=${distractionMin}m/${limitMin}m, screen=${totalScreenMin}m/${normalBaselineMin}m${if (overNormalBaseline) " +${excessOverBaselineMin}m post-5h" else ""})."
            )
        }
    }

    suspend fun grantExcuse(ctx: Context, reason: String, hours: Int = 12, nowMs: Long = System.currentTimeMillis()): JSONObject {
        val app = ctx.applicationContext
        val cleanReason = reason.trim().ifBlank { "Owner valid excuse / rest" }
        val h = hours.coerceIn(1, 72)
        LifeMonitorPreferences.setExcuse(app, cleanReason, nowMs + h * 3_600_000L)
        if (LifeMonitorPreferences.getStrikeLevel(app) > 0) {
            LifeMonitorPreferences.setStrikeLevel(app, 0)
        }
        LifeMonitorDatabase.getInstance(app).disciplineEventDao().insert(
            DisciplineEventEntity(
                timestampMs = nowMs,
                dateKey = LifeMonitorPreferences.dateKey(nowMs),
                eventType = "EXCUSE_GRANTED",
                title = "Excuse Recorded (${h}h)",
                details = cleanReason,
                reason = cleanReason
            )
        )
        InstantBlockShieldOverlay.dismiss()
        FocusBlockerActivity.finishIfActiveFor()
        return JSONObject()
            .put("success", true)
            .put("excuseReason", cleanReason)
            .put("hours", h)
            .put("message", "Excuse recorded for ${h}h ($cleanReason); strike level cleared.")
    }

    private fun trySetPriorityDnd(ctx: Context, enable: Boolean): Boolean {
        return try {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return false
            if (!nm.isNotificationPolicyAccessGranted) return false
            nm.setInterruptionFilter(
                if (enable) NotificationManager.INTERRUPTION_FILTER_PRIORITY
                else NotificationManager.INTERRUPTION_FILTER_ALL
            )
            true
        } catch (_: Throwable) {
            false
        }
    }
}
