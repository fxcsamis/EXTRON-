package com.jarvis.assistant.data.memory

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.jarvis.assistant.data.preferences.AppPreferences
import com.jarvis.assistant.data.repository.ChatRepository
import com.jarvis.assistant.longmem.Cat
import com.jarvis.assistant.longmem.LongMemory
import com.jarvis.assistant.longmem.LongMemoryTools
import com.jarvis.assistant.longmem.Mem
import com.jarvis.assistant.ui.camera.AttachedImageStore
import com.jarvis.assistant.ui.camera.VisionAnalyzeArgs
import com.jarvis.assistant.ui.camera.VisionAnalyzeTool
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class MemoryAndVisionInstrumentedTest {

    private lateinit var context: Context
    private lateinit var db: MemoryDatabase
    private lateinit var repo: MemoryRepository

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, MemoryDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = MemoryRepository(db.memoryDao())
        File(context.filesDir, "ARKITAK_MEMORY").deleteRecursively()
        LongMemory.deleteAll(context)
        AttachedImageStore.clear(context)
    }

    @After
    fun tearDown() {
        db.close()
        File(context.filesDir, "ARKITAK_MEMORY").deleteRecursively()
        AttachedImageStore.clear(context)
    }

    @Test
    fun memorySecurityScanBlocksSecretsAndPersistsSafeEntriesAndConversationSearchEndToEnd() = runBlocking {
        val prefs = AppPreferences(context)
        val chatRepo = ChatRepository(prefs)
        val manager = MemoryManager(repo, prefs, chatRepo, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))

        // Attempt to store secret credentials via Room, MemoryManager, and LongMemory
        assertEquals(-1L, repo.saveMemory("Card 4532-0151-1283-0366", MemoryEntity.CATEGORY_PERSONAL))
        assertEquals(-1L, repo.saveMemory("AIzaSyDummyKeyValueForUnitTest1234567890", MemoryEntity.CATEGORY_NOTES))
        val mgrReply = manager.rememberFact("remember my wifi password is topSecretPass99")
        assertTrue(mgrReply.contains("Security notice", ignoreCase = true))

        val refusedLongMem = LongMemory.add(
            context,
            Mem(cat = Cat.IDENTITY.key, text = "My SSN is 123-45-6789")
        )
        assertTrue(refusedLongMem is LongMemory.AddResult.Refused)

        // Safe memory persists and reads back cleanly from Room
        val safeReply = manager.rememberFact("remember that I drink green tea at 4 PM")
        assertTrue(safeReply.contains("saved", ignoreCase = true))
        val stored = repo.getAllMemories()
        assertEquals(1, stored.size)
        assertTrue(stored.first().rawText.contains("green tea"))

        // Safe & secret-mixed conversation turn redacts the secret on disk and stays searchable via tool
        LongMemory.appendTurn(
            context,
            "Architecture review for ARKITAK release with token ghp_1234567890abcdefghij1234567890abcdef",
            "Recorded architecture review milestone."
        )
        val searchRes = LongMemoryTools.handle(
            "search_past_conversations",
            context,
            JSONObject().put("query", "architecture review")
        )
        assertTrue(searchRes.optBoolean("success"))
        assertTrue(searchRes.optBoolean("found"))
        val snippet = searchRes.getJSONArray("matches").getJSONObject(0).getString("user_said")
        assertTrue(snippet.contains("Architecture review"))
        assertFalse(snippet.contains("ghp_"))
    }

    @Test
    fun visionAnalyzeToolDecodesBundledTestImageAndWiresAttachedStore() = runBlocking {
        val testContext = InstrumentationRegistry.getInstrumentation().context
        val prepared = testContext.assets.open("test_sample.png").use { stream ->
            VisionAnalyzeTool.prepareImageJpeg(stream, sourceLabel = "attached")
        }
        assertNotNull(prepared)
        assertEquals(32, prepared!!.width)
        assertEquals(32, prepared.height)
        assertTrue(prepared.jpegBytes.size > 16)
        // Verify valid JPEG SOI + marker (FF D8 FF) produced by real Android BitmapFactory + compress
        assertEquals(0xFF.toByte(), prepared.jpegBytes[0])
        assertEquals(0xD8.toByte(), prepared.jpegBytes[1])
        assertEquals(0xFF.toByte(), prepared.jpegBytes[2])

        val rawPngBytes = testContext.assets.open("test_sample.png").use { it.readBytes() }
        val stored = AttachedImageStore.setAttachedBytes(context, rawPngBytes)
        assertNotNull(stored)
        val loaded = AttachedImageStore.getLatest(context)
        assertNotNull(loaded)
        assertEquals(32, loaded!!.width)

        val parsed = VisionAnalyzeArgs.parseAndValidate("Inspect this asset", "attached").getOrThrow()
        assertEquals(VisionAnalyzeArgs.Source.ATTACHED, parsed.source)

        // Exercise analyze_image pipeline with attached image on real emulator context (no live Gemini key in CI)
        val oldKey = AppPreferences(context).apiKey
        try {
            AppPreferences(context).apiKey = ""
            val res = VisionAnalyzeTool.analyze(
                context,
                JSONObject().put("prompt", "What color is this square?").put("source", "attached")
            )
            assertFalse(res.optBoolean("success"))
            assertTrue(res.optString("message").contains("API key", ignoreCase = true))
        } finally {
            AppPreferences(context).apiKey = oldKey
        }
    }
}
