package com.jarvis.assistant.longmem

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.jarvis.assistant.data.preferences.AppPreferences
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.Calendar
import java.util.TimeZone
import java.util.zip.GZIPOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ConversationSearchEngineTest {

    private val utc = TimeZone.getTimeZone("UTC")
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        File(context.filesDir, "ARKITAK_MEMORY").deleteRecursively()
        AppPreferences(context).clearChatHistory()
    }

    @After
    fun tearDown() {
        File(context.filesDir, "ARKITAK_MEMORY").deleteRecursively()
        AppPreferences(context).clearChatHistory()
    }

    private fun utcMs(y: Int, m: Int, d: Int, h: Int = 12): Long =
        Calendar.getInstance(utc).apply {
            set(y, m - 1, d, h, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

    @Test
    fun ranksExactPhraseAndMultiTermHitsAbovePartialMatches() {
        val now = utcMs(2026, 11, 24, 15)
        val records = listOf(
            ConversationSearchEngine.TranscriptRecord("2026-11-24", now - 3600_000L, "What about lunch?", "Let's get pasta."),
            ConversationSearchEngine.TranscriptRecord("2026-11-24", now - 7200_000L, "Check backup plan", "Database work is next."),
            ConversationSearchEngine.TranscriptRecord("2026-11-24", now - 1800_000L, "Explain backup database migration", "Backup database migration uses Room MIGRATION_1_2.")
        )

        val hits = ConversationSearchEngine.search(records, "backup database migration", nowMs = now, timeZone = utc).getOrThrow()
        assertEquals(2, hits.size)
        assertTrue(hits[0].record.userText.contains("Explain backup database migration"))
        assertTrue(hits[0].score > hits[1].score)
    }

    @Test
    fun filtersByRelativeAndExplicitDateRanges() {
        val now = utcMs(2026, 11, 24, 14)
        val records = listOf(
            ConversationSearchEngine.TranscriptRecord("2026-11-10", utcMs(2026, 11, 10), "server port 8080 config", "Saved old config"),
            ConversationSearchEngine.TranscriptRecord("2026-11-23", utcMs(2026, 11, 23), "server port 9090 config", "Yesterday change"),
            ConversationSearchEngine.TranscriptRecord("2026-11-24", utcMs(2026, 11, 24, 10), "server port 443 tls", "Today change")
        )

        val todayHits = ConversationSearchEngine.search(records, "server", dateRange = "today", nowMs = now, timeZone = utc).getOrThrow()
        assertEquals(1, todayHits.size)
        assertEquals("2026-11-24", todayHits[0].record.dayKey)

        val yesterdayHits = ConversationSearchEngine.search(records, "server", dateRange = "yesterday", nowMs = now, timeZone = utc).getOrThrow()
        assertEquals(1, yesterdayHits.size)
        assertEquals("2026-11-23", yesterdayHits[0].record.dayKey)

        val rangeHits = ConversationSearchEngine.search(records, "server", dateRange = "2026-11-01..2026-11-15", nowMs = now, timeZone = utc).getOrThrow()
        assertEquals(1, rangeHits.size)
        assertEquals("2026-11-10", rangeHits[0].record.dayKey)

        val last7 = ConversationSearchEngine.search(records, "server", dateRange = "last_7_days", nowMs = now, timeZone = utc).getOrThrow()
        assertEquals(2, last7.size)
    }

    @Test
    fun rejectsEmptyQueriesAndInvalidDateRanges() {
        assertTrue(ConversationSearchEngine.search(emptyList(), "").isFailure)
        assertTrue(ConversationSearchEngine.search(emptyList(), "hello", dateRange = "not-a-date").isFailure)
        assertTrue(ConversationSearchEngine.search(emptyList(), "hello", dateRange = "2026-11-24..2026-11-01").isFailure)
    }

    @Test
    fun longMemorySearchAllHistoryMergesJsonlAndGzipArchives() {
        val tsToday = System.currentTimeMillis()
        LongMemory.appendTurn(context, "Deploy kubernetes pod monitor", "Pod monitor check queued.", tsToday)

        val archiveFile = File(LongMemory.archiveDirPublic(context), "2026-10-01.jsonl.gz")
        val oldTs = utcMs(2026, 10, 1, 9)
        GZIPOutputStream(archiveFile.outputStream()).bufferedWriter(Charsets.UTF_8).use { w ->
            w.write("""{"t":$oldTs,"u":"Kubernetes cluster backup check","a":"Snapshot verified."}""" + "\n")
        }

        val hits = LongMemory.searchAllHistory(context, "kubernetes", dateRange = null, limit = 10).getOrThrow()
        assertEquals(2, hits.size)
        assertTrue(hits.any { it.record.source == "longmem_jsonl" })
        assertTrue(hits.any { it.record.source == "longmem_archive" })
    }
}
