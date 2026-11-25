package com.jarvis.assistant.data.memory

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
import kotlinx.coroutines.runBlocking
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MemorySecretScannerTest {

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
    }

    @After
    fun tearDown() {
        db.close()
        File(context.filesDir, "ARKITAK_MEMORY").deleteRecursively()
    }

    // ---- Positive secret detection cases ----

    @Test
    fun detectsLuhnValidCreditCardFormattedAndPlain() {
        assertTrue(MemorySecretScanner.looksLikeSecret("My Visa card is 4532-0151-1283-0366"))
        assertTrue(MemorySecretScanner.looksLikeSecret("4532015112830366"))
        assertTrue(MemorySecretScanner.looksLikeSecret("5425 2334 3010 9903"))
    }

    @Test
    fun detectsPasswordPinOtpAndBengaliCredentials() {
        assertTrue(MemorySecretScanner.looksLikeSecret("password=SuperSecret123!"))
        assertTrue(MemorySecretScanner.looksLikeSecret("my wifi password is hunter2"))
        assertTrue(MemorySecretScanner.looksLikeSecret("my atm pin is 4921"))
        assertTrue(MemorySecretScanner.looksLikeSecret("otp: 839201"))
        assertTrue(MemorySecretScanner.looksLikeSecret("আমার পাসওয়ার্ড হলো amarSecret99"))
    }

    @Test
    fun detectsApiKeysJwtAndPemBlocks() {
        assertTrue(MemorySecretScanner.looksLikeSecret("sk-proj-abc123def456ghi789jkl012mno345"))
        assertTrue(MemorySecretScanner.looksLikeSecret("AIzaSyDummyKeyValueForUnitTest1234567890"))
        assertTrue(MemorySecretScanner.looksLikeSecret("ghp_1234567890abcdefghij1234567890abcdef"))
        assertTrue(MemorySecretScanner.looksLikeSecret("AKIAIOSFODNN7EXAMPLE"))
        assertTrue(MemorySecretScanner.looksLikeSecret("xoxb-1234567890-1234567890-AbCdEfGhIjKl"))
        assertTrue(MemorySecretScanner.looksLikeSecret("eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c"))
        assertTrue(MemorySecretScanner.looksLikeSecret("-----BEGIN RSA PRIVATE KEY-----\nMIIEowIBAAKCAQE\n-----END RSA PRIVATE KEY-----"))
    }

    @Test
    fun detectsGovernmentIdPatterns() {
        assertTrue(MemorySecretScanner.looksLikeSecret("My SSN is 123-45-6789"))
        assertTrue(MemorySecretScanner.looksLikeSecret("Aadhaar 2345 6789 0123"))
        assertTrue(MemorySecretScanner.looksLikeSecret("PAN number ABCDE1234F"))
        assertTrue(MemorySecretScanner.looksLikeSecret("Passport number AB1234567"))
        assertTrue(MemorySecretScanner.looksLikeSecret("NID: 1998269123456"))
    }

    // ---- Negative (benign) cases ----

    @Test
    fun allowsBenignPersonalFactsAppNamesAndNonLuhnDigits() {
        assertFalse(MemorySecretScanner.looksLikeSecret("My favorite song is Believer"))
        assertFalse(MemorySecretScanner.looksLikeSecret("I prefer dark espresso at 8 AM"))
        assertFalse(MemorySecretScanner.looksLikeSecret("Installed app: Password Manager"))
        assertFalse(MemorySecretScanner.looksLikeSecret("Order tracking reference 0000000000000000"))
        assertFalse(MemorySecretScanner.looksLikeSecret("Call the passport office center tomorrow"))
        assertFalse(MemorySecretScanner.looksLikeSecret("Meeting scheduled for 2026-11-25 at 10:30"))
        assertFalse(MemorySecretScanner.looksLikeSecret("Not a valid card: 4532-0151-1283-0367"))
    }

    @Test
    fun redactSecretsMasksSensitiveTokensWhilePreservingSentenceContext() {
        val mixed = "Keep my key sk-proj-abc123def456ghi789jkl012mno345 and card 4532-0151-1283-0366 safe for coffee trip"
        val redacted = MemorySecretScanner.redactSecrets(mixed)
        assertFalse(redacted.contains("sk-proj-"))
        assertFalse(redacted.contains("4532-0151-1283-0366"))
        assertTrue(redacted.contains("[REDACTED]"))
        assertTrue(redacted.contains("[REDACTED_CARD]"))
        assertTrue(redacted.contains("coffee trip"))
    }

    // ---- Persistence write-path gating verification ----

    @Test
    fun repositoryLongMemoryAndChatRepositoryBlockOrRedactSecrets() = runBlocking {
        val secretSaveId = repo.saveMemory("api_key=sk-proj-abc123def456ghi789jkl012mno345", MemoryEntity.CATEGORY_NOTES)
        assertEquals(-1L, secretSaveId)

        val secretImportId = repo.importMemory(
            MemoryEntity(category = MemoryEntity.CATEGORY_PERSONAL, key = "card", value = "4532015112830366", rawText = "4532015112830366")
        )
        assertEquals(-1L, secretImportId)

        val benignId = repo.saveMemory("I like black coffee in the morning", MemoryEntity.CATEGORY_PREFERENCES)
        assertTrue(benignId > 0L)
        assertEquals(1, repo.getAllMemories().size)

        val updateBlocked = repo.updateMemory(
            repo.getAllMemories().first().copy(rawText = "SSN 123-45-6789", value = "123-45-6789")
        )
        assertFalse(updateBlocked)

        val lmRefused = LongMemory.add(
            context,
            Mem(cat = Cat.IDENTITY.key, text = "My SSN is 123-45-6789")
        )
        assertTrue(lmRefused is LongMemory.AddResult.Refused)

        val prefs = AppPreferences(context)
        val chatRepo = ChatRepository(prefs)
        val mgr = MemoryManager(repo, prefs, chatRepo, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))
        val reply = mgr.rememberFact("remember my password is mySecretValue99")
        assertTrue(reply.contains("Security notice", ignoreCase = true))
        assertEquals(1, repo.getAllMemories().size)

        LongMemory.appendTurn(
            context,
            "Save card 4532-0151-1283-0366 and token AIzaSyDummyKeyValueForUnitTest1234567890",
            "I cannot store raw cards or API keys."
        )
        val days = LongMemory.historyDays(context)
        assertTrue(days.isNotEmpty())
        val turns = LongMemory.readDay(context, days.first().first)
        assertFalse(turns.first().user.contains("4532-0151-1283-0366"))
        assertFalse(turns.first().user.contains("AIzaSyDummyKeyValueForUnitTest1234567890"))
    }
}
