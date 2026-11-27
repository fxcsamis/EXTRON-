package com.jarvis.assistant.offline

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.jarvis.assistant.chat.ChatLlm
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SmsTwoWayPipelineTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        SmsAiBridge.resetForTest()
        OfflineMode.setOwnerNumber(context, null)
        OfflineMode.setSmsEnabled(context, false)
    }

    @After
    fun tearDown() {
        SmsAiBridge.resetForTest()
        OfflineMode.clearSmsThread(context, "+8801712345678")
        OfflineMode.setOwnerNumber(context, null)
        OfflineMode.setSmsEnabled(context, false)
    }

    @Test
    fun ownerNumberAuthorizationAndSmsConversationThreadPersistCleanly() {
        OfflineMode.setOwnerNumber(context, "+8801712345678")
        OfflineMode.setSmsEnabled(context, true)

        assertTrue(OfflineMode.smsEnabled(context))
        assertTrue(OfflineMode.isAuthorizedDirectOwnerSms(context, "01712345678"))
        assertFalse(OfflineMode.isAuthorizedDirectOwnerSms(context, "+8801999999999"))

        OfflineMode.appendSmsTurn(context, "+8801712345678", "user", "status?")
        OfflineMode.appendSmsTurn(context, "+8801712345678", "model", "All systems nominal.")
        val turns = OfflineMode.recentSmsTurns(context, "+8801712345678")
        assertEquals(2, turns.size)
        assertEquals("user" to "status?", turns[0])
        assertEquals("model" to "All systems nominal.", turns[1])
    }

    @Test
    fun twoWaySmsHandlesOfflineCommandsAndTelemetryEvenWithoutLiveWebSocket() = runBlocking {
        OfflineMode.setOwnerNumber(context, "+8801712345678")
        OfflineMode.setPin(context, "akt705645")
        OfflineMode.setSmsEnabled(context, true)

        val statusReply = SmsAiBridge.processIncomingSms(context, "+8801712345678", "status", pinVerified = false)
        assertTrue("Expected real status summary, got: $statusReply", statusReply.contains("Offline mode:", ignoreCase = true))

        val autoReply = SmsAiBridge.processIncomingSms(context, "+8801712345678", "autonomous status", pinVerified = false)
        assertTrue("Expected autonomous status message, got: $autoReply", autoReply.contains("Enabled=", ignoreCase = true))

        val shizukuReply = SmsAiBridge.processIncomingSms(context, "+8801712345678", "shizuku status", pinVerified = false)
        assertTrue(shizukuReply.isNotBlank())
    }

    @Test
    fun directOwnerDestructiveSmsBlockedUntilPinVerified() = runBlocking {
        OfflineMode.setOwnerNumber(context, "+8801712345678")
        OfflineMode.setPin(context, "akt705645")
        OfflineMode.setSmsEnabled(context, true)

        SmsAiBridge.chatDelegateOverride = { _, _, _ ->
            ChatLlm.TelegramChatOutcome(
                text = null,
                delegatedTask = "uninstall com.instagram.android",
                error = null
            )
        }

        val unpinnedReply = SmsAiBridge.processIncomingSms(
            ctx = context,
            sender = "+8801712345678",
            text = "uninstall instagram",
            pinVerified = false
        )
        assertTrue(
            "Destructive task without ARK PIN must be blocked: $unpinnedReply",
            unpinnedReply.contains("ARK <password>", ignoreCase = true) ||
                unpinnedReply.contains("Confirmation needed", ignoreCase = true)
        )

        // Safe conversational reply succeeds cleanly over direct owner SMS
        SmsAiBridge.chatDelegateOverride = { _, _, turns ->
            assertTrue(turns.any { it.second == "hello arkitak" })
            ChatLlm.TelegramChatOutcome(
                text = "Hello! All systems healthy over SMS.",
                delegatedTask = null,
                error = null
            )
        }
        val chatReply = SmsAiBridge.processIncomingSms(
            ctx = context,
            sender = "+8801712345678",
            text = "hello arkitak",
            pinVerified = false
        )
        assertTrue(chatReply.contains("All systems healthy over SMS."))
    }
}
