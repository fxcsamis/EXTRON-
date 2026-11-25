package com.jarvis.assistant.automation.scheduler

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class CronScheduleParserTest {

    private val utc = TimeZone.getTimeZone("UTC")

    private fun utcEpoch(year: Int, month1Based: Int, day: Int, hour: Int, minute: Int): Long {
        return Calendar.getInstance(utc).apply {
            set(year, month1Based - 1, day, hour, minute, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }

    @Test
    fun parsesAndAdvancesFiveFieldCronAcrossWeekdays() {
        // Friday 2026-11-20 19:00 UTC -> weekday 1-5 at 09:30 should jump to Monday 2026-11-23 09:30 UTC
        val fridayEvening = utcEpoch(2026, 11, 20, 19, 0)
        val parsed = CronScheduleParser.parse("30 9 * * 1-5", fridayEvening, utc).getOrThrow()
        assertEquals(CronScheduleParser.Kind.CRON, parsed.kind)

        val next = CronScheduleParser.computeNextRunMs(parsed, fridayEvening, utc)
        assertNotNull(next)
        assertEquals(utcEpoch(2026, 11, 23, 9, 30), next)
    }

    @Test
    fun parsesStepMinutesCron() {
        val base = utcEpoch(2026, 11, 24, 10, 7)
        val next = CronScheduleParser.computeNextRunMs("*/15 * * * *", base, utc)
        assertEquals(utcEpoch(2026, 11, 24, 10, 15), next)
    }

    @Test
    fun parsesDailyAndIntervals() {
        val morning = utcEpoch(2026, 11, 24, 8, 0)
        val daily = CronScheduleParser.parse("daily at 09:15", morning, utc).getOrThrow()
        assertEquals(CronScheduleParser.Kind.CRON, daily.kind)
        assertEquals("15 9 * * *", daily.canonicalSpec)
        assertEquals(utcEpoch(2026, 11, 24, 9, 15), CronScheduleParser.computeNextRunMs(daily, morning, utc))

        val interval = CronScheduleParser.parse("every 30 minutes", morning, utc).getOrThrow()
        assertEquals(CronScheduleParser.Kind.INTERVAL, interval.kind)
        assertEquals(1_800_000L, interval.intervalMs)
        assertEquals(morning + 1_800_000L, CronScheduleParser.computeNextRunMs(interval, morning, utc))
    }

    @Test
    fun parsesOneShotDelaysAndAtTimeRollover() {
        val now = utcEpoch(2026, 11, 24, 18, 45)
        val inDelay = CronScheduleParser.parse("in 20 minutes", now, utc).getOrThrow()
        assertEquals(CronScheduleParser.Kind.ONE_SHOT, inDelay.kind)
        assertEquals(now + 20 * 60_000L, inDelay.oneShotTargetMs)

        // "at 18:30" when current time is 18:45 must schedule for tomorrow 18:30
        val atPastToday = CronScheduleParser.parse("at 18:30", now, utc).getOrThrow()
        assertEquals(CronScheduleParser.Kind.ONE_SHOT, atPastToday.kind)
        assertEquals(utcEpoch(2026, 11, 25, 18, 30), atPastToday.oneShotTargetMs)
    }

    @Test
    fun rejectsMalformedCronAndEmptyInputs() {
        assertTrue(CronScheduleParser.parse("").isFailure)
        assertTrue(CronScheduleParser.parse("99 9 * * *").isFailure)
        assertTrue(CronScheduleParser.parse("0 25 * * *").isFailure)
        assertTrue(CronScheduleParser.parse("every 0 minutes").isFailure)
        assertTrue(CronScheduleParser.parse("sometime next century").isFailure)
    }
}
