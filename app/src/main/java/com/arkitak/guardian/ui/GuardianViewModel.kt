package com.arkitak.guardian.ui

import android.app.Application
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.arkitak.guardian.analytics.GuardianStatsEngine
import com.arkitak.guardian.analytics.ScreenTimeCalculator
import com.arkitak.guardian.analytics.UsageStatsHelper
import com.arkitak.guardian.core.AppCategoryClassifier
import com.arkitak.guardian.core.GuardianAuditLogger
import com.arkitak.guardian.core.GuardianConstants
import com.arkitak.guardian.data.AppAllowlistEntity
import com.arkitak.guardian.data.AppBlockRuleEntity
import com.arkitak.guardian.data.BlockingAuditEntity
import com.arkitak.guardian.data.FocusSessionEntity
import com.arkitak.guardian.data.GuardianAppCategory
import com.arkitak.guardian.data.GuardianDashboardSummary
import com.arkitak.guardian.data.GuardianKeys
import com.arkitak.guardian.data.GuardianRepository
import com.arkitak.guardian.data.GuardianSecurityStatus
import com.arkitak.guardian.data.GuardianSettingsSnapshot
import com.arkitak.guardian.data.KeywordRuleEntity
import com.arkitak.guardian.data.PreloadedPacks
import com.arkitak.guardian.data.ScheduleRecurrence
import com.arkitak.guardian.data.ScheduleRuleEntity
import com.arkitak.guardian.data.ScheduleRuleType
import com.arkitak.guardian.data.ScreenTimeDay
import com.arkitak.guardian.data.StrikeEventEntity
import com.arkitak.guardian.data.WebsiteRuleEntity
import com.arkitak.guardian.focus.FocusEngine
import com.arkitak.guardian.scheduler.GuardianScheduler
import com.arkitak.guardian.security.PermissionHelper
import com.arkitak.guardian.security.StrictModeController
import com.arkitak.guardian.strike.StrikeModeEngine
import com.arkitak.guardian.website.GuardianDnsVpnService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

data class InstalledAppItem(
    val packageName: String,
    val label: String,
    val category: GuardianAppCategory
)

data class GuardianUiState(
    val isLoading: Boolean = true,
    val summary: GuardianDashboardSummary? = null,
    val monthlyTrend: List<ScreenTimeDay> = emptyList(),
    val installedApps: List<InstalledAppItem> = emptyList(),
    val securityStatus: GuardianSecurityStatus? = null,
    val statusBanner: String? = null,
    val pinPromptMessage: String? = null,
    val pendingStrictAction: (() -> Unit)? = null,
    val requestVpnConsent: Boolean = false
)

class GuardianViewModel(application: Application) : AndroidViewModel(application) {

    private val appCtx = application.applicationContext
    private val repo = GuardianRepository.getInstance(appCtx)

    val settings: StateFlow<GuardianSettingsSnapshot> = repo.settingsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), repo.dataStore.getHotSnapshot())

    val appRules: StateFlow<List<AppBlockRuleEntity>> = repo.appRulesFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val allowlist: StateFlow<List<AppAllowlistEntity>> = repo.allowlistFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val websiteRules: StateFlow<List<WebsiteRuleEntity>> = repo.websiteRulesFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val keywordRules: StateFlow<List<KeywordRuleEntity>> = repo.keywordRulesFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val schedules: StateFlow<List<ScheduleRuleEntity>> = repo.schedulesFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val focusHistory: StateFlow<List<FocusSessionEntity>> = repo.focusHistoryFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val strikeEvents: StateFlow<List<StrikeEventEntity>> = repo.strikeEventsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val auditLogs: StateFlow<List<BlockingAuditEntity>> = repo.auditLogsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val dnsVpnRunning: StateFlow<Boolean> = GuardianDnsVpnService.isRunning

    private val _uiState = MutableStateFlow(GuardianUiState())
    val uiState: StateFlow<GuardianUiState> = _uiState.asStateFlow()

    @Volatile
    private var isForegroundActive = false

    @Volatile
    private var lastFullRefreshElapsedMs = 0L

    @Volatile
    private var lastMonthlyRefreshElapsedMs = 0L

    private val isRefreshing = AtomicBoolean(false)

    init {
        refreshAll(loadInstalled = true, force = true)
        viewModelScope.launch {
            while (isActive) {
                delay(15_000L)
                if (isForegroundActive) {
                    refreshDashboardOnly()
                }
            }
        }
    }

    fun setForegroundActive(active: Boolean) {
        isForegroundActive = active
    }

    fun clearBanner() {
        _uiState.value = _uiState.value.copy(statusBanner = null)
    }

    fun dismissPinPrompt() {
        _uiState.value = _uiState.value.copy(pinPromptMessage = null, pendingStrictAction = null)
    }

    fun consumeVpnConsentRequest() {
        _uiState.value = _uiState.value.copy(requestVpnConsent = false)
    }

    fun verifyPinAndRunPending(pin: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val res = StrictModeController.verifyPin(appCtx, pin)
            if (res.allowed) {
                val pending = _uiState.value.pendingStrictAction
                _uiState.value = _uiState.value.copy(pinPromptMessage = null, pendingStrictAction = null)
                pending?.invoke()
                refreshDashboardOnly()
            } else {
                _uiState.value = _uiState.value.copy(pinPromptMessage = res.message)
            }
        }
    }

    fun refreshAll(loadInstalled: Boolean = false, force: Boolean = false) {
        val nowElapsed = SystemClock.elapsedRealtime()
        if (!force && !loadInstalled && _uiState.value.summary != null &&
            (nowElapsed - lastFullRefreshElapsedMs) < 3_000L
        ) {
            return
        }
        if (!isRefreshing.compareAndSet(false, true)) return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                lastFullRefreshElapsedMs = SystemClock.elapsedRealtime()
                repo.warmCaches()
                StrikeModeEngine.evaluateStrike(appCtx)
                val summary = GuardianStatsEngine.buildDashboardSummary(appCtx)
                // Emit summary + permissions right away so UI settles on frame 1 without waiting for 30d history or app scan
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    summary = summary,
                    securityStatus = summary.securityStatus
                )

                val monthly = if (force || _uiState.value.monthlyTrend.isEmpty() ||
                    (SystemClock.elapsedRealtime() - lastMonthlyRefreshElapsedMs) >= 60_000L
                ) {
                    lastMonthlyRefreshElapsedMs = SystemClock.elapsedRealtime()
                    ScreenTimeCalculator.getScreenTimeHistory(appCtx, days = 30)
                } else {
                    _uiState.value.monthlyTrend
                }

                val apps = if (loadInstalled || _uiState.value.installedApps.isEmpty()) {
                    loadLaunchableInstalledApps()
                } else {
                    _uiState.value.installedApps
                }

                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    monthlyTrend = monthly,
                    installedApps = apps
                )
            } finally {
                isRefreshing.set(false)
            }
        }
    }

    private suspend fun refreshDashboardOnly() {
        withContext(Dispatchers.IO) {
            val summary = GuardianStatsEngine.buildDashboardSummary(appCtx)
            _uiState.value = _uiState.value.copy(
                isLoading = false,
                summary = summary,
                securityStatus = summary.securityStatus
            )
        }
    }

    private suspend fun refreshSecurityStatusOnly() {
        withContext(Dispatchers.IO) {
            val sec = PermissionHelper.getSecurityStatus(appCtx)
            val prev = _uiState.value.summary
            _uiState.value = _uiState.value.copy(
                securityStatus = sec,
                summary = prev?.copy(securityStatus = sec)
            )
        }
    }

    private fun loadLaunchableInstalledApps(): List<InstalledAppItem> {
        cachedInstalledApps?.let { if (it.isNotEmpty()) return it }
        val pm = appCtx.packageManager
        val selfPkg = appCtx.packageName
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        @Suppress("DEPRECATION")
        val launchablePkgs = runCatching {
            pm.queryIntentActivities(launcherIntent, 0)
                .mapNotNull { it.activityInfo?.packageName }
                .toSet()
        }.getOrDefault(emptySet())
        @Suppress("DEPRECATION")
        val pkgs = runCatching { pm.getInstalledApplications(0) }.getOrDefault(emptyList())
        return pkgs.asSequence()
            .filter { info ->
                info.packageName != selfPkg &&
                    (info.packageName in launchablePkgs ||
                        (info.flags and ApplicationInfo.FLAG_SYSTEM) == 0)
            }
            .map { info ->
                val label = runCatching { pm.getApplicationLabel(info).toString() }
                    .getOrElse { info.packageName }
                InstalledAppItem(
                    packageName = info.packageName,
                    label = label,
                    category = AppCategoryClassifier.classify(info.packageName, label)
                )
            }
            .sortedBy { it.label.lowercase() }
            .toList()
            .also { cachedInstalledApps = it }
    }

    private fun runWithStrictGate(isStrictRule: Boolean = false, action: suspend () -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val check = StrictModeController.checkMutationAllowed(appCtx, isStrictRule = isStrictRule)
            if (check.allowed) {
                action()
                refreshDashboardOnly()
            } else if (check.requiresPin) {
                _uiState.value = _uiState.value.copy(
                    pinPromptMessage = check.message,
                    pendingStrictAction = {
                        viewModelScope.launch(Dispatchers.IO) {
                            val recheck = StrictModeController.checkMutationAllowed(appCtx, isStrictRule = isStrictRule)
                            if (recheck.allowed) {
                                action()
                                refreshDashboardOnly()
                            } else {
                                _uiState.value = _uiState.value.copy(statusBanner = recheck.message)
                            }
                        }
                    }
                )
            } else {
                _uiState.value = _uiState.value.copy(statusBanner = check.message)
            }
        }
    }

    // ── App Blocker ──────────────────────────────────────────────
    fun blockApp(packageName: String, label: String, durationMinutes: Int = 0, strictLocked: Boolean = false) {
        viewModelScope.launch(Dispatchers.IO) {
            repo.blockApp(
                packageName = packageName,
                appLabel = label,
                durationMinutes = durationMinutes,
                strictLocked = strictLocked,
                reason = "Blocked via Guardian UI"
            )
            _uiState.value = _uiState.value.copy(statusBanner = "Blocked $label")
            refreshDashboardOnly()
        }
    }

    fun setAppBlockDirectBack(enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            repo.dataStore.update { it[GuardianKeys.APP_BLOCK_DIRECT_BACK] = enabled }
            if (enabled) com.arkitak.guardian.blocker.GuardianOverlayManager.dismiss()
            _uiState.value = _uiState.value.copy(
                statusBanner = if (enabled) {
                    "Direct Auto-Back enabled — no Paused overlay on blocked apps."
                } else {
                    "Mindful Pause overlay enabled for blocked apps."
                }
            )
            refreshSecurityStatusOnly()
        }
    }

    fun unblockApp(packageName: String, strictLocked: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            val nowMs = System.currentTimeMillis()
            val activeAddiction = repo.isUnbypassableLockActive(packageName, nowMs)
            if (activeAddiction != null) {
                val remMin = ((activeAddiction.unbypassableUntilMs - nowMs + 59_999L) / 60_000L).toInt().coerceAtLeast(1)
                val hrs = remMin / 60
                val mins = remMin % 60
                val remText = if (hrs > 0) "${hrs}h ${mins}m" else "${mins}m"
                _uiState.value = _uiState.value.copy(
                    statusBanner = "Unblock Denied: ${activeAddiction.appLabel} is under Strike Health Lock ($remText left). Even ARKITAK cannot unlock it until expiry."
                )
                return@launch
            }
            runWithStrictGate(isStrictRule = strictLocked) {
                val ok = repo.unblockApp(packageName, "Unblocked from Guardian UI")
                _uiState.value = _uiState.value.copy(
                    statusBanner = if (ok) {
                        "Unblocked ${repo.resolveAppLabel(packageName)}"
                    } else {
                        "Unblock Denied: Strike Health Lock is active for ${repo.resolveAppLabel(packageName)}."
                    }
                )
            }
        }
    }

    fun setAppQuota(packageName: String, dailyMinutes: Int, launchLimit: Int, cooldownSeconds: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            repo.setAppQuotaAndLaunchLimit(packageName, dailyMinutes, launchLimit, cooldownSeconds)
            _uiState.value = _uiState.value.copy(statusBanner = "Updated quota/limits for ${repo.resolveAppLabel(packageName)}")
            refreshDashboardOnly()
        }
    }

    fun toggleAllowlist(packageName: String, allow: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            val ok = repo.setAllowlisted(packageName, allow)
            _uiState.value = _uiState.value.copy(
                statusBanner = when {
                    !ok && allow -> "Allowlist Denied: ${repo.resolveAppLabel(packageName)} is under Strike Health Lock."
                    allow -> "Allowlisted ${repo.resolveAppLabel(packageName)}"
                    else -> "Removed from allowlist"
                }
            )
            refreshDashboardOnly()
        }
    }

    // ── Reels Blocker ────────────────────────────────────────────
    fun updateReelsSetting(block: (androidx.datastore.preferences.core.MutablePreferences) -> Unit) {
        val currentStrict = settings.value.strictModeEnabled
        if (currentStrict) {
            runWithStrictGate(isStrictRule = true) {
                repo.dataStore.update(block)
            }
        } else {
            viewModelScope.launch(Dispatchers.IO) {
                repo.dataStore.update(block)
                refreshSecurityStatusOnly()
            }
        }
    }

    // ── Website & Keyword Protection ─────────────────────────────
    fun setDnsVpnDesired(enable: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            if (!enable) {
                runWithStrictGate {
                    repo.dataStore.update { it[GuardianKeys.DNS_VPN_ENABLED] = false }
                    GuardianDnsVpnService.stop(appCtx)
                    _uiState.value = _uiState.value.copy(statusBanner = "Local DNS Shield paused.")
                }
                return@launch
            }
            val needsConsent = VpnService.prepare(appCtx) != null
            if (needsConsent) {
                _uiState.value = _uiState.value.copy(requestVpnConsent = true)
            } else {
                startDnsVpnServiceNow()
            }
        }
    }

    fun startDnsVpnServiceNow() {
        viewModelScope.launch(Dispatchers.IO) {
            repo.dataStore.update { it[GuardianKeys.DNS_VPN_ENABLED] = true }
            val startIntent = Intent(appCtx, GuardianDnsVpnService::class.java)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                appCtx.startForegroundService(startIntent)
            } else {
                appCtx.startService(startIntent)
            }
            _uiState.value = _uiState.value.copy(statusBanner = "Local DNS Shield active.")
            refreshDashboardOnly()
        }
    }

    fun toggleAdultPack(enabled: Boolean) {
        if (!enabled) {
            runWithStrictGate {
                repo.dataStore.update { it[GuardianKeys.ADULT_PACK_ENABLED] = false }
                repo.warmCaches()
            }
        } else {
            viewModelScope.launch(Dispatchers.IO) {
                repo.dataStore.update { it[GuardianKeys.ADULT_PACK_ENABLED] = true }
                repo.warmCaches()
                refreshDashboardOnly()
            }
        }
    }

    fun toggleWebsitePack(packId: String, enabled: Boolean) {
        if (!enabled) {
            runWithStrictGate { repo.toggleWebsitePack(packId, false) }
        } else {
            viewModelScope.launch(Dispatchers.IO) {
                repo.toggleWebsitePack(packId, true)
                refreshDashboardOnly()
            }
        }
    }

    fun addWebsiteRule(domain: String, isAllowlist: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                repo.addWebsiteRule(domain, category = "custom", isAllowlist = isAllowlist)
            }.onSuccess { saved ->
                _uiState.value = _uiState.value.copy(statusBanner = "Saved domain rule: $saved")
                refreshDashboardOnly()
            }.onFailure { err ->
                _uiState.value = _uiState.value.copy(statusBanner = err.message ?: "Invalid domain.")
            }
        }
    }

    fun removeWebsiteRule(domain: String) {
        runWithStrictGate {
            repo.removeWebsiteRule(domain)
            _uiState.value = _uiState.value.copy(statusBanner = "Removed $domain")
        }
    }

    fun toggleKeywordFilter(enabled: Boolean) {
        if (!enabled) {
            runWithStrictGate { repo.dataStore.update { it[GuardianKeys.KEYWORD_FILTER_ENABLED] = false } }
        } else {
            viewModelScope.launch(Dispatchers.IO) {
                repo.dataStore.update { it[GuardianKeys.KEYWORD_FILTER_ENABLED] = true }
                refreshDashboardOnly()
            }
        }
    }

    fun addKeyword(keyword: String) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { repo.addKeyword(keyword) }
                .onSuccess { _uiState.value = _uiState.value.copy(statusBanner = "Added keyword filter '$it'") }
                .onFailure { _uiState.value = _uiState.value.copy(statusBanner = it.message ?: "Invalid keyword") }
        }
    }

    fun removeKeyword(keyword: String) {
        runWithStrictGate { repo.removeKeyword(keyword) }
    }

    // ── Focus Mode ───────────────────────────────────────────────
    fun startFocus(profile: String, durationMinutes: Int, breakMinutes: Int, strict: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            val res = FocusEngine.startFocus(
                context = appCtx,
                profile = profile,
                durationMinutes = durationMinutes,
                breakMinutes = breakMinutes,
                isStrict = strict
            )
            _uiState.value = _uiState.value.copy(statusBanner = res.message)
            refreshDashboardOnly()
        }
    }

    fun endFocusEarly() {
        val activeStrict = settings.value.focusStrict || settings.value.strictModeEnabled
        runWithStrictGate(isStrictRule = activeStrict) {
            val res = FocusEngine.endFocus(appCtx, confirmed = true, reason = "Ended via Guardian UI")
            _uiState.value = _uiState.value.copy(statusBanner = res.message)
        }
    }

    // ── Strike Mode ──────────────────────────────────────────────
    fun setStrikeModeEnabled(enabled: Boolean) {
        if (!enabled) {
            runWithStrictGate(isStrictRule = true) {
                StrikeModeEngine.activateStrikeMode(appCtx, enabled = false, reason = "Disabled via UI")
                _uiState.value = _uiState.value.copy(statusBanner = "Strike Mode disabled")
            }
        } else {
            viewModelScope.launch(Dispatchers.IO) {
                StrikeModeEngine.activateStrikeMode(appCtx, enabled = true, reason = "Enabled via UI")
                _uiState.value = _uiState.value.copy(statusBanner = "Strike Mode active")
                refreshDashboardOnly()
            }
        }
    }

    fun updateStrikeDailyLimit(limitMinutes: Int) {
        val currentLimit = settings.value.strikeDailyLimitMinutes
        if (limitMinutes > currentLimit && settings.value.strictModeEnabled) {
            runWithStrictGate(isStrictRule = true) {
                StrikeModeEngine.activateStrikeMode(appCtx, dailyLimitMinutes = limitMinutes)
                _uiState.value = _uiState.value.copy(statusBanner = "Strike limit set to ${limitMinutes}m")
            }
        } else {
            viewModelScope.launch(Dispatchers.IO) {
                StrikeModeEngine.activateStrikeMode(appCtx, dailyLimitMinutes = limitMinutes)
                refreshDashboardOnly()
            }
        }
    }

    fun toggleStrikeCategory(category: GuardianAppCategory, restricted: Boolean) {
        if (category == GuardianAppCategory.ESSENTIAL) return
        val current = settings.value.strikeRestrictedCategories.map { GuardianAppCategory.fromString(it) }.toMutableSet()
        if (restricted) current.add(category) else current.remove(category)
        if (!restricted && settings.value.strictModeEnabled) {
            runWithStrictGate(isStrictRule = true) {
                StrikeModeEngine.activateStrikeMode(appCtx, restrictedCategories = current)
            }
        } else {
            viewModelScope.launch(Dispatchers.IO) {
                StrikeModeEngine.activateStrikeMode(appCtx, restrictedCategories = current)
                refreshDashboardOnly()
            }
        }
    }

    fun grantEmergencyException(durationMinutes: Int, reason: String) {
        viewModelScope.launch(Dispatchers.IO) {
            StrikeModeEngine.grantEmergencyException(appCtx, durationMinutes = durationMinutes, reason = reason)
            _uiState.value = _uiState.value.copy(statusBanner = "Emergency exception granted for ${durationMinutes}m")
            refreshDashboardOnly()
        }
    }

    fun clearEmergencyException() {
        viewModelScope.launch(Dispatchers.IO) {
            StrikeModeEngine.clearEmergencyException(appCtx)
            _uiState.value = _uiState.value.copy(statusBanner = "Emergency exception cleared")
            refreshDashboardOnly()
        }
    }

    fun updateStrikeAddictionConfig(
        monitoringEnabled: Boolean? = null,
        perAppMinutes: Int? = null,
        lockHours: Int? = null
    ) {
        val turningOffWhileStrict = monitoringEnabled == false && settings.value.strictModeEnabled
        val weakeningWhileStrict = settings.value.strictModeEnabled &&
            ((perAppMinutes != null && perAppMinutes > settings.value.strikePerAppAddictionMinutes) ||
                (lockHours != null && lockHours < settings.value.strikePerAppLockHours))
        if (turningOffWhileStrict || weakeningWhileStrict) {
            runWithStrictGate(isStrictRule = true) {
                StrikeModeEngine.activateStrikeMode(
                    context = appCtx,
                    addictionMonitoringEnabled = monitoringEnabled,
                    perAppAddictionMinutes = perAppMinutes,
                    perAppLockHours = lockHours,
                    reason = "Addiction Protection updated via UI"
                )
                _uiState.value = _uiState.value.copy(statusBanner = "Strike Addiction Protection updated")
            }
        } else {
            viewModelScope.launch(Dispatchers.IO) {
                StrikeModeEngine.activateStrikeMode(
                    context = appCtx,
                    addictionMonitoringEnabled = monitoringEnabled,
                    perAppAddictionMinutes = perAppMinutes,
                    perAppLockHours = lockHours,
                    reason = "Addiction Protection updated via UI"
                )
                _uiState.value = _uiState.value.copy(statusBanner = "Strike Addiction Protection updated")
                refreshDashboardOnly()
            }
        }
    }

    fun analyzeAddictionNow() {
        viewModelScope.launch(Dispatchers.IO) {
            val status = StrikeModeEngine.evaluateStrike(appCtx)
            _uiState.value = _uiState.value.copy(
                statusBanner = if (status.activeAddictionLocksCount > 0) {
                    "${status.activeAddictionLocksCount} app(s) locked for health protection."
                } else {
                    "Daily activity analyzed — no excessive single-app addiction detected."
                }
            )
            refreshDashboardOnly()
        }
    }

    // ── Schedules ────────────────────────────────────────────────
    fun createSchedule(
        title: String,
        domainType: String,
        targetsCsv: String,
        ruleType: ScheduleRuleType,
        recurrence: ScheduleRecurrence,
        startHour: Int,
        startMinute: Int,
        endHour: Int,
        endMinute: Int,
        daysCsv: String
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            val rule = ScheduleRuleEntity(
                id = UUID.randomUUID().toString(),
                title = title.trim().ifBlank { "Guardian Schedule" },
                domainType = domainType,
                targetsCsv = targetsCsv,
                ruleType = ruleType.name,
                recurrence = recurrence.name,
                startMinute = startHour * 60 + startMinute,
                endMinute = endHour * 60 + endMinute,
                selectedDaysCsv = daysCsv.ifBlank { "1,2,3,4,5,6,7" },
                isEnabled = true
            )
            repo.upsertScheduleRule(rule)
            GuardianScheduler.rescheduleAll(appCtx)
            _uiState.value = _uiState.value.copy(statusBanner = "Saved schedule '${rule.title}'")
            refreshDashboardOnly()
        }
    }

    fun toggleSchedule(rule: ScheduleRuleEntity, enabled: Boolean) {
        val action: suspend () -> Unit = {
            repo.upsertScheduleRule(rule.copy(isEnabled = enabled))
            GuardianScheduler.rescheduleAll(appCtx)
        }
        if (!enabled && settings.value.strictModeEnabled) {
            runWithStrictGate(isStrictRule = true, action = action)
        } else {
            viewModelScope.launch(Dispatchers.IO) { action(); refreshDashboardOnly() }
        }
    }

    fun deleteSchedule(id: String) {
        runWithStrictGate {
            repo.deleteScheduleRule(id)
            GuardianScheduler.rescheduleAll(appCtx)
        }
    }

    // ── Security & Settings ──────────────────────────────────────
    fun configurePin(pin: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val ok = StrictModeController.setPin(appCtx, pin)
            _uiState.value = _uiState.value.copy(
                statusBanner = if (ok) "Guardian PIN saved." else "PIN must be at least 4 characters."
            )
            refreshDashboardOnly()
        }
    }

    fun setStrictMode(enabled: Boolean, antiUninstall: Boolean? = null, delaySeconds: Int? = null) {
        if (!enabled || (antiUninstall == false)) {
            runWithStrictGate(isStrictRule = true) {
                val res = StrictModeController.setStrictMode(appCtx, enabled, antiUninstall, delaySeconds)
                _uiState.value = _uiState.value.copy(statusBanner = res.message)
            }
        } else {
            viewModelScope.launch(Dispatchers.IO) {
                val res = StrictModeController.setStrictMode(appCtx, enabled, antiUninstall, delaySeconds)
                _uiState.value = _uiState.value.copy(statusBanner = res.message)
                refreshDashboardOnly()
            }
        }
    }

    fun setMasterMonitoring(enabled: Boolean) {
        if (!enabled) {
            runWithStrictGate(isStrictRule = true) {
                repo.dataStore.update { it[GuardianKeys.MONITORING_ENABLED] = false }
                GuardianAuditLogger.logBlocking(appCtx, "SECURITY", "monitoring", "DISABLED", "UI")
                _uiState.value = _uiState.value.copy(statusBanner = "Guardian monitoring paused.")
            }
        } else {
            viewModelScope.launch(Dispatchers.IO) {
                repo.dataStore.update { it[GuardianKeys.MONITORING_ENABLED] = true }
                GuardianScheduler.rescheduleAll(appCtx)
                _uiState.value = _uiState.value.copy(statusBanner = "Guardian monitoring active.")
                refreshDashboardOnly()
            }
        }
    }

    fun setGuardianTheme(themeKey: String) {
        viewModelScope.launch(Dispatchers.IO) {
            repo.dataStore.update { it[GuardianKeys.GUARDIAN_THEME] = themeKey }
            _uiState.value = _uiState.value.copy(statusBanner = "Guardian theme updated.")
        }
    }

    fun loadGplLicenseText(): String = runCatching {
        appCtx.assets.open("licenses/AMNISHIELD_GPL3_LICENSE.txt").bufferedReader().use { it.readText() }
    }.getOrElse {
        "Arkitak Guardian integrates open-source modules adapted from AmniShield (https://github.com/alhaq-studio/amnishield-android), licensed under GNU General Public License v3.0 (GPL-3.0)."
    }

    fun isWebsitePackActive(packId: String): Boolean {
        val items = PreloadedPacks.websitePacks.firstOrNull { it.id == packId }?.items.orEmpty()
        if (items.isEmpty()) return false
        val activeSet = websiteRules.value.filter { it.packId == packId && it.isEnabled }.map { it.domain }.toSet()
        return activeSet.isNotEmpty()
    }

    companion object {
        @Volatile
        private var cachedInstalledApps: List<InstalledAppItem>? = null
    }
}
