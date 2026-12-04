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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
    private val cacheSyncMutex = Mutex()
    private val coldFallbackLock = Any()

    // Lock-free immutable in-memory snapshots swapped atomically under cacheSyncMutex
    @Volatile private var appRulesCache: Map<String, AppBlockRuleEntity> = emptyMap()
    @Volatile private var allowlistCache: Map<String, AppAllowlistEntity> = emptyMap()
    @Volatile private var blockedWebDomainsCache: Set<String> = emptySet()
    @Volatile private var allowlistWebDomainsCache: Set<String> = emptySet()
    @Volatile private var blockedKeywordsCache: Set<String> = emptySet()
    @Volatile private var scheduleRulesCache: Map<String, ScheduleRuleEntity> = emptyMap()
    @Volatile private var loadedAssetPackIds: Set<String>? = null
    private val appLabelCache = ConcurrentHashMap<String, String>()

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
        cacheSyncMutex.withLock {
            warmCachesLocked()
        }
    }

    private suspend fun warmCachesLocked() {
        val snap = dataStore.getSnapshot()
        val appRules = db.appRuleDao().getAll()
        appRulesCache = appRules.associateBy { it.packageName }

        val allow = db.allowlistDao().getAll()
        allowlistCache = allow.associateBy { it.packageName }

        val webRules = db.websiteRuleDao().getAll()
        val nextBlockedDomains = LinkedHashSet<String>()
        val nextAllowDomains = LinkedHashSet<String>()
        if (snap.adultPackEnabled) {
            nextBlockedDomains.addAll(PreloadedPacks.loadBundledAdultDomains(appCtx))
        }
        webRules.filter { it.isEnabled }.forEach { r ->
            val d = normalizeDomain(r.domain)
            if (d.isNotBlank()) {
                if (r.isAllowlist) nextAllowDomains.add(d)
                else nextBlockedDomains.add(d)
            }
        }
        blockedWebDomainsCache = nextBlockedDomains
        allowlistWebDomainsCache = nextAllowDomains

        val kwRules = db.keywordRuleDao().getAll()
        val nextBlockedKeywords = LinkedHashSet<String>()
        if (snap.adultPackEnabled) {
            nextBlockedKeywords.addAll(PreloadedPacks.adultKeywords)
        }
        kwRules.filter { it.isEnabled }.forEach { k ->
            val clean = k.keyword.trim().lowercase(Locale.ROOT)
            if (clean.isNotBlank()) nextBlockedKeywords.add(clean)
        }
        blockedKeywordsCache = nextBlockedKeywords

        val schedules = db.scheduleDao().getAll()
        scheduleRulesCache = schedules.associateBy { it.id }

        val activeAssetPacks = LinkedHashSet<String>()
        if (snap.adultPackEnabled) activeAssetPacks.add("web_adult")
        webRules.filter { it.isEnabled && it.packId.isNotBlank() && it.packId != "custom" }
            .forEach { activeAssetPacks.add(it.packId) }
        if (loadedAssetPackIds != activeAssetPacks) {
            domainBlocklistEngine.loadPacksFromAssets(appCtx, activeAssetPacks)
            loadedAssetPackIds = activeAssetPacks.toSet()
        }

        cachesWarm = true
    }

    fun getCachedAppRule(pkg: String): AppBlockRuleEntity? = appRulesCache[pkg]
    fun getCachedAllAppRules(): Collection<AppBlockRuleEntity> = appRulesCache.values
    fun isPackageAllowlistedCached(pkg: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val entry = allowlistCache[pkg] ?: return false
        return entry.isPermanent || entry.expiresAtMs > nowMs
    }

    fun getCachedBlockedDomains(): Set<String> {
        if (!cachesWarm && blockedWebDomainsCache.isEmpty() && dataStore.getHotSnapshot().adultPackEnabled) {
            synchronized(coldFallbackLock) {
                if (!cachesWarm && blockedWebDomainsCache.isEmpty() && dataStore.getHotSnapshot().adultPackEnabled) {
                    blockedWebDomainsCache = PreloadedPacks.loadBundledAdultDomains(appCtx)
                }
            }
        }
        return blockedWebDomainsCache
    }

    fun getCachedAllowlistedDomains(): Set<String> = allowlistWebDomainsCache
    fun getCachedBlockedKeywords(): Set<String> {
        if (!cachesWarm && blockedKeywordsCache.isEmpty() && dataStore.getHotSnapshot().adultPackEnabled) {
            synchronized(coldFallbackLock) {
                if (!cachesWarm && blockedKeywordsCache.isEmpty() && dataStore.getHotSnapshot().adultPackEnabled) {
                    blockedKeywordsCache = PreloadedPacks.adultKeywords
                }
            }
        }
        return blockedKeywordsCache
    }

    fun getCachedSchedules(): Collection<ScheduleRuleEntity> = scheduleRulesCache.values

    suspend fun isUnbypassableLockActive(
        packageName: String,
        nowMs: Long = System.currentTimeMillis()
    ): AppBlockRuleEntity? {
        val cleanPkg = packageName.trim()
        val rule = db.appRuleDao().getByPackage(cleanPkg)
            ?: appRulesCache[cleanPkg]
            ?: return null
        val notExpired = rule.blockedUntilMs == 0L || rule.blockedUntilMs > nowMs
        return if (rule.isBlocked && rule.addictionLocked && rule.unbypassableUntilMs > nowMs && notExpired) {
            rule
        } else {
            null
        }
    }

    suspend fun blockApp(
        packageName: String,
        appLabel: String? = null,
        durationMinutes: Int = 0,
        dailyLimitMinutes: Int = 0,
        launchLimitPerDay: Int = 0,
        cooldownSeconds: Int = 0,
        strictLocked: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
        unbypassableMinutes: Int = 0,
        addictionLocked: Boolean = false,
        lockReasonType: String = "",
        reason: String = "Blocked via Arkitak Guardian"
    ): AppBlockRuleEntity {
        val cleanPkg = packageName.trim()
        val label = appLabel?.takeIf { it.isNotBlank() } ?: resolveAppLabel(cleanPkg)
        val reqUntil = if (durationMinutes > 0) nowMs + durationMinutes * 60_000L else 0L
        val reqUnbypassableUntil = if (unbypassableMinutes > 0) nowMs + unbypassableMinutes * 60_000L else 0L
        val rule = cacheSyncMutex.withLock {
            val existing = db.appRuleDao().getByPackage(cleanPkg)
            val existingUnbypassableActive = existing != null && existing.addictionLocked && existing.unbypassableUntilMs > nowMs
            val effectiveAddictionLocked = addictionLocked || existingUnbypassableActive
            val effectiveUnbypassableUntil = maxOf(
                if (existingUnbypassableActive) existing!!.unbypassableUntilMs else 0L,
                reqUnbypassableUntil
            )
            val baseUntil = when {
                reqUntil > 0L && effectiveUnbypassableUntil > 0L -> maxOf(reqUntil, effectiveUnbypassableUntil)
                effectiveUnbypassableUntil > 0L && durationMinutes == 0 -> effectiveUnbypassableUntil
                else -> reqUntil
            }
            val effectiveReasonType = when {
                lockReasonType.isNotBlank() -> lockReasonType
                existingUnbypassableActive -> existing?.lockReasonType.orEmpty()
                else -> ""
            }
            val built = AppBlockRuleEntity(
                packageName = cleanPkg,
                appLabel = label,
                category = existing?.category ?: AppCategoryClassifier.classify(cleanPkg, label).name,
                isBlocked = true,
                blockedUntilMs = baseUntil,
                dailyLimitMinutes = if (dailyLimitMinutes > 0) dailyLimitMinutes else (existing?.dailyLimitMinutes ?: 0),
                launchLimitPerDay = if (launchLimitPerDay > 0) launchLimitPerDay else (existing?.launchLimitPerDay ?: 0),
                cooldownSeconds = if (cooldownSeconds > 0) cooldownSeconds else (existing?.cooldownSeconds ?: 0),
                scheduleStartMinute = existing?.scheduleStartMinute ?: -1,
                scheduleEndMinute = existing?.scheduleEndMinute ?: -1,
                scheduleDaysCsv = existing?.scheduleDaysCsv ?: "",
                strictLocked = strictLocked || effectiveAddictionLocked || (existing?.strictLocked ?: false),
                unbypassableUntilMs = effectiveUnbypassableUntil,
                addictionLocked = effectiveAddictionLocked,
                lockReasonType = effectiveReasonType,
                reason = reason,
                updatedAtMs = nowMs
            )
            db.appRuleDao().upsert(built)
            appRulesCache = appRulesCache + (cleanPkg to built)
            built
        }
        GuardianAuditLogger.logBlocking(
            appCtx,
            domainType = if (rule.addictionLocked) "STRIKE_MODE" else "APP",
            target = cleanPkg,
            action = if (rule.addictionLocked) "ADDICTION_LOCK_ADDED" else "BLOCK_ADDED",
            source = "REPOSITORY",
            details = "label=$label, durationMin=$durationMinutes, unbypassableMin=$unbypassableMinutes, reason=$reason"
        )
        return rule
    }

    suspend fun unblockApp(
        packageName: String,
        reason: String = "Unblocked by user",
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        val cleanPkg = packageName.trim()
        var deniedByAddictionLock = false
        val existed = cacheSyncMutex.withLock {
            val existing = db.appRuleDao().getByPackage(cleanPkg)
            if (existing != null && existing.isBlocked && existing.addictionLocked && existing.unbypassableUntilMs > nowMs) {
                deniedByAddictionLock = true
                false
            } else if (existing != null) {
                if (existing.dailyLimitMinutes > 0 || existing.launchLimitPerDay > 0) {
                    val updated = existing.copy(
                        isBlocked = false,
                        blockedUntilMs = 0L,
                        strictLocked = false,
                        unbypassableUntilMs = 0L,
                        addictionLocked = false,
                        lockReasonType = "",
                        reason = reason,
                        updatedAtMs = nowMs
                    )
                    db.appRuleDao().upsert(updated)
                    appRulesCache = appRulesCache + (cleanPkg to updated)
                } else {
                    db.appRuleDao().deleteByPackage(cleanPkg)
                    appRulesCache = appRulesCache - cleanPkg
                }
                true
            } else {
                appRulesCache = appRulesCache - cleanPkg
                false
            }
        }
        if (deniedByAddictionLock) {
            GuardianAuditLogger.logBlocking(
                appCtx,
                domainType = "STRIKE_MODE",
                target = cleanPkg,
                action = "UNBLOCK_DENIED_ADDICTION_LOCK",
                source = "REPOSITORY",
                details = "Refused unblock request ($reason): unbypassable Strike Addiction Protection still active"
            )
            return false
        }
        GuardianAuditLogger.logBlocking(
            appCtx,
            domainType = "APP",
            target = cleanPkg,
            action = "UNBLOCKED",
            source = "REPOSITORY",
            details = reason
        )
        return existed
    }

    suspend fun setAppQuotaAndLaunchLimit(
        packageName: String,
        dailyQuotaMinutes: Int,
        launchLimitPerDay: Int,
        cooldownSeconds: Int = 0
    ) {
        val cleanPkg = packageName.trim()
        val label = resolveAppLabel(cleanPkg)
        cacheSyncMutex.withLock {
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
            appRulesCache = appRulesCache + (cleanPkg to updated)
        }
    }

    suspend fun setAllowlisted(
        packageName: String,
        allow: Boolean,
        reason: String = "Allowlisted",
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        val cleanPkg = packageName.trim()
        if (allow && isUnbypassableLockActive(cleanPkg, nowMs) != null) {
            GuardianAuditLogger.logBlocking(
                appCtx,
                domainType = "STRIKE_MODE",
                target = cleanPkg,
                action = "ALLOWLIST_DENIED_ADDICTION_LOCK",
                source = "REPOSITORY",
                details = "Cannot allowlist an app under active Strike Addiction Protection"
            )
            return false
        }
        cacheSyncMutex.withLock {
            if (allow) {
                val item = AppAllowlistEntity(
                    packageName = cleanPkg,
                    appLabel = resolveAppLabel(cleanPkg),
                    isPermanent = true,
                    reason = reason
                )
                db.allowlistDao().upsert(item)
                allowlistCache = allowlistCache + (cleanPkg to item)
            } else {
                db.allowlistDao().deleteByPackage(cleanPkg)
                allowlistCache = allowlistCache - cleanPkg
            }
        }
        return true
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
        cacheSyncMutex.withLock {
            db.websiteRuleDao().upsert(entity)
            if (isAllowlist) {
                allowlistWebDomainsCache = allowlistWebDomainsCache + clean
                blockedWebDomainsCache = blockedWebDomainsCache - clean
            } else {
                blockedWebDomainsCache = blockedWebDomainsCache + clean
                allowlistWebDomainsCache = allowlistWebDomainsCache - clean
            }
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
        val removed = cacheSyncMutex.withLock {
            db.websiteRuleDao().deleteByDomain(clean)
            val wasPresent = (clean in blockedWebDomainsCache) || (clean in allowlistWebDomainsCache)
            blockedWebDomainsCache = blockedWebDomainsCache - clean
            allowlistWebDomainsCache = allowlistWebDomainsCache - clean
            wasPresent
        }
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
        cacheSyncMutex.withLock {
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
            warmCachesLocked()
        }
    }

    suspend fun addKeyword(rawKeyword: String, packId: String = "custom"): String {
        val clean = rawKeyword.trim().lowercase(Locale.ROOT)
        require(clean.length >= 2) { "Keyword too short: $rawKeyword" }
        cacheSyncMutex.withLock {
            db.keywordRuleDao().upsert(KeywordRuleEntity(keyword = clean, packId = packId, isEnabled = true))
            blockedKeywordsCache = blockedKeywordsCache + clean
        }
        return clean
    }

    suspend fun removeKeyword(rawKeyword: String) {
        val clean = rawKeyword.trim().lowercase(Locale.ROOT)
        cacheSyncMutex.withLock {
            db.keywordRuleDao().deleteByKeyword(clean)
            blockedKeywordsCache = blockedKeywordsCache - clean
        }
    }

    suspend fun upsertScheduleRule(rule: ScheduleRuleEntity) {
        cacheSyncMutex.withLock {
            db.scheduleDao().upsert(rule)
            scheduleRulesCache = scheduleRulesCache + (rule.id to rule)
        }
    }

    suspend fun deleteScheduleRule(id: String) {
        cacheSyncMutex.withLock {
            db.scheduleDao().deleteById(id)
            scheduleRulesCache = scheduleRulesCache - id
        }
    }

    fun resolveAppLabel(pkg: String): String {
        appLabelCache[pkg]?.let { return it }
        val resolved = try {
            val pm = appCtx.packageManager
            @Suppress("DEPRECATION")
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, PackageManager.GET_META_DATA)).toString()
        } catch (_: Throwable) {
            pkg.substringAfterLast('.').replaceFirstChar { it.titlecase(Locale.US) }
        }
        if (appLabelCache.size >= 256) appLabelCache.clear()
        appLabelCache[pkg] = resolved
        return resolved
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
            existing.appRulesCache = emptyMap()
            existing.allowlistCache = emptyMap()
            existing.blockedWebDomainsCache = emptySet()
            existing.allowlistWebDomainsCache = emptySet()
            existing.blockedKeywordsCache = emptySet()
            existing.scheduleRulesCache = emptyMap()
            existing.loadedAssetPackIds = null
            existing.appLabelCache.clear()
            existing.cachesWarm = false
            com.arkitak.guardian.analytics.UsageStatsHelper.clearCaches()
            com.arkitak.guardian.blocker.GuardianAccessibilityPipeline.resetForTest()
            com.arkitak.guardian.blocker.GuardianOverlayManager.dismiss()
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
