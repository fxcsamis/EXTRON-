/*
 * Adapted from AmniShield UsageStatsHelper
 * Copyright (C) Alhaq Studio / AmniShield Contributors — GPL-3.0
 */
package com.arkitak.guardian.analytics

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.pm.PackageManager
import com.arkitak.guardian.core.TimeTools
import com.jarvis.assistant.lifemonitor.LifeMonitorPreferences
import java.util.concurrent.ConcurrentHashMap

object UsageStatsHelper {

    data class RawAppUsage(
        val packageName: String,
        val foregroundMs: Long,
        val launchCount: Int,
        val lastUsedMs: Long
    )

    data class SyntheticUsageEvent(
        val packageName: String,
        val eventType: Int,
        val timestampMs: Long
    )

    @Volatile
    internal var syntheticEventsOverride: ((Long, Long) -> List<SyntheticUsageEvent>)? = null

    private const val MIN_WINDOW_FLOOR_MS = 1_000L
    private const val EXCLUDED_PKG_CACHE_TTL_MS = 60_000L
    private const val HISTORICAL_SAFETY_MARGIN_MS = 60_000L
    private const val MAX_PAST_WINDOW_CACHE_ENTRIES = 64

    @Volatile
    private var cachedExcludedPackages: Set<String> = emptySet()

    @Volatile
    private var excludedCachedAtElapsedMs: Long = 0L

    private val pastWindowCache = ConcurrentHashMap<String, Map<String, RawAppUsage>>()

    fun clearCaches() {
        pastWindowCache.clear()
        cachedExcludedPackages = emptySet()
        excludedCachedAtElapsedMs = 0L
    }

    fun queryWindowUsage(
        context: Context,
        startMs: Long,
        endMs: Long
    ): Map<String, RawAppUsage> {
        if (endMs <= startMs) return emptyMap()
        val app = context.applicationContext
        val excludedPkgs = getOrBuildExcludedPackages(app)

        val override = syntheticEventsOverride
        if (override != null) {
            return aggregateFromEvents(override(startMs, endMs), startMs, endMs, excludedPkgs)
        }

        val cacheKey = "${startMs}_${endMs}"
        val isCompletedPastWindow = endMs < (System.currentTimeMillis() - HISTORICAL_SAFETY_MARGIN_MS)
        if (isCompletedPastWindow) {
            pastWindowCache[cacheKey]?.let { return it }
        }

        val usm = app.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
            ?: return emptyMap()

        val events = try {
            usm.queryEvents(startMs, endMs)
        } catch (_: Throwable) {
            null
        } ?: return fallbackAggregateStats(usm, startMs, endMs, excludedPkgs)

        val parsed = ArrayList<SyntheticUsageEvent>(256)
        val ev = UsageEvents.Event()
        while (events.hasNextEvent()) {
            events.getNextEvent(ev)
            val pkg = ev.packageName.orEmpty()
            if (pkg.isBlank()) continue
            @Suppress("DEPRECATION")
            val type = when (ev.eventType) {
                UsageEvents.Event.ACTIVITY_RESUMED,
                UsageEvents.Event.MOVE_TO_FOREGROUND -> 1
                UsageEvents.Event.ACTIVITY_PAUSED,
                UsageEvents.Event.MOVE_TO_BACKGROUND,
                UsageEvents.Event.ACTIVITY_STOPPED -> 2
                UsageEvents.Event.SCREEN_NON_INTERACTIVE -> 3
                else -> 0
            }
            if (type != 0) {
                parsed.add(SyntheticUsageEvent(pkg, type, ev.timeStamp))
            }
        }

        val fromEvents = aggregateFromEvents(parsed, startMs, endMs, excludedPkgs)
        val result = if (fromEvents.isNotEmpty()) {
            fromEvents
        } else {
            fallbackAggregateStats(usm, startMs, endMs, excludedPkgs)
        }
        if (isCompletedPastWindow) {
            if (pastWindowCache.size >= MAX_PAST_WINDOW_CACHE_ENTRIES) {
                pastWindowCache.clear()
            }
            pastWindowCache[cacheKey] = result
        }
        return result
    }

    private fun aggregateFromEvents(
        events: List<SyntheticUsageEvent>,
        startMs: Long,
        endMs: Long,
        excludedPkgs: Set<String>
    ): Map<String, RawAppUsage> {
        val activeStart = ConcurrentHashMap<String, Long>()
        val totals = HashMap<String, Long>()
        val launches = HashMap<String, Int>()
        val lastUsed = HashMap<String, Long>()

        val sorted = events.sortedBy { it.timestampMs }
        for (e in sorted) {
            val ts = e.timestampMs.coerceIn(startMs, endMs)
            when (e.eventType) {
                1 -> { // foreground resume
                    if (!activeStart.containsKey(e.packageName)) {
                        activeStart[e.packageName] = ts
                    }
                    launches[e.packageName] = (launches[e.packageName] ?: 0) + 1
                    lastUsed[e.packageName] = maxOf(lastUsed[e.packageName] ?: 0L, ts)
                }
                2 -> { // background / paused / stopped
                    val started = activeStart.remove(e.packageName)
                    if (started != null && ts > started) {
                        val delta = ts - started
                        if (delta >= MIN_WINDOW_FLOOR_MS) {
                            totals[e.packageName] = (totals[e.packageName] ?: 0L) + delta
                        }
                    }
                    lastUsed[e.packageName] = maxOf(lastUsed[e.packageName] ?: 0L, ts)
                }
                3 -> { // screen non-interactive closes all active foreground spans
                    val keys = activeStart.keys.toList()
                    for (k in keys) {
                        val started = activeStart.remove(k)
                        if (started != null && ts > started) {
                            val delta = ts - started
                            if (delta >= MIN_WINDOW_FLOOR_MS) {
                                totals[k] = (totals[k] ?: 0L) + delta
                            }
                        }
                    }
                }
            }
        }

        // Close still-active span up to endMs (bounded to max 2 hours per orphan session)
        activeStart.forEach { (pkg, started) ->
            if (endMs > started) {
                val delta = (endMs - started).coerceAtMost(2 * 3_600_000L)
                if (delta >= MIN_WINDOW_FLOOR_MS) {
                    totals[pkg] = (totals[pkg] ?: 0L) + delta
                    lastUsed[pkg] = maxOf(lastUsed[pkg] ?: 0L, endMs)
                }
            }
        }

        val out = LinkedHashMap<String, RawAppUsage>()
        val allPkgs = (totals.keys + launches.keys).distinct()
        for (pkg in allPkgs) {
            if (pkg in excludedPkgs) continue
            val ms = totals[pkg] ?: 0L
            val cnt = launches[pkg] ?: 0
            if (ms <= 0L && cnt <= 0) continue
            out[pkg] = RawAppUsage(
                packageName = pkg,
                foregroundMs = ms,
                launchCount = cnt,
                lastUsedMs = lastUsed[pkg] ?: startMs
            )
        }
        return out
    }

    private fun fallbackAggregateStats(
        usm: UsageStatsManager,
        startMs: Long,
        endMs: Long,
        excludedPkgs: Set<String>
    ): Map<String, RawAppUsage> {
        val map = try {
            usm.queryAndAggregateUsageStats(startMs, endMs)
        } catch (_: Throwable) {
            null
        } ?: return emptyMap()

        val out = LinkedHashMap<String, RawAppUsage>()
        map.forEach { (pkg, st) ->
            if (pkg in excludedPkgs) return@forEach
            val ms = st.totalTimeInForeground
            if (ms <= 0L) return@forEach
            out[pkg] = RawAppUsage(
                packageName = pkg,
                foregroundMs = ms,
                launchCount = 0,
                lastUsedMs = st.lastTimeUsed
            )
        }
        return out
    }

    private fun getOrBuildExcludedPackages(context: Context): Set<String> {
        val nowElapsed = android.os.SystemClock.elapsedRealtime()
        val cached = cachedExcludedPackages
        if (syntheticEventsOverride == null &&
            cached.isNotEmpty() &&
            (nowElapsed - excludedCachedAtElapsedMs) < EXCLUDED_PKG_CACHE_TTL_MS
        ) {
            return cached
        }
        return buildExcludedPackages(context).also {
            if (syntheticEventsOverride == null) {
                cachedExcludedPackages = it
                excludedCachedAtElapsedMs = nowElapsed
            }
        }
    }

    private fun buildExcludedPackages(context: Context): Set<String> {
        val set = LinkedHashSet<String>()
        set.add(context.packageName)
        set.add("android")
        set.add("com.android.systemui")
        set.addAll(LifeMonitorPreferences.getLauncherPackages(context))
        runCatching {
            val intent = android.content.Intent(android.content.Intent.ACTION_MAIN).apply {
                addCategory(android.content.Intent.CATEGORY_HOME)
            }
            @Suppress("DEPRECATION")
            context.packageManager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY).forEach {
                it.activityInfo?.packageName?.let { p -> set.add(p) }
            }
        }
        return set
    }

    fun getAppTotalMinutesToday(
        context: Context,
        packageName: String,
        nowMs: Long = System.currentTimeMillis()
    ): Int {
        val start = TimeTools.getStartOfDayMs(nowMs)
        val usage = queryWindowUsage(context, start, nowMs)[packageName] ?: return 0
        return (usage.foregroundMs / 60_000L).toInt()
    }
}
