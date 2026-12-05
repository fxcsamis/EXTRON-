package com.jarvis.assistant.offline

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.jarvis.assistant.automation.accessibility.LockStateTaskPolicy
import com.jarvis.assistant.automation.tools.ArkitakToolDispatcher
import com.jarvis.assistant.automation.tools.CoreToolDeclarations
import com.jarvis.assistant.background.JarvisConversationService
import com.jarvis.assistant.background.KeepAlive
import com.jarvis.assistant.longmem.LongMemory
import com.jarvis.assistant.remote.TelegramAgent
import com.jarvis.assistant.remote.TelegramBridge
import com.jarvis.assistant.remote.TelegramRemote
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SleepAndOfflineModeRobolectricTest {

    private lateinit var ctx: Application

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        TelegramBridge.resetTestHooks()
        SleepMode.endSilent(ctx)
        OfflineMode.endSilent(ctx)
        KeepAlive.setUserStopped(ctx, false)
        JarvisConversationService.silentTaskRestOverrideForTest = null
        TelegramRemote.save(ctx, "123456:TEST_TOKEN_000", "99887766", enabled = true)
    }

    @After
    fun tearDown() {
        TelegramBridge.resetTestHooks()
        SleepMode.endSilent(ctx)
        OfflineMode.endSilent(ctx)
        JarvisConversationService.silentTaskRestOverrideForTest = null
        TelegramRemote.save(ctx, "", "", enabled = false)
    }

    @Test
    fun sleepAndOfflineModesAreMutuallyExclusive() {
        OfflineMode.start(ctx, 10 * 60_000L)
        assertTrue(OfflineMode.isOffline(ctx))
        assertFalse(SleepMode.isSleeping(ctx))

        // Entering Sleep Mode clears Offline Mode cleanly.
        SleepMode.markSleepState(ctx, 0L)
        assertTrue(SleepMode.isSleeping(ctx))
        assertTrue(SleepMode.isSleepingFlow.value)
        assertFalse(OfflineMode.isOffline(ctx))
        assertFalse(KeepAlive.isSnoozed(ctx))

        // Entering Offline Mode clears Sleep Mode cleanly.
        OfflineMode.start(ctx, 5 * 60_000L)
        assertTrue(OfflineMode.isOffline(ctx))
        assertFalse(SleepMode.isSleeping(ctx))
        assertFalse(SleepMode.isSleepingFlow.value)
    }

    @Test
    fun sleepModeTimedAndBootResumeBehaveCorrectly() {
        SleepMode.markSleepState(ctx, 0L)
        assertEquals(0L, SleepMode.until(ctx))
        SleepMode.resumeAfterBoot(ctx)
        assertTrue(SleepMode.isSleeping(ctx))

        // Expired sleep timer is cleared on check / boot restore.
        ctx.getSharedPreferences("arkitak_sleep", Context.MODE_PRIVATE).edit()
            .putBoolean("sleep_active", true)
            .putLong("sleep_until", System.currentTimeMillis() - 5_000L)
            .apply()
        SleepMode.resumeAfterBoot(ctx)
        assertFalse(SleepMode.isSleeping(ctx))
    }

    @Test
    fun offlineCommandsHandleSleepCommandsAndStatus() {
        val enterMsg = OfflineCommands.handle(ctx, "sleep 30 min")!!
        assertTrue(enterMsg.contains("Sleep mode চালু"))
        assertTrue(SleepMode.isSleeping(ctx))

        val statusSleep = OfflineCommands.handle(ctx, "sleep status")!!
        assertTrue(statusSleep.contains("Sleep mode চালু"))

        val fullStatus = OfflineCommands.handle(ctx, "status")!!
        assertTrue(fullStatus.contains("Sleep mode: চালু"))
        assertTrue(fullStatus.contains("Offline mode: বন্ধ"))

        val exitMsg = OfflineCommands.handle(ctx, "sleep off")!!
        assertTrue(exitMsg.contains("Sleep mode শেষ"))
        assertFalse(SleepMode.isSleeping(ctx))
    }

    @Test
    fun telegramAgentSupportsSleepCommandsWithoutSwallowingNaturalChat() = runBlocking {
        assertTrue(TelegramAgent.isInstant("sleep"))
        assertTrue(TelegramAgent.isInstant("sleep status"))
        assertTrue(TelegramAgent.isInstant("sleep 20 min"))
        assertTrue(TelegramAgent.isInstant("sleep off"))
        assertFalse(TelegramAgent.isInstant("sleep well friend"))

        val onReply = TelegramAgent.handle(ctx, "t", "c", "sleep")!!
        assertTrue(onReply.contains("Sleep Mode is ON"))
        assertTrue(SleepMode.isSleeping(ctx))

        val stReply = TelegramAgent.handle(ctx, "t", "c", "sleep status")!!
        assertTrue(stReply.contains("Sleep Mode is ON"))

        val sysStatus = TelegramAgent.handle(ctx, "t", "c", "status")!!
        assertTrue(sysStatus.contains("Sleep Mode: ON"))

        assertNull(TelegramAgent.handle(ctx, "t", "c", "sleep well friend"))

        val offReply = TelegramAgent.handle(ctx, "t", "c", "sleep off")!!
        assertTrue(offReply.contains("Sleep Mode turned OFF"))
        assertFalse(SleepMode.isSleeping(ctx))
    }

    @Test
    fun telegramBridgePromptsShowSleepModeAndExecuteTasksDirectly() = runBlocking {
        SleepMode.markSleepState(ctx, 0L)
        val prompt = TelegramBridge.buildTelegramChatSystemPrompt(ctx)
        assertTrue(prompt.contains("- Sleep Mode: ON"))
        assertTrue(prompt.contains("- Offline Mode: OFF"))

        val routedTask = AtomicReference<String?>(null)
        TelegramBridge.delegatedTaskRouter = { _, _, _, task ->
            routedTask.set(task)
            "Done immediately in Sleep Mode"
        }

        val reply = TelegramBridge.answer(ctx, "123456:TEST_TOKEN_000", "99887766", "lock phone")
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("lock phone", routedTask.get())
        assertEquals("Done immediately in Sleep Mode", reply)
        assertTrue("Sleep Mode stays ON after Telegram action", SleepMode.isSleeping(ctx))
        assertFalse(reply.contains("Should I come online"))
    }

    @Test
    fun sleepModeToolIsDeclaredLockSafeAuditedAndExecutable() = runBlocking {
        val names = CoreToolDeclarations.leadingDeclarations().map { it.getString("name") }
        assertTrue("sleep_mode must be declared in CoreToolDeclarations", "sleep_mode" in names)
        assertTrue("sleep_mode" in LockStateTaskPolicy.LOCK_SAFE_TOOLS)
        assertTrue("sleep_mode" in LongMemory.AUDITED_TOOLS)

        val onRes = ArkitakToolDispatcher.execute(
            ctx = ctx,
            name = "sleep_mode",
            args = JSONObject().put("action", "on").put("minutes", 15),
            origin = ArkitakToolDispatcher.Origin.REST_CHAT
        )
        assertTrue(onRes.optBoolean("success"))
        assertTrue(onRes.optBoolean("sleeping"))
        assertTrue(SleepMode.isSleeping(ctx))

        val statusRes = ArkitakToolDispatcher.execute(
            ctx = ctx,
            name = "sleep_mode",
            args = JSONObject().put("action", "status"),
            origin = ArkitakToolDispatcher.Origin.REST_CHAT
        )
        assertTrue(statusRes.optBoolean("sleeping"))

        val offRes = ArkitakToolDispatcher.execute(
            ctx = ctx,
            name = "sleep_mode",
            args = JSONObject().put("action", "off"),
            origin = ArkitakToolDispatcher.Origin.REST_CHAT
        )
        assertTrue(offRes.optBoolean("success"))
        assertFalse(offRes.optBoolean("sleeping"))
        assertFalse(SleepMode.isSleeping(ctx))
    }
}
