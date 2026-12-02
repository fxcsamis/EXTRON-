/*
 * Adapted from AmniShield (https://github.com/alhaq-studio/amnishield-android)
 * Copyright (C) Alhaq Studio / AmniShield Contributors
 * Licensed under the GNU General Public License v3.0 (GPL-3.0).
 * Modifications for ARKITAK GUARDIAN integrated in com.arkitak.guardian.
 */
package com.arkitak.guardian.core

import com.arkitak.guardian.data.ScheduleRecurrence
import com.arkitak.guardian.data.ScheduleRuleEntity
import java.util.Calendar
import java.util.TimeZone

/**
 * Deterministic schedule window evaluation supporting same-day and midnight-spanning intervals
 * across DAILY and WEEKLY recurrences (Calendar.SUNDAY..Calendar.SATURDAY).
 */
object ScheduleUtils {

    fun isDailyWindowActive(
        startMinute: Int,
        endMinute: Int,
        nowMillis: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault()
    ): Boolean {
        if (startMinute == endMinute) return true
        val cal = Calendar.getInstance(timeZone).apply { timeInMillis = nowMillis }
        val currentMin = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        return if (startMinute < endMinute) {
            currentMin in startMinute until endMinute
        } else {
            // Spans across midnight (e.g., 22:00 -> 06:00)
            currentMin >= startMinute || currentMin < endMinute
        }
    }

    fun isWeeklyWindowActive(
        startMinute: Int,
        endMinute: Int,
        selectedDays: Set<Int>,
        nowMillis: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault()
    ): Boolean {
        if (selectedDays.isEmpty()) return false
        val cal = Calendar.getInstance(timeZone).apply { timeInMillis = nowMillis }
        val today = cal.get(Calendar.DAY_OF_WEEK)
        val currentMin = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        if (startMinute == endMinute) {
            return selectedDays.contains(today)
        }
        return if (startMinute < endMinute) {
            selectedDays.contains(today) && currentMin in startMinute until endMinute
        } else {
            // Midnight crossing: either started today >= startMinute, or started yesterday < endMinute
            val yesterday = if (today == Calendar.SUNDAY) Calendar.SATURDAY else today - 1
            (selectedDays.contains(today) && currentMin >= startMinute) ||
                (selectedDays.contains(yesterday) && currentMin < endMinute)
        }
    }

    fun getDailyWindowEndTime(
        startMinute: Int,
        endMinute: Int,
        nowMillis: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault()
    ): Long? {
        if (!isDailyWindowActive(startMinute, endMinute, nowMillis, timeZone)) return null
        val cal = Calendar.getInstance(timeZone).apply { timeInMillis = nowMillis }
        val currentMin = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        if (startMinute >= endMinute && currentMin >= startMinute) {
            cal.add(Calendar.DAY_OF_YEAR, 1)
        }
        cal.set(Calendar.HOUR_OF_DAY, endMinute / 60)
        cal.set(Calendar.MINUTE, endMinute % 60)
        return cal.timeInMillis
    }

    fun getWeeklyWindowEndTime(
        startMinute: Int,
        endMinute: Int,
        selectedDays: Set<Int>,
        nowMillis: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault()
    ): Long? {
        if (!isWeeklyWindowActive(startMinute, endMinute, selectedDays, nowMillis, timeZone)) return null
        val cal = Calendar.getInstance(timeZone).apply { timeInMillis = nowMillis }
        val currentMin = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        if (startMinute >= endMinute && currentMin >= startMinute) {
            cal.add(Calendar.DAY_OF_YEAR, 1)
        }
        cal.set(Calendar.HOUR_OF_DAY, endMinute / 60)
        cal.set(Calendar.MINUTE, endMinute % 60)
        return cal.timeInMillis
    }

    fun parseDaysCsv(csv: String): Set<Int> {
        if (csv.isBlank()) return emptySet()
        return csv.split(',')
            .mapNotNull { it.trim().toIntOrNull() }
            .filter { it in Calendar.SUNDAY..Calendar.SATURDAY }
            .toSet()
    }

    fun formatDaysCsv(days: Set<Int>): String =
        days.filter { it in Calendar.SUNDAY..Calendar.SATURDAY }.sorted().joinToString(",")

    fun isWithinWindow(
        startMinute: Int,
        endMinute: Int,
        selectedDays: Set<Int> = emptySet(),
        nowMs: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault()
    ): Boolean = if (selectedDays.isEmpty()) {
        isDailyWindowActive(startMinute, endMinute, nowMs, timeZone)
    } else {
        isWeeklyWindowActive(startMinute, endMinute, selectedDays, nowMs, timeZone)
    }

    fun isRuleActiveNow(
        rule: ScheduleRuleEntity,
        nowMs: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault()
    ): Boolean {
        if (!rule.isEnabled) return false
        if (rule.activeUntilMs in 1..nowMs) return false
        return when (rule.recurrence.trim().uppercase()) {
            ScheduleRecurrence.ALWAYS.name -> true
            ScheduleRecurrence.WEEKLY.name -> {
                val days = parseDaysCsv(rule.selectedDaysCsv)
                isWeeklyWindowActive(rule.startMinute, rule.endMinute, days, nowMs, timeZone)
            }
            ScheduleRecurrence.HOURLY.name -> {
                val cal = Calendar.getInstance(timeZone).apply { timeInMillis = nowMs }
                val minuteInHour = cal.get(Calendar.MINUTE)
                val endMin = (rule.durationMinutes.coerceIn(1, 59))
                minuteInHour < endMin
            }
            else -> isDailyWindowActive(rule.startMinute, rule.endMinute, nowMs, timeZone)
        }
    }
}
