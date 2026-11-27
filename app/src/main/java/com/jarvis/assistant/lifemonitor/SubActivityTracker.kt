package com.jarvis.assistant.lifemonitor

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.Calendar

/**
 * Tracks active time spent inside specific in-app sub-activities (e.g. Reels vs Feed vs DMs)
 * and persists daily aggregates into [InAppActivityDailyDao] on sub-activity transitions.
 */
object SubActivityTracker {

    private data class ActiveSegment(
        val packageName: String,
        val appLabel: String,
        val subActivity: String,
        val enteredAtMs: Long
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    @Volatile
    private var currentSegment: ActiveSegment? = null

    fun onScreenObserved(
        ctx: Context,
        packageName: String,
        subActivity: String,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val app = ctx.applicationContext
        if (packageName.isBlank() || packageName == app.packageName || LifeMonitorPreferences.isMonitoringPaused(app)) {
            flushCurrent(app, nowMs)
            return
        }

        val finished: ActiveSegment?
        synchronized(lock) {
            val cur = currentSegment
            if (cur != null && cur.packageName == packageName && cur.subActivity == subActivity) {
                return
            }
            finished = cur
            val label = resolveLabel(app, packageName)
            currentSegment = ActiveSegment(packageName, label, subActivity, nowMs)
        }

        if (finished != null) {
            val deltaMs = (nowMs - finished.enteredAtMs).coerceIn(0L, 4 * 3_600_000L)
            if (deltaMs >= 2_000L) {
                val dateKey = LifeMonitorPreferences.dateKey(finished.enteredAtMs)
                val cal = Calendar.getInstance().apply { timeInMillis = finished.enteredAtMs }
                val isNight = ActivityMonitoringEngine.isNightHour(cal.get(Calendar.HOUR_OF_DAY))
                scope.launch {
                    recordDwell(
                        ctx = app,
                        dateKey = dateKey,
                        packageName = finished.packageName,
                        appLabel = finished.appLabel,
                        subActivity = finished.subActivity,
                        durationMs = deltaMs,
                        isNight = isNight,
                        incrementSession = true,
                        updatedAtMs = nowMs
                    )
                }
            }
        }
    }

    fun flushCurrent(ctx: Context, nowMs: Long = System.currentTimeMillis()) {
        val app = ctx.applicationContext
        val finished: ActiveSegment?
        synchronized(lock) {
            finished = currentSegment
            currentSegment = null
        }
        if (finished != null) {
            val deltaMs = (nowMs - finished.enteredAtMs).coerceIn(0L, 4 * 3_600_000L)
            if (deltaMs >= 2_000L) {
                val dateKey = LifeMonitorPreferences.dateKey(finished.enteredAtMs)
                val cal = Calendar.getInstance().apply { timeInMillis = finished.enteredAtMs }
                val isNight = ActivityMonitoringEngine.isNightHour(cal.get(Calendar.HOUR_OF_DAY))
                scope.launch {
                    recordDwell(
                        ctx = app,
                        dateKey = dateKey,
                        packageName = finished.packageName,
                        appLabel = finished.appLabel,
                        subActivity = finished.subActivity,
                        durationMs = deltaMs,
                        isNight = isNight,
                        incrementSession = true,
                        updatedAtMs = nowMs
                    )
                }
            }
        }
    }

    suspend fun recordDwell(
        ctx: Context,
        dateKey: String,
        packageName: String,
        appLabel: String,
        subActivity: String,
        durationMs: Long,
        isNight: Boolean,
        incrementSession: Boolean = true,
        updatedAtMs: Long = System.currentTimeMillis()
    ) {
        if (durationMs <= 0L) return
        val app = ctx.applicationContext
        val dao = LifeMonitorDatabase.getInstance(app).inAppActivityDailyDao()
        val id = "$dateKey|$packageName|$subActivity"
        val existing = dao.getById(id)
        val merged = InAppActivityDailyEntity(
            id = id,
            dateKey = dateKey,
            packageName = packageName,
            appLabel = appLabel.ifBlank { resolveLabel(app, packageName) },
            subActivity = subActivity,
            durationMs = (existing?.durationMs ?: 0L) + durationMs,
            nightDurationMs = (existing?.nightDurationMs ?: 0L) + if (isNight) durationMs else 0L,
            sessionCount = (existing?.sessionCount ?: 0) + if (incrementSession) 1 else 0,
            blockedBounceCount = existing?.blockedBounceCount ?: 0,
            updatedAtMs = updatedAtMs
        )
        dao.upsert(merged)
    }

    suspend fun recordBlockedBounce(
        ctx: Context,
        packageName: String,
        subActivity: String,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val app = ctx.applicationContext
        val dateKey = LifeMonitorPreferences.dateKey(nowMs)
        val dao = LifeMonitorDatabase.getInstance(app).inAppActivityDailyDao()
        val id = "$dateKey|$packageName|$subActivity"
        val existing = dao.getById(id)
        val merged = InAppActivityDailyEntity(
            id = id,
            dateKey = dateKey,
            packageName = packageName,
            appLabel = existing?.appLabel ?: resolveLabel(app, packageName),
            subActivity = subActivity,
            durationMs = existing?.durationMs ?: 0L,
            nightDurationMs = existing?.nightDurationMs ?: 0L,
            sessionCount = existing?.sessionCount ?: 0,
            blockedBounceCount = (existing?.blockedBounceCount ?: 0) + 1,
            updatedAtMs = nowMs
        )
        dao.upsert(merged)
    }

    fun recordBlockedBounceAsync(ctx: Context, packageName: String, subActivity: String, nowMs: Long = System.currentTimeMillis()) {
        val app = ctx.applicationContext
        scope.launch {
            runCatching { recordBlockedBounce(app, packageName, subActivity, nowMs) }
        }
    }

    private fun resolveLabel(ctx: Context, pkg: String): String = try {
        val pm = ctx.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    } catch (_: Throwable) {
        pkg.substringAfterLast('.')
    }
}
