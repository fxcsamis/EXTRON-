package com.arkitak.guardian.scheduler

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.arkitak.guardian.core.GuardianConstants
import com.arkitak.guardian.core.ScheduleUtils
import com.arkitak.guardian.data.GuardianRepository
import com.arkitak.guardian.data.ScheduleRuleEntity

object GuardianScheduler {

    private const val REQ_STRIKE_CHECK = 6401
    private const val REQ_FOCUS_AUTO_END = 6402
    private const val REQ_MIDNIGHT_RESET = 6403
    private const val REQ_SCHEDULE_BASE = 6500

    fun scheduleFocusAutoEnd(context: Context, endAtMs: Long) {
        if (endAtMs <= System.currentTimeMillis()) return
        val app = context.applicationContext
        val am = app.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val intent = Intent(app, GuardianAlarmReceiver::class.java).apply {
            action = GuardianConstants.ACTION_FOCUS_END
        }
        val pi = PendingIntent.getBroadcast(
            app, REQ_FOCUS_AUTO_END, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        scheduleExactOrAllowIdle(am, endAtMs, pi)
    }

    fun cancelFocusAutoEnd(context: Context) {
        val app = context.applicationContext
        val am = app.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val intent = Intent(app, GuardianAlarmReceiver::class.java).apply {
            action = GuardianConstants.ACTION_FOCUS_END
        }
        val pi = PendingIntent.getBroadcast(
            app, REQ_FOCUS_AUTO_END, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        runCatching { am.cancel(pi) }
    }

    suspend fun rescheduleAll(context: Context, nowMs: Long = System.currentTimeMillis()) {
        val app = context.applicationContext
        val am = app.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val repo = GuardianRepository.getInstance(app)
        repo.warmCaches()
        val snap = repo.dataStore.getSnapshot()

        // 1. Periodic Strike Mode evaluation (every 10 min)
        val strikeIntent = Intent(app, GuardianAlarmReceiver::class.java).apply {
            action = GuardianConstants.ACTION_STRIKE_CHECK
        }
        val strikePi = PendingIntent.getBroadcast(
            app, REQ_STRIKE_CHECK, strikeIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        runCatching {
            am.setInexactRepeating(
                AlarmManager.RTC_WAKEUP,
                nowMs + 10 * 60_000L,
                10 * 60_000L,
                strikePi
            )
        }

        // 2. Focus auto-end if active
        if (snap.focusActive && snap.focusEndAtMs > nowMs) {
            scheduleFocusAutoEnd(app, snap.focusEndAtMs)
        } else {
            cancelFocusAutoEnd(app)
        }

        // 3. Midnight reset alarm
        val cal = java.util.Calendar.getInstance().apply {
            timeInMillis = nowMs
            set(java.util.Calendar.HOUR_OF_DAY, 0)
            set(java.util.Calendar.MINUTE, 1)
            set(java.util.Calendar.SECOND, 0)
            set(java.util.Calendar.MILLISECOND, 0)
            add(java.util.Calendar.DAY_OF_YEAR, 1)
        }
        val midnightIntent = Intent(app, GuardianAlarmReceiver::class.java).apply {
            action = GuardianConstants.ACTION_STRIKE_CHECK
        }
        val midnightPi = PendingIntent.getBroadcast(
            app, REQ_MIDNIGHT_RESET, midnightIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        scheduleExactOrAllowIdle(am, cal.timeInMillis, midnightPi)

        // 4. Recurring Focus schedules auto-start (and cancel any stale alarm slots)
        val schedules = repo.db.scheduleDao().getAll().filter {
            it.isEnabled &&
                it.domainType.equals("FOCUS_MODE", ignoreCase = true) &&
                !it.ruleType.equals("CHEAT", ignoreCase = true)
        }.take(15)
        schedules.forEachIndexed { idx, rule ->
            scheduleRuleTrigger(app, am, REQ_SCHEDULE_BASE + idx, rule, nowMs)
        }
        for (unusedIdx in schedules.size until 15) {
            val cancelIntent = Intent(app, GuardianAlarmReceiver::class.java).apply {
                action = GuardianConstants.ACTION_FOCUS_START
            }
            val cancelPi = PendingIntent.getBroadcast(
                app, REQ_SCHEDULE_BASE + unusedIdx, cancelIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            runCatching { am.cancel(cancelPi) }
        }
    }

    private fun scheduleRuleTrigger(
        context: Context,
        am: AlarmManager,
        reqCode: Int,
        rule: ScheduleRuleEntity,
        nowMs: Long
    ) {
        val nextMs = computeNextStartMs(rule.startMinute, nowMs)
        val intent = Intent(context, GuardianAlarmReceiver::class.java).apply {
            action = GuardianConstants.ACTION_FOCUS_START
            putExtra(GuardianConstants.EXTRA_RULE_ID, rule.id)
        }
        val pi = PendingIntent.getBroadcast(
            context, reqCode, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        scheduleExactOrAllowIdle(am, nextMs, pi)
    }

    private fun computeNextStartMs(startMinute: Int, nowMs: Long): Long {
        val h = (startMinute / 60).coerceIn(0, 23)
        val m = (startMinute % 60).coerceIn(0, 59)
        val cal = java.util.Calendar.getInstance().apply {
            timeInMillis = nowMs
            set(java.util.Calendar.HOUR_OF_DAY, h)
            set(java.util.Calendar.MINUTE, m)
            set(java.util.Calendar.SECOND, 0)
            set(java.util.Calendar.MILLISECOND, 0)
            if (timeInMillis <= nowMs + 10_000L) {
                add(java.util.Calendar.DAY_OF_YEAR, 1)
            }
        }
        return cal.timeInMillis
    }

    private fun scheduleExactOrAllowIdle(am: AlarmManager, triggerAtMs: Long, pi: PendingIntent) {
        runCatching {
            val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()
            if (canExact) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi)
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi)
            }
        }
    }

    fun isFocusScheduleActiveNow(rule: ScheduleRuleEntity, nowMs: Long = System.currentTimeMillis()): Boolean {
        return ScheduleUtils.isRuleActiveNow(rule, nowMs)
    }
}
