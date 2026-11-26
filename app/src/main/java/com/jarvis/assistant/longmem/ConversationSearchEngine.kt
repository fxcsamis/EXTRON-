package com.jarvis.assistant.longmem

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Pure-Kotlin keyword + date-range search engine over ARKITAK's existing
 * conversation records (LongMemory jsonl / gzip archives + ChatRepository turns).
 * Requires zero external embedding or vector-DB libraries.
 */
object ConversationSearchEngine {

    data class TranscriptRecord(
        val dayKey: String,
        val timestampMs: Long,
        val userText: String,
        val assistantText: String,
        val source: String = "longmem"
    )

    data class DateBounds(
        val startMs: Long?,
        val endMsExclusive: Long?,
        val label: String
    )

    data class SearchHit(
        val record: TranscriptRecord,
        val score: Double,
        val matchedTerms: List<String>,
        val snippet: String
    )

    private val NON_WORD = Regex("""[^\p{L}\p{M}\p{N}]+""")
    private val ISO_DAY = Regex("""^\d{4}-\d{2}-\d{2}$""")
    private val RELATIVE_DAYS = Regex("""^(?:last[_\s-]*)?(\d+)[_\s-]*(d|day|days|w|week|weeks)$""", RegexOption.IGNORE_CASE)

    fun tokenize(text: String): List<String> = text
        .lowercase(Locale.ROOT)
        .replace(NON_WORD, " ")
        .trim()
        .split(' ')
        .filter { it.length >= 2 }

    fun parseDateRange(
        dateRange: String?,
        nowMs: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault()
    ): Result<DateBounds> {
        val raw = dateRange?.trim().orEmpty()
        if (raw.isEmpty() || raw.equals("all", ignoreCase = true) || raw.equals("any", ignoreCase = true)) {
            return Result.success(DateBounds(null, null, "all"))
        }
        val lower = raw.lowercase(Locale.ROOT)
        val dayStartCal = Calendar.getInstance(timeZone).apply {
            timeInMillis = nowMs
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val todayStart = dayStartCal.timeInMillis
        val oneDayMs = 86_400_000L

        return when {
            lower == "today" -> Result.success(DateBounds(todayStart, todayStart + oneDayMs, "today"))
            lower == "yesterday" -> Result.success(DateBounds(todayStart - oneDayMs, todayStart, "yesterday"))
            lower in setOf("last week", "last_week", "past week", "this week") ->
                Result.success(DateBounds(nowMs - 7L * oneDayMs, nowMs + 1L, raw))
            lower in setOf("last month", "last_month", "past month", "30d") ->
                Result.success(DateBounds(nowMs - 30L * oneDayMs, nowMs + 1L, raw))
            lower.contains("..") || lower.contains(" to ") -> {
                val parts = if (lower.contains("..")) raw.split("..", limit = 2) else raw.split(Regex("(?i)\\s+to\\s+"), limit = 2)
                if (parts.size != 2) {
                    Result.failure(IllegalArgumentException("Invalid date range '$raw'. Use 'YYYY-MM-DD..YYYY-MM-DD'."))
                } else {
                    val s = parseIsoDayStart(parts[0].trim(), timeZone)
                    val e = parseIsoDayStart(parts[1].trim(), timeZone)
                    if (s == null || e == null || e < s) {
                        Result.failure(IllegalArgumentException("Invalid date range '$raw'. Expected valid YYYY-MM-DD bounds."))
                    } else {
                        Result.success(DateBounds(s, e + oneDayMs, "${parts[0].trim()}..${parts[1].trim()}"))
                    }
                }
            }
            ISO_DAY.matches(raw) -> {
                val start = parseIsoDayStart(raw, timeZone)
                if (start == null) {
                    Result.failure(IllegalArgumentException("Invalid date '$raw'."))
                } else {
                    Result.success(DateBounds(start, start + oneDayMs, raw))
                }
            }
            RELATIVE_DAYS.matches(lower) -> {
                val m = RELATIVE_DAYS.matchEntire(lower)!!
                val n = m.groupValues[1].toLongOrNull()?.coerceIn(1L, 3650L) ?: 7L
                val unit = m.groupValues[2].lowercase(Locale.ROOT)
                val mult = if (unit.startsWith("w")) 7L * oneDayMs else oneDayMs
                Result.success(DateBounds(nowMs - n * mult, nowMs + 1L, raw))
            }
            else -> Result.failure(
                IllegalArgumentException(
                    "Unsupported date_range '$raw'. Use 'today', 'yesterday', 'last_7_days', '7d', 'YYYY-MM-DD', or 'YYYY-MM-DD..YYYY-MM-DD'."
                )
            )
        }
    }

    fun search(
        records: List<TranscriptRecord>,
        query: String,
        dateRange: String? = null,
        limit: Int = 8,
        nowMs: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault()
    ): Result<List<SearchHit>> {
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty()) {
            return Result.failure(IllegalArgumentException("Search query cannot be empty."))
        }
        val queryTokens = tokenize(cleanQuery).distinct()
        if (queryTokens.isEmpty()) {
            return Result.failure(IllegalArgumentException("Query must contain searchable keywords."))
        }
        val boundsResult = parseDateRange(dateRange, nowMs = nowMs, timeZone = timeZone)
        val bounds = boundsResult.getOrElse { return Result.failure(it) }

        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { this.timeZone = timeZone }
        val filtered = records.filter { rec ->
            val ts = resolveTimestampMs(rec, sdf)
            val afterOk = bounds.startMs == null || (ts != null && ts >= bounds.startMs)
            val beforeOk = bounds.endMsExclusive == null || (ts != null && ts < bounds.endMsExclusive)
            afterOk && beforeOk
        }

        val lowerQuery = cleanQuery.lowercase(Locale.ROOT)
        val scored = ArrayList<SearchHit>()
        val dedupe = HashSet<String>()

        for (rec in filtered) {
            val combined = "${rec.userText}\n${rec.assistantText}"
            val docTokens = tokenize(combined)
            if (docTokens.isEmpty()) continue

            val freq = HashMap<String, Int>()
            for (tok in docTokens) {
                freq[tok] = (freq[tok] ?: 0) + 1
            }

            val matched = ArrayList<String>()
            var score = 0.0
            for (qt in queryTokens) {
                val exactCount = freq[qt] ?: 0
                if (exactCount > 0) {
                    matched += qt
                    score += 3.0 + minOf(exactCount - 1, 3) * 0.6
                } else {
                    val partial = docTokens.any { it.contains(qt) || (it.length >= 4 && qt.contains(it)) }
                    if (partial) {
                        matched += qt
                        score += 1.4
                    }
                }
            }
            if (matched.isEmpty()) continue

            // Coverage & exact-phrase bonuses
            score += (matched.size.toDouble() / queryTokens.size.toDouble()) * 4.0
            if (combined.lowercase(Locale.ROOT).contains(lowerQuery)) {
                score += 4.5
            }
            // Small recency tie-breaker (0.0 .. 0.5)
            val ageDays = ((nowMs - rec.timestampMs).coerceAtLeast(0L) / 86_400_000.0).coerceAtMost(365.0)
            score += (1.0 - ageDays / 365.0) * 0.5

            val key = "${rec.dayKey}|${rec.userText.take(60)}|${rec.assistantText.take(60)}"
            if (dedupe.add(key)) {
                val snippet = buildSnippet(rec, matched)
                scored += SearchHit(rec, score, matched, snippet)
            }
        }

        val top = scored.sortedWith(
            compareByDescending<SearchHit> { it.score }
                .thenByDescending { it.record.timestampMs }
        ).take(limit.coerceIn(1, 30))

        return Result.success(top)
    }

    private fun buildSnippet(rec: TranscriptRecord, matchedTerms: List<String>): String {
        val parts = ArrayList<String>()
        if (rec.userText.isNotBlank()) parts += "User: ${rec.userText.take(160)}"
        if (rec.assistantText.isNotBlank()) parts += "ARKITAK: ${rec.assistantText.take(180)}"
        val joined = parts.joinToString(" | ")
        return if (joined.length <= 280) joined else joined.take(277) + "..."
    }

    private fun resolveTimestampMs(rec: TranscriptRecord, sdf: SimpleDateFormat): Long? {
        if (rec.timestampMs > 0L) return rec.timestampMs
        if (rec.dayKey.isBlank()) return null
        return try {
            sdf.parse(rec.dayKey)?.time
        } catch (_: Exception) {
            null
        }
    }

    private fun parseIsoDayStart(day: String, tz: TimeZone): Long? {
        if (!ISO_DAY.matches(day)) return null
        return try {
            val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
                isLenient = false
                timeZone = tz
            }
            sdf.parse(day)?.time
        } catch (_: Exception) {
            null
        }
    }
}
