package com.jarvis.assistant.automation.scheduler

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Pure-Kotlin schedule specification parser and next-run calculator inspired by Hermes `cron/jobs.py`
 * and `cron/jobs_time.py`.
 *
 * Supports:
 * - Standard 5-field cron expressions (`minute hour dom month dow`, e.g. `"0 9 * * *"`, `"0/15 * * * *"`, `"30 18 * * 1-5"`)
 * - Natural interval expressions (`"every 30 minutes"`, `"every 2 hours"`, `"every day at 08:30"`, `"daily at 21:00"`)
 * - One-shot delays & times (`"in 15 minutes"`, `"in 2 hours"`, `"once in 45m"`, `"at 17:30"`, `"once at 09:00"`)
 */
object CronScheduleParser {

    enum class Kind { CRON, INTERVAL, ONE_SHOT }

    data class ParsedSchedule(
        val canonicalSpec: String,
        val kind: Kind,
        val intervalMs: Long? = null,
        val cronExpr: CronFields? = null,
        val oneShotTargetMs: Long? = null
    )

    data class CronFields(
        val minutes: Set<Int>,
        val hours: Set<Int>,
        val daysOfMonth: Set<Int>,
        val months: Set<Int>,
        val daysOfWeek: Set<Int>,
        val domWildcard: Boolean,
        val dowWildcard: Boolean
    )

    private val INTERVAL_RE = Regex("""^(?:every\s+)?(\d+)\s*(m|min|mins|minute|minutes|h|hr|hrs|hour|hours|d|day|days)$""", RegexOption.IGNORE_CASE)
    private val DAILY_RE = Regex("""^(?:every\s+day|daily)(?:\s+at)?\s+(\d{1,2}):(\d{2})$""", RegexOption.IGNORE_CASE)
    private val IN_DELAY_RE = Regex("""^(?:once\s+)?in\s+(\d+)\s*(m|min|mins|minute|minutes|h|hr|hrs|hour|hours|d|day|days)$""", RegexOption.IGNORE_CASE)
    private val AT_TIME_RE = Regex("""^(?:once\s+)?at\s+(\d{1,2}):(\d{2})$""", RegexOption.IGNORE_CASE)

    fun parse(
        spec: String,
        fromEpochMs: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault()
    ): Result<ParsedSchedule> {
        val raw = spec.trim()
        if (raw.isEmpty()) {
            return Result.failure(IllegalArgumentException("Schedule specification cannot be empty."))
        }

        // 1. Standard 5-field cron expression
        val parts = raw.split(Regex("\\s+"))
        if (parts.size == 5 && looksLikeCronTokens(parts)) {
            val fields = parseCronFields(parts).getOrElse { return Result.failure(it) }
            val minPeriod = detectSimpleMinuteIntervalMs(parts)
            return Result.success(
                ParsedSchedule(
                    canonicalSpec = parts.joinToString(" "),
                    kind = Kind.CRON,
                    intervalMs = minPeriod,
                    cronExpr = fields
                )
            )
        }

        // 2. Daily at HH:mm -> equivalent 5-field cron "m h * * *"
        DAILY_RE.matchEntire(raw)?.let { m ->
            val h = m.groupValues[1].toIntOrNull() ?: -1
            val min = m.groupValues[2].toIntOrNull() ?: -1
            if (h !in 0..23 || min !in 0..59) {
                return Result.failure(IllegalArgumentException("Invalid time '${m.groupValues[1]}:${m.groupValues[2]}'."))
            }
            val expr = "$min $h * * *"
            val fields = parseCronFields(expr.split(" ")).getOrThrow()
            return Result.success(
                ParsedSchedule(
                    canonicalSpec = expr,
                    kind = Kind.CRON,
                    intervalMs = 86_400_000L,
                    cronExpr = fields
                )
            )
        }

        // 3. Interval e.g. "every 30 minutes", "every 2 hours"
        INTERVAL_RE.matchEntire(raw)?.let { m ->
            val n = m.groupValues[1].toLongOrNull() ?: 0L
            val unit = m.groupValues[2].lowercase(Locale.ROOT)
            if (n <= 0L) {
                return Result.failure(IllegalArgumentException("Interval must be positive."))
            }
            val ms = unitToMs(n, unit)
            if (ms < 60_000L) {
                return Result.failure(IllegalArgumentException("Minimum interval is 1 minute."))
            }
            return Result.success(
                ParsedSchedule(
                    canonicalSpec = "every ${formatDurationHuman(ms)}",
                    kind = Kind.INTERVAL,
                    intervalMs = ms
                )
            )
        }

        // 4. One-shot relative delay e.g. "in 15 minutes", "once in 2h"
        IN_DELAY_RE.matchEntire(raw)?.let { m ->
            val n = m.groupValues[1].toLongOrNull() ?: 0L
            val unit = m.groupValues[2].lowercase(Locale.ROOT)
            if (n <= 0L) {
                return Result.failure(IllegalArgumentException("Delay must be positive."))
            }
            val ms = unitToMs(n, unit)
            return Result.success(
                ParsedSchedule(
                    canonicalSpec = "once:${fromEpochMs + ms}",
                    kind = Kind.ONE_SHOT,
                    oneShotTargetMs = fromEpochMs + ms
                )
            )
        }

        // 5. One-shot "at HH:mm" (today if future, else tomorrow)
        AT_TIME_RE.matchEntire(raw)?.let { m ->
            val h = m.groupValues[1].toIntOrNull() ?: -1
            val min = m.groupValues[2].toIntOrNull() ?: -1
            if (h !in 0..23 || min !in 0..59) {
                return Result.failure(IllegalArgumentException("Invalid time '${m.groupValues[1]}:${m.groupValues[2]}'."))
            }
            val target = nextDailyHourMinuteMs(h, min, fromEpochMs, timeZone)
            return Result.success(
                ParsedSchedule(
                    canonicalSpec = "once:$target",
                    kind = Kind.ONE_SHOT,
                    oneShotTargetMs = target
                )
            )
        }

        // 6. Canonical stored one-shot "once:<epochMs>"
        if (raw.startsWith("once:")) {
            val target = raw.removePrefix("once:").toLongOrNull()
            if (target != null && target > 0L) {
                return Result.success(
                    ParsedSchedule(canonicalSpec = raw, kind = Kind.ONE_SHOT, oneShotTargetMs = target)
                )
            }
        }

        return Result.failure(
            IllegalArgumentException(
                "Unrecognized schedule '$spec'. Try cron ('*/15 * * * *', '0 9 * * *'), interval ('every 30 minutes', 'daily at 09:00'), or one-shot ('in 20 minutes', 'at 18:30')."
            )
        )
    }

    fun computeNextRunMs(
        spec: String,
        fromEpochMs: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault()
    ): Long? {
        val parsed = parse(spec, fromEpochMs, timeZone).getOrNull() ?: return null
        return computeNextRunMs(parsed, fromEpochMs, timeZone)
    }

    fun computeNextRunMs(
        parsed: ParsedSchedule,
        fromEpochMs: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault()
    ): Long? {
        return when (parsed.kind) {
            Kind.ONE_SHOT -> parsed.oneShotTargetMs
            Kind.INTERVAL -> fromEpochMs + (parsed.intervalMs ?: return null)
            Kind.CRON -> {
                val fields = parsed.cronExpr ?: return null
                nextCronOccurrenceMs(fields, fromEpochMs, timeZone)
            }
        }
    }

    fun formatTimestamp(ms: Long?, timeZone: TimeZone = TimeZone.getDefault()): String {
        if (ms == null || ms <= 0L) return "none"
        return SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).apply {
            this.timeZone = timeZone
        }.format(Date(ms))
    }

    private fun looksLikeCronTokens(parts: List<String>): Boolean =
        parts.all { tok -> Regex("""^[\d*,\-/]+$""").matches(tok) }

    private fun detectSimpleMinuteIntervalMs(parts: List<String>): Long? {
        val (min, hour, dom, mon, dow) = parts
        if (hour == "*" && dom == "*" && mon == "*" && dow == "*") {
            if (min == "*") return 60_000L
            if (min.startsWith("*/")) {
                val step = min.removePrefix("*/").toLongOrNull()
                if (step != null && step > 0) return step * 60_000L
            }
        }
        if (dom == "*" && mon == "*" && dow == "*" && min.all { it.isDigit() }) {
            if (hour == "*") return 3_600_000L
            if (hour.startsWith("*/")) {
                val step = hour.removePrefix("*/").toLongOrNull()
                if (step != null && step > 0) return step * 3_600_000L
            }
            if (hour.all { it.isDigit() }) return 86_400_000L
        }
        return null
    }

    private fun parseCronFields(parts: List<String>): Result<CronFields> {
        val minutes = parseField(parts[0], 0, 59, "minute").getOrElse { return Result.failure(it) }
        val hours = parseField(parts[1], 0, 23, "hour").getOrElse { return Result.failure(it) }
        val dom = parseField(parts[2], 1, 31, "day-of-month").getOrElse { return Result.failure(it) }
        val months = parseField(parts[3], 1, 12, "month").getOrElse { return Result.failure(it) }
        val dowRaw = parseField(parts[4], 0, 7, "day-of-week").getOrElse { return Result.failure(it) }
        val dow = dowRaw.map { if (it == 7) 0 else it }.toSet()
        return Result.success(
            CronFields(
                minutes = minutes,
                hours = hours,
                daysOfMonth = dom,
                months = months,
                daysOfWeek = dow,
                domWildcard = parts[2] == "*",
                dowWildcard = parts[4] == "*"
            )
        )
    }

    private fun parseField(token: String, min: Int, max: Int, label: String): Result<Set<Int>> {
        val result = LinkedHashSet<Int>()
        for (segment in token.split(',')) {
            if (segment.isBlank()) {
                return Result.failure(IllegalArgumentException("Empty $label segment in '$token'."))
            }
            val stepParts = segment.split('/')
            if (stepParts.size > 2) {
                return Result.failure(IllegalArgumentException("Invalid $label step '$segment'."))
            }
            val step = if (stepParts.size == 2) {
                stepParts[1].toIntOrNull()?.takeIf { it > 0 }
                    ?: return Result.failure(IllegalArgumentException("Invalid $label step '${stepParts[1]}'."))
            } else 1

            val rangePart = stepParts[0]
            val (start, end) = when {
                rangePart == "*" -> min to max
                rangePart.contains('-') -> {
                    val bounds = rangePart.split('-')
                    if (bounds.size != 2) {
                        return Result.failure(IllegalArgumentException("Invalid $label range '$rangePart'."))
                    }
                    val a = bounds[0].toIntOrNull()
                    val b = bounds[1].toIntOrNull()
                    if (a == null || b == null || a < min || b > max || a > b) {
                        return Result.failure(IllegalArgumentException("Out-of-bounds $label range '$rangePart' ($min..$max)."))
                    }
                    a to b
                }
                else -> {
                    val v = rangePart.toIntOrNull()
                    if (v == null || v < min || v > max) {
                        return Result.failure(IllegalArgumentException("Invalid $label value '$rangePart' ($min..$max)."))
                    }
                    if (stepParts.size == 2) v to max else v to v
                }
            }
            var v = start
            while (v <= end) {
                result += v
                v += step
            }
        }
        return if (result.isEmpty()) {
            Result.failure(IllegalArgumentException("Empty $label set from '$token'."))
        } else {
            Result.success(result)
        }
    }

    private fun nextCronOccurrenceMs(
        fields: CronFields,
        fromEpochMs: Long,
        timeZone: TimeZone
    ): Long? {
        val cal = Calendar.getInstance(timeZone).apply {
            timeInMillis = fromEpochMs
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            add(Calendar.MINUTE, 1)
        }
        // Scan up to 366 days ahead (527,040 minutes max; jumps over non-matching months/days/hours fast)
        val maxLimitMs = fromEpochMs + 366L * 86_400_000L
        while (cal.timeInMillis <= maxLimitMs) {
            val month = cal.get(Calendar.MONTH) + 1 // 1..12
            if (month !in fields.months) {
                cal.add(Calendar.MONTH, 1)
                cal.set(Calendar.DAY_OF_MONTH, 1)
                cal.set(Calendar.HOUR_OF_DAY, 0)
                cal.set(Calendar.MINUTE, 0)
                continue
            }
            val dom = cal.get(Calendar.DAY_OF_MONTH)
            val dow = cal.get(Calendar.DAY_OF_WEEK) - 1 // Sun=0..Sat=6
            val dayMatches = when {
                fields.domWildcard && fields.dowWildcard -> true
                fields.domWildcard -> dow in fields.daysOfWeek
                fields.dowWildcard -> dom in fields.daysOfMonth
                else -> (dom in fields.daysOfMonth) || (dow in fields.daysOfWeek)
            }
            if (!dayMatches) {
                cal.add(Calendar.DAY_OF_MONTH, 1)
                cal.set(Calendar.HOUR_OF_DAY, 0)
                cal.set(Calendar.MINUTE, 0)
                continue
            }
            val hour = cal.get(Calendar.HOUR_OF_DAY)
            if (hour !in fields.hours) {
                cal.add(Calendar.HOUR_OF_DAY, 1)
                cal.set(Calendar.MINUTE, 0)
                continue
            }
            val minute = cal.get(Calendar.MINUTE)
            if (minute in fields.minutes) {
                return cal.timeInMillis
            }
            cal.add(Calendar.MINUTE, 1)
        }
        return null
    }

    private fun nextDailyHourMinuteMs(hour: Int, minute: Int, fromEpochMs: Long, tz: TimeZone): Long {
        val cal = Calendar.getInstance(tz).apply {
            timeInMillis = fromEpochMs
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        if (cal.timeInMillis <= fromEpochMs) {
            cal.add(Calendar.DAY_OF_MONTH, 1)
        }
        return cal.timeInMillis
    }

    private fun unitToMs(value: Long, unit: String): Long = when {
        unit.startsWith("d") -> value * 86_400_000L
        unit.startsWith("h") -> value * 3_600_000L
        else -> value * 60_000L
    }

    private fun formatDurationHuman(ms: Long): String = when {
        ms % 86_400_000L == 0L -> "${ms / 86_400_000L}d"
        ms % 3_600_000L == 0L -> "${ms / 3_600_000L}h"
        else -> "${ms / 60_000L}m"
    }
}
