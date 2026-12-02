package com.arkitak.guardian.data

import android.content.Context
import android.content.pm.PackageManager
import com.arkitak.guardian.core.AppCategoryClassifier
import com.arkitak.guardian.core.GuardianAuditLogger
import com.arkitak.guardian.core.TimeTools
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Single authoritative repository uniting GuardianDatabase (Room), GuardianDataStore,
 * bundled AmniShield domain blocklists, and lock-free accessibility hot caches.
 */
class GuardianRepository private constructor(private val context: Context) {

    private val appCtx = context.applicationContext
    val db: GuardianDatabase = GuardianDatabase.getInstance(appCtx)
    val dataStore: GuardianDataStore = GuardianDataStore(appCtx)
    val domainBlocklistEngine = com.arkitak.guardian.website.DomainBlocklistEngine()
    private val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Lock-free in-memory snapshots updated asynchronously on startup & rule mutations
    private val appRulesCache = ConcurrentHashMap<String, AppBlockRuleEntity>()
    private val allowlistCache = ConcurrentHashMap<String, AppAllowlistEntity>()
    private val blockedWebDomainsCache = ConcurrentHashMap.newKeySet<String>()
    private val allowlistWebDomainsCache = ConcurrentHashMap.newKeySet<String>()
    private val blockedKeywordsCache = ConcurrentHashMap.newKeySet<String>()
    private val scheduleRulesCache = ConcurrentHashMap<String, ScheduleRuleEntity>()

    @Volatile
    private var cachesWarm = false

    val settingsFlow: Flow<GuardianSettingsSnapshot> = dataStore.settingsFlow
    val appRulesFlow: Flow<List<AppBlockRuleEntity>> = db.appRuleDao().observeAll()
    val allowlistFlow: Flow<List<AppAllowlistEntity>> = db.allowlistDao().observeAll()
    val websiteRulesFlow: Flow<List<WebsiteRuleEntity>> = db.websiteRuleDao().observeAll()
    val keywordRulesFlow: Flow<List<KeywordRuleEntity>> = db.keywordRuleDao().observeAll()
    val schedulesFlow: Flow<List<ScheduleRuleEntity>> = db.scheduleDao().observeAll()
    val focusHistoryFlow: Flow<List<FocusSessionEntity>> = db.focusSessionDao().observeRecent(50)
    val strikeEventsFlow: Flow<List<StrikeEventEntity>> = db.strikeEventDao().observeRecent(50)
    val auditLogsFlow: Flow<List<BlockingAuditEntity>> = db.auditDao().observeRecent(100)

    fun warmCachesAsync() {
        repoScope.launch { warmCaches() }
    }

    suspend fun warmCaches() {
        val snap = dataStore.getSnapshot()
        val appRules = db.appRuleDao().getAll()
        appRulesCache.clear()
        appRules.forEach { appRulesCache[it.packageName] = it }

        val allow = db.allowlistDao().getAll()
        allowlistCache.clear()
        allow.forEach { allowlistCache[it.packageName] = it }

        val webRules = db.websiteRuleDao().getAll()
        blockedWebDomainsCache.clear()
        allowlistWebDomainsCache.clear()
        if (snap.adultPackEnabled) {
            blockedWebDomainsCache.addAll(PreloadedPacks.loadBundledAdultDomains(appCtx))
        }
        webRules.filter { it.isEnabled }.forEach { r ->
            val d = normalizeDomain(r.domain)
            if (d.isNotBlank()) {
                if (r.isAllowlist) allowlistWebDomainsCache.add(d)
                else blockedWebDomainsCache.add(d)
            }
        }

        val kwRules = db.keywordRuleDao().getAll()
        blockedKeywordsCache.clear()
        if (snap.adultPackEnabled) {
            blockedKeywordsCache.addAll(PreloadedPacks.adultKeywords)
        }
        kwRules.filter { it.isEnabled }.forEach { k ->
            val clean = k.keyword.trim().lowercase(Locale.ROOT)
            if (clean.isNotBlank()) blockedKeywordsCache.add(clean)
        }

        val schedules = db.scheduleDao().getAll()
        scheduleRulesCache.clear()
        schedules.forEach { scheduleRulesCache[it.id] = it }

        val activeAssetPacks = LinkedHashSet<String>()
        if (snap.adultPackEnabled) activeAssetPacks.add("web_adult")
        webRules.filter { it.isEnabled && it.packId.isNotBlank() && it.packId != "custom" }
            .forEach { activeAssetPacks.add(it.packId) }
        domainBlocklistEngine.loadPacksFromAssets(appCtx, activeAssetPacks)

        cachesWarm = true
    }

    fun getCachedAppRule(pkg: String): AppBlockRuleEntity? = appRulesCache[pkg]
    fun getCachedAllAppRules(): Collection<AppBlockRuleEntity> = appRulesCache.values
    fun isPackageAllowlistedCached(pkg: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val entry = allowlistCache[pkg] ?: return false
        return entry.isPermanent || entry.expiresAtMs > nowMs
    }

    fun getCachedBlockedDomains(): Set<String> {
        if (!cachesWarm) {
            val snap = dataStore.getHotSnapshot()
            if (snap.adultPackEnabled && blockedWebDomainsCache.isEmpty()) {
                blockedWebDomainsCache.addAll(PreloadedPacks.loadBundledAdultDomains(appCtx))
            }
        }
        return blockedWebDomainsCache
    }

    fun getCachedAllowlistedDomains(): Set<String> = allowlistWebDomainsCache
    fun getCachedBlockedKeywords(): Set<String> {
        if (!cachesWarm && dataStore.getHotSnapshot().adultPackEnabled && blockedKeywordsCache.isEmpty()) {
            blockedKeywordsCache.addAll(PreloadedPacks.adultKeywords)
        }
        return blockedKeywordsCache
    }

    fun getCachedSchedules(): Collection<ScheduleRuleEntity> = scheduleRulesCache.values

    suspend fun blockApp(
        packageName: String,
        appLabel: String? = null,
        durationMinutes: Int = 0,
        dailyLimitMinutes: Int = 0,
        launchLimitPerDay: Int = 0,
        cooldownSeconds: Int = 0,
        strictLocked: Boolean = false,
        reason: String = "Blocked via Arkitak Guardian"
    ): AppBlockRuleEntity {
        val cleanPkg = packageName.trim()
        val label = appLabel?.takeIf { it.isNotBlank() } ?: resolveAppLabel(cleanPkg)
        val existing = db.appRuleDao().getByPackage(cleanPkg)
        val now = System.currentTimeMillis()
        val until = if (durationMinutes > 0) now + durationMinutes * 60_000L else 0L
        val rule = AppBlockRuleEntity(
            packageName = cleanPkg,
            appLabel = label,
            category = existing?.category ?: AppCategoryClassifier.classify(cleanPkg, label).name,
            isBlocked = true,
            blockedUntilMs = until,
            dailyLimitMinutes = if (dailyLimitMinutes > 0) dailyLimitMinutes else (existing?.dailyLimitMinutes ?: 0),
            launchLimitPerDay = if (launchLimitPerDay > 0) launchLimitPerDay else (existing?.launchLimitPerDay ?: 0),
            cooldownSeconds = if (cooldownSeconds > 0) cooldownSeconds else (existing?.cooldownSeconds ?: 0),
            scheduleStartMinute = existing?.scheduleStartMinute ?: -1,
            scheduleEndMinute = existing?.scheduleEndMinute ?: -1,
            scheduleDaysCsv = existing?.scheduleDaysCsv ?: "",
            strictLocked = strictLocked || (existing?.strictLocked ?: false),
            reason = reason,
            updatedAtMs = now
        )
        db.appRuleDao().upsert(rule)
        appRulesCache[cleanPkg] = rule
        GuardianAuditLogger.logBlocking(
            appCtx,
            domainType = "APP",
            target = cleanPkg,
            action = "BLOCK_ADDED",
            source = "REPOSITORY",
            details = "label=$label, durationMin=$durationMinutes, reason=$reason"
        )
        return rule
    }

    suspend fun unblockApp(packageName: String, reason: String = "Unblocked by user"): Boolean {
        val cleanPkg = packageName.trim()
        val existing = db.appRuleDao().getByPackage(cleanPkg)
        if (existing != null) {
            if (existing.dailyLimitMinutes > 0 || existing.launchLimitPerDay > 0) {
                val updated = existing.copy(
                    isBlocked = false,
                    blockedUntilMs = 0L,
                    strictLocked = false,
                    reason = reason,
                    updatedAtMs = System.currentTimeMillis()
                )
                db.appRuleDao().upsert(updated)
                appRulesCache[cleanPkg] = updated
            } else {
                db.appRuleDao().deleteByPackage(cleanPkg)
                appRulesCache.remove(cleanPkg)
            }
        } else {
            appRulesCache.remove(cleanPkg)
        }
        GuardianAuditLogger.logBlocking(
            appCtx,
            domainType = "APP",
            target = cleanPkg,
            action = "UNBLOCKED",
            source = "REPOSITORY",
            details = reason
        )
        return existing != null
    }

    suspend fun setAppQuotaAndLaunchLimit(
        packageName: String,
        dailyQuotaMinutes: Int,
        launchLimitPerDay: Int,
        cooldownSeconds: Int = 0
    ) {
        val cleanPkg = packageName.trim()
        val label = resolveAppLabel(cleanPkg)
        val existing = db.appRuleDao().getByPackage(cleanPkg)
        val updated = (existing ?: AppBlockRuleEntity(
            packageName = cleanPkg,
            appLabel = label,
            category = AppCategoryClassifier.classify(cleanPkg, label).name
        )).copy(
            dailyLimitMinutes = dailyQuotaMinutes.coerceAtLeast(0),
            launchLimitPerDay = launchLimitPerDay.coerceAtLeast(0),
            cooldownSeconds = cooldownSeconds.coerceAtLeast(0),
            updatedAtMs = System.currentTimeMillis()
        )
        db.appRuleDao().upsert(updated)
        appRulesCache[cleanPkg] = updated
    }

    suspend fun setAllowlisted(packageName: String, allow: Boolean, reason: String = "Allowlisted") {
        val cleanPkg = packageName.trim()
        if (allow) {
            val item = AppAllowlistEntity(
                packageName = cleanPkg,
                appLabel = resolveAppLabel(cleanPkg),
                isPermanent = true,
                reason = reason
            )
            db.allowlistDao().upsert(item)
            allowlistCache[cleanPkg] = item
        } else {
            db.allowlistDao().deleteByPackage(cleanPkg)
            allowlistCache.remove(cleanPkg)
        }
    }

    suspend fun addWebsiteRule(
        rawDomain: String,
        category: String = "custom",
        isAllowlist: Boolean = false,
        packId: String = "custom"
    ): String {
        val clean = normalizeDomain(rawDomain)
        require(clean.isNotBlank() && clean.contains('.')) { "Invalid domain: $rawDomain" }
        val entity = WebsiteRuleEntity(
            domain = clean,
            category = category.trim().ifBlank { "custom" },
            isAllowlist = isAllowlist,
            packId = packId,
            isEnabled = true
        )
        db.websiteRuleDao().upsert(entity)
        if (isAllowlist) {
            allowlistWebDomainsCache.add(clean)
            blockedWebDomainsCache.remove(clean)
        } else {
            blockedWebDomainsCache.add(clean)
            allowlistWebDomainsCache.remove(clean)
        }
        GuardianAuditLogger.logBlocking(
            appCtx,
            domainType = "WEBSITE",
            target = clean,
            action = if (isAllowlist) "ALLOWLIST_ADD" else "RULE_ADD",
            source = "REPOSITORY",
            details = "category=$category, pack=$packId"
        )
        return clean
    }

    suspend fun removeWebsiteRule(rawDomain: String): Boolean {
        val clean = normalizeDomain(rawDomain)
        db.websiteRuleDao().deleteByDomain(clean)
        val removed = blockedWebDomainsCache.remove(clean) || allowlistWebDomainsCache.remove(clean)
        GuardianAuditLogger.logBlocking(
            appCtx,
            domainType = "WEBSITE",
            target = clean,
            action = "RULE_REMOVE",
            source = "REPOSITORY"
        )
        return removed
    }

    suspend fun toggleWebsitePack(packId: String, enabled: Boolean) {
        val pack = PreloadedPacks.websitePacks.firstOrNull { it.id == packId } ?: return
        if (enabled) {
            val rules = pack.items.mapNotNull {
                val d = normalizeDomain(it)
                if (d.isBlank()) null else WebsiteRuleEntity(
                    domain = d,
                    category = pack.category,
                    isAllowlist = false,
                    packId = pack.id,
                    isEnabled = true
                )
            }
            db.websiteRuleDao().upsertAll(rules)
        } else {
            db.websiteRuleDao().deleteByPack(packId)
        }
        warmCaches()
    }

    suspend fun addKeyword(rawKeyword: String, packId: String = "custom"): String {
        val clean = rawKeyword.trim().lowercase(Locale.ROOT)
        require(clean.length >= 2) { "Keyword too short: $rawKeyword" }
        db.keywordRuleDao().upsert(KeywordRuleEntity(keyword = clean, packId = packId, isEnabled = true))
        blockedKeywordsCache.add(clean)
        return clean
    }

    suspend fun removeKeyword(rawKeyword: String) {
        val clean = rawKeyword.trim().lowercase(Locale.ROOT)
        db.keywordRuleDao().deleteByKeyword(clean)
        blockedKeywordsCache.remove(clean)
    }

    suspend fun upsertScheduleRule(rule: ScheduleRuleEntity) {
        db.scheduleDao().upsert(rule)
        scheduleRulesCache[rule.id] = rule
    }

    suspend fun deleteScheduleRule(id: String) {
        db.scheduleDao().deleteById(id)
        scheduleRulesCache.remove(id)
    }

    fun resolveAppLabel(pkg: String): String = try {
        val pm = appCtx.packageManager
        @Suppress("DEPRECATION")
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, PackageManager.GET_META_DATA)).toString()
    } catch (_: Throwable) {
        pkg.substringAfterLast('.').replaceFirstChar { it.titlecase(Locale.US) }
    }

    fun resolveTargets(rawQuery: String): List<Pair<String, String>> {
        val q = rawQuery.trim()
        if (q.isBlank()) return emptyList()
        val lower = q.lowercase(Locale.ROOT)
        val selfPkg = appCtx.packageName
        val results = LinkedHashMap<String, String>()

        if (q.contains('.') && !q.contains(' ') && q != selfPkg) {
            results[q] = resolveAppLabel(q)
            return results.entries.map { it.key to it.value }
        }

        AppCategoryClassifier.knownAliases().forEach { (keys, pairs) ->
            if (keys.any { k -> lower == k || (k.length >= 2 && lower.contains(k)) }) {
                pairs.forEach { (p, l) -> results[p] = l }
            }
        }

        runCatching {
            val pm = appCtx.packageManager
            @Suppress("DEPRECATION")
            val apps = pm.getInstalledApplications(PackageManager.GET_META_DATA)
            for (info in apps) {
                if (info.packageName == selfPkg) continue
                val label = runCatching { pm.getApplicationLabel(info).toString() }.getOrNull().orEmpty()
                if (label.isBlank()) continue
                val ll = label.lowercase(Locale.ROOT)
                if (ll == lower || ll.contains(lower) || lower.contains(ll)) {
                    results.putIfAbsent(info.packageName, label)
                }
            }
        }
        return results.entries.map { it.key to it.value }
    }

    fun normalizeDomain(raw: String): String {
        var text = raw.trim().lowercase(Locale.ROOT)
        if (text.startsWith("http://")) text = text.substring(7)
        if (text.startsWith("https://")) text = text.substring(8)
        if (text.startsWith("www.")) text = text.substring(4)
        val cut = text.indexOfAny(charArrayOf('/', ':', '?', '#', '\\'))
        if (cut != -1) text = text.substring(0, cut)
        return text.trim().trimEnd('.')
    }

    companion object {
        @Volatile
        private var instance: GuardianRepository? = null

        fun getInstance(context: Context): GuardianRepository =
            instance ?: synchronized(this) {
                instance ?: GuardianRepository(context.applicationContext).also {
                    instance = it
                    it.warmCachesAsync()
                }
            }

        internal suspend fun resetAllForTest(context: Context) {
            val appCtx = context.applicationContext
            val existing = instance ?: GuardianRepository(appCtx)
            existing.repoScope.coroutineContext[kotlinx.coroutines.Job]?.children?.forEach { it.cancel() }
            runCatching { existing.db.appRuleDao().clearAll() }
            runCatching { existing.db.allowlistDao().clearAll() }
            runCatching { existing.db.websiteRuleDao().clearAll() }
            runCatching { existing.db.keywordRuleDao().clearAll() }
            runCatching { existing.db.scheduleDao().clearAll() }
            runCatching { existing.db.focusSessionDao().clearAll() }
            runCatching { existing.db.strikeEventDao().clearAll() }
            runCatching { existing.db.auditDao().clearAll() }
            runCatching { existing.dataStore.clearAllForTest() }
            existing.domainBlocklistEngine.clear()
            existing.appRulesCache.clear()
            existing.allowlistCache.clear()
            existing.blockedWebDomainsCache.clear()
            existing.allowlistWebDomainsCache.clear()
            existing.blockedKeywordsCache.clear()
            existing.scheduleRulesCache.clear()
            existing.cachesWarm = false
            com.arkitak.guardian.strike.StrikeModeEngine.todayMinutesOverrideForTest = null
            com.arkitak.guardian.strike.StrikeModeEngine.setTodayMinutesCache(0, 0L)
            com.arkitak.guardian.blocker.AppBlocker.packageMinutesOverrideForTest = null
            com.arkitak.guardian.blocker.AppBlocker.clearAllCooldowns()
            com.arkitak.guardian.reels.ReelBlocker.clearAllCooldowns()
            com.arkitak.guardian.website.WebsiteBlockerDetector.clearAllCooldowns()
            com.arkitak.guardian.keyword.KeywordBlocker.clearAllCooldowns()
            com.arkitak.guardian.analytics.UsageStatsHelper.syntheticEventsOverride = null
            synchronized(this) {
                instance = null
            }
            GuardianDatabase.closeAndResetForTest()
        }
    }
}
