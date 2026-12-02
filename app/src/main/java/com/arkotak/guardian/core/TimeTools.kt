/*
 * Adapted from AmniShield (https://github.com/alhaq-studio/amnishield-android)
 * Copyright (C) Alhaq Studio / AmniShield Contributors
 * Licensed under the GNU General Public License v3.0 (GPL-3.0).
 * Modifications for ARKOTAK GUARDIAN integrated in com.arkotak.guardian.
 */
package com.arkotak.guardian.core

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

object TimeTools {

    fun getCurrentDate(nowMs: Long = System.currentTimeMillis(), timeZone: TimeZone = TimeZone.getDefault()): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        sdf.timeZone = timeZone
        return sdf.format(Date(nowMs))
    }

    fun getStartOfDayMillis(
        offsetDays: Int = 0,
        nowMs: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault()
    ): Long {
        return Calendar.getInstance(timeZone).apply {
            timeInMillis = nowMs
            if (offsetDays != 0) {
                add(Calendar.DAY_OF_YEAR, -offsetDays)
            }
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }

    fun getEndOfDayMillis(
        offsetDays: Int = 0,
        nowMs: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault()
    ): Long {
        return Calendar.getInstance(timeZone).apply {
            timeInMillis = nowMs
            if (offsetDays != 0) {
                add(Calendar.DAY_OF_YEAR, -offsetDays)
            }
            set(Calendar.HOUR_OF_DAY, 23)
            set(Calendar.MINUTE, 59)
            set(Calendar.SECOND, 59)
            set(Calendar.MILLISECOND, 999)
        }.timeInMillis
    }

    fun currentMinuteOfDay(nowMs: Long = System.currentTimeMillis(), timeZone: TimeZone = TimeZone.getDefault()): Int {
        val cal = Calendar.getInstance(timeZone).apply { timeInMillis = nowMs }
        return cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
    }

    fun formatMinutes(minutes: Int): String {
        val safe = minutes.coerceAtLeast(0)
        val h = safe / 60
        val m = safe % 60
        return when {
            h > 0 && m > 0 -> "${h}h ${m}m"
            h > 0 -> "${h}h"
            else -> "${m}m"
        }
    }

    fun formatDurationMs(ms: Long): String = formatMinutes((ms / 60_000L).toInt())

    fun formatMinuteOfDay(minuteOfDay: Int): String {
        val clamped = ((minuteOfDay % 1440) + 1440) % 1440
        val h24 = clamped / 60
        val m = clamped % 60
        val amPm = if (h24 >= 12) "PM" else "AM"
        val h12 = when {
            h24 == 0 -> 12
            h24 > 12 -> h24 - 12
            else -> h24
        }
        return String.format(Locale.US, "%d:%02d %s", h12, m, amPm)
    }

    fun getStartOfDayMs(
        nowMs: Long = System.currentTimeMillis(),
        offsetDaysAgo: Int = 0,
        timeZone: TimeZone = TimeZone.getDefault()
    ): Long = getStartOfDayMillis(offsetDays = offsetDaysAgo, nowMs = nowMs, timeZone = timeZone)

    fun getEndOfDayMs(
        nowMs: Long = System.currentTimeMillis(),
        offsetDaysAgo: Int = 0,
        timeZone: TimeZone = TimeZone.getDefault()
    ): Long = getEndOfDayMillis(offsetDays = offsetDaysAgo, nowMs = nowMs, timeZone = timeZone)

    fun formatDayOfWeek(nowMs: Long, timeZone: TimeZone = TimeZone.getDefault()): String {
        val sdf = SimpleDateFormat("EEE", Locale.US)
        sdf.timeZone = timeZone
        return sdf.format(Date(nowMs))
    }

    fun formatTimestamp(timestampMs: Long, timeZone: TimeZone = TimeZone.getDefault()): String {
        if (timestampMs <= 0L) return "Unknown"
        val sdf = SimpleDateFormat("MMM d, h:mm a", Locale.US)
        sdf.timeZone = timeZone
        return sdf.format(Date(timestampMs))
    }

    fun formatMinutesHuman(minutes: Int): String = formatMinutes(minutes)
}
