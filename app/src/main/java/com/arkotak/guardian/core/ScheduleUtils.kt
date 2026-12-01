/*
 * Adapted from AmniShield (https://github.com/alhaq-studio/amnishield-android)
 * Copyright (C) Alhaq Studio / AmniShield Contributors
 * Licensed under the GNU General Public License v3.0 (GPL-3.0).
 * Modifications for ARKOTAK GUARDIAN integrated in com.arkotak.guardian.
 */
package com.arkotak.guardian.core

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
}
