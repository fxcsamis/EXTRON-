package com.jarvis.assistant.data.memory

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.jarvis.assistant.data.preferences.AppPreferences
import com.jarvis.assistant.data.repository.ChatRepository
import com.jarvis.assistant.longmem.Cat
import com.jarvis.assistant.longmem.LongMemory
import com.jarvis.assistant.longmem.Mem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MemoryCompatibilityAndRecallTest {

    private lateinit var ctx: Context
    private lateinit var tempRoot: File
    private lateinit var db: MemoryDatabase
    private lateinit var repo: MemoryRepository
    private lateinit var prefs: AppPreferences
    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        tempRoot = Files.createTempDirectory("arkitak_mem_test").toFile()
        SdCardMemory.readableDirsOverrideForTesting = null
        SdCardMemory.targetsOverrideForTesting = null

        ctx.getSharedPreferences("arkitak_sd_memory", Context.MODE_PRIVATE).edit().clear().commit()
        ctx.getSharedPreferences("jarvis_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        ctx.getSharedPreferences("arkitak_commander_profile", Context.MODE_PRIVATE).edit().clear().commit()

        File(ctx.filesDir, "ARKITAK_MEMORY").deleteRecursively()

        db = Room.inMemoryDatabaseBuilder(ctx, MemoryDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = MemoryRepository(db.memoryDao())
        prefs = AppPreferences(ctx)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    }

    @After
    fun tearDown() {
        SdCardMemory.readableDirsOverrideForTesting = null
        SdCardMemory.targetsOverrideForTesting = null
        scope.cancel()
        db.close()
        tempRoot.deleteRecursively()
    }

    @Test
    fun sdCardMemory_mergesLegacyFolderAndSchema_evenAfterPriorRestoreDone() = runBlocking {
        val legacyDir = File(tempRoot, "Jarvis-Memory").apply { mkdirs() }
        val newDir = File(tempRoot, "ARKITAK-Memory").apply { mkdirs() }

        // Old version schema inside legacy folder ("text", "createdAt", "favorite_things")
        val legacyPayload = JSONObject().put(
            "items",
            JSONArray().put(
                JSONObject()
                    .put("cat", "favorite_things")
                    .put("text", "User's favorite song is 'Majboor - Acoustic version ( Slowed and reverb )' on YouTube.")
                    .put("createdAt", 1700000000000L)
            ).put(
                JSONObject()
                    .put("category", "Notes")
                    .put("raw_text", "Legacy note stored on SD card before upgrade")
                    .put("updatedAt", 1700000100000L)
            )
        )
        File(legacyDir, "memories.json").writeText(legacyPayload.toString())

        // Newer partial backup inside ARKITAK-Memory
        val newerPayload = JSONObject().put(
            "memories",
            JSONArray().put(
                JSONObject()
                    .put("category", MemoryEntity.CATEGORY_NOTES)
                    .put("key", "recent_note")
                    .put("value", "Recent reminder saved after update")
                    .put("rawText", "Recent reminder saved after update")
                    .put("timestamp", 1760000000000L)
            )
        )
        File(newDir, "memory.json").writeText(newerPayload.toString())

        SdCardMemory.readableDirsOverrideForTesting = { listOf(newDir, legacyDir) }

        // Simulate previous version having already marked restore_done = true
        ctx.getSharedPreferences("arkitak_sd_memory", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("restore_done", true)
            .commit()

        val mergedCount = SdCardMemory.tryRestore(ctx, repo)
        assertTrue("Expected legacy + new memories to merge when new SD signatures are unseen", mergedCount >= 3)

        val all = repo.getAllMemories()
        assertTrue(all.any { it.category == MemoryEntity.CATEGORY_PREFERENCES && it.rawText.contains("Majboor - Acoustic version") })
        assertTrue(all.any { it.rawText.contains("Legacy note stored on SD card before upgrade") })
        assertTrue(all.any { it.rawText.contains("Recent reminder saved after update") })

        // Re-running without changes should be idempotent and add 0 duplicates
        val secondPass = SdCardMemory.tryRestore(ctx, repo)
        assertEquals(0, secondPass)
        assertEquals(3, repo.getAllMemories().size)
    }

    @Test
    fun stateBackupRestore_recoversBlankLocalFavoriteSong_andMergesSongCounts() {
        val sdDir = File(tempRoot, "ARKITAK-Memory").apply { mkdirs() }
        SdCardMemory.readableDirsOverrideForTesting = { listOf(sdDir) }

        // Local prefs already exist with blank favorite_song and lower song count
        val localCounts = JSONObject().put("Other Song", 1).toString()
        ctx.getSharedPreferences("jarvis_prefs", Context.MODE_PRIVATE).edit()
            .putString("key_favorite_song", "")
            .putString("key_song_counts", localCounts)
            .commit()

        val backupCounts = JSONObject()
            .put("Majboor - Acoustic version ( Slowed and reverb )", 7)
            .put("Other Song", 3)
            .toString()

        val backupState = JSONObject()
            .put("app", "ARKITAK")
            .put("version", 2)
            .put(
                "prefs",
                JSONObject().put(
                    "jarvis_prefs",
                    JSONObject()
                        .put("key_favorite_song", JSONArray().put("s").put("Majboor - Acoustic version ( Slowed and reverb )"))
                        .put("key_song_counts", JSONArray().put("s").put(backupCounts))
                )
            )
        File(sdDir, "state.json").writeText(backupState.toString())

        val restored = StateBackup.restore(ctx)
        assertTrue(restored >= 2)
        assertEquals("Majboor - Acoustic version ( Slowed and reverb )", prefs.favoriteSong)
        assertEquals(7, prefs.getSongPlayCounts()["Majboor - Acoustic version ( Slowed and reverb )"])
        assertEquals(3, prefs.getSongPlayCounts()["Other Song"])
    }

    @Test
    fun longMemory_restoreFromBackupNow_mergesLegacyEntriesIntoExistingLocalCategoryFile() {
        // Ensure local LongMemory already has an existing category file
        LongMemory.add(ctx, Mem(id = "local1", cat = Cat.FAVORITE.key, text = "User likes black coffee"))

        val sdBase = File(tempRoot, "Jarvis-Memory").apply { mkdirs() }
        val legacyLmDir = File(sdBase, "longmem").apply { mkdirs() }
        SdCardMemory.readableDirsOverrideForTesting = { listOf(sdBase) }

        val legacyMemJson = JSONObject().put(
            "memories",
            JSONArray().put(
                Mem(
                    id = "legacy1",
                    cat = Cat.FAVORITE.key,
                    text = "Favorite song is Majboor - Acoustic version ( Slowed and reverb )"
                ).toJson()
            )
        )
        File(legacyLmDir, "user_preferences.json").writeText(legacyMemJson.toString())

        val added = LongMemory.restoreFromBackupNow(ctx)
        assertTrue(added >= 1)

        val favs = LongMemory.byCat(ctx, Cat.FAVORITE)
        assertTrue(favs.any { it.text.contains("black coffee") })
        assertTrue(favs.any { it.text.contains("Majboor - Acoustic version") })
    }

    @Test
    fun memoryManager_recoversFavoriteSongFromRoom_andHandlesTypoQueries() = runBlocking {
        // Only stored inside Room memory table (simulating screenshot bug where AppPreferences.favoriteSong is empty)
        repo.saveMemory(
            rawText = "User played and likes the song Majboor - Acoustic version ( Slowed and reverb )",
            category = MemoryEntity.CATEGORY_PREFERENCES,
            key = "song_Majboor",
            value = "Majboor - Acoustic version ( Slowed and reverb )"
        )
        repo.saveMemory(
            rawText = "User's favorite song is 'Majboor - Acoustic version ( Slowed and reverb )' on YouTube.",
            category = MemoryEntity.CATEGORY_PREFERENCES,
            key = "User's favorite song is 'Majboor - Acou",
            value = "User's favorite song is 'Majboor - Acoustic version ( Slowed and reverb )' on YouTube."
        )

        assertTrue(prefs.favoriteSong.isBlank())

        val manager = MemoryManager(repo, prefs, ChatRepository(prefs), scope)
        val resolved = manager.resolveSongQuery("My favroit song")
        assertEquals("Majboor - Acoustic version ( Slowed and reverb )", resolved)
        assertEquals("Majboor - Acoustic version ( Slowed and reverb )", prefs.favoriteSong)

        val contextBlock = manager.getSystemPromptContext()
        assertTrue(contextBlock.contains("User's Known Favorite Song: Majboor - Acoustic version ( Slowed and reverb )"))
        assertFalse(contextBlock.contains("Commander:"))
    }
}
