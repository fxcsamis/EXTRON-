package com.jarvis.assistant.automation.accessibility

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LockStateTaskPolicyTest {

    private lateinit var ctx: Application

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        LockStateTaskPolicy.resetForTest()
    }

    @After
    fun tearDown() {
        LockStateTaskPolicy.resetForTest()
    }

    @Test
    fun lockSafeToolsRunWithoutUnlocking_whileCallAndUiToolsRequireUnlockWhenLocked() = runBlocking {
        val unlockCalls = AtomicInteger(0)
        LockStateTaskPolicy.lockedChecker = { true }
        LockStateTaskPolicy.unlockExecutor = {
            unlockCalls.incrementAndGet()
            UnlockEngine.Result(true, "Unlocked with PIN")
        }

        val lockSafeTools = listOf(
            "lock_screen",
            "send_file_to_telegram",
            "panic_mode",
            "send_sms",
            "device_status",
            "set_alarm",
            "set_timer",
            "file_manager"
        )
        for (tool in lockSafeTools) {
            assertFalse("Tool '$tool' must NOT require unlocked screen", LockStateTaskPolicy.requiresUnlockedPhone(tool))
            assertTrue("Tool '$tool' should be lock-safe", LockStateTaskPolicy.canRunWhileLocked(tool))
            assertNull(
                "Lock-safe tool '$tool' must NOT trigger unlockExecutor when locked",
                LockStateTaskPolicy.ensureUnlockedForToolIfNeeded(ctx, tool)
            )
        }
        assertEquals(0, unlockCalls.get())

        val unlockRequiredTools = listOf(
            "call_contact",
            "whatsapp_call",
            "open_app",
            "open_website",
            "search_in_chrome",
            "click_ui_element"
        )
        for (tool in unlockRequiredTools) {
            assertTrue("Tool '$tool' MUST require unlocked screen", LockStateTaskPolicy.requiresUnlockedPhone(tool))
            val res = LockStateTaskPolicy.ensureUnlockedForToolIfNeeded(ctx, tool)
            assertNotNull("Tool '$tool' must trigger unlock when locked", res)
            assertTrue(res!!.ok)
        }
        assertEquals(unlockRequiredTools.size, unlockCalls.get())
    }

    @Test
    fun unlockRequiredToolsSkipUnlockExecutorWhenPhoneIsAlreadyUnlocked() = runBlocking {
        val unlockCalls = AtomicInteger(0)
        LockStateTaskPolicy.lockedChecker = { false }
        LockStateTaskPolicy.unlockExecutor = {
            unlockCalls.incrementAndGet()
            UnlockEngine.Result(true, "Unlocked")
        }

        assertNull(LockStateTaskPolicy.ensureUnlockedForToolIfNeeded(ctx, "call_contact"))
        assertNull(LockStateTaskPolicy.ensureUnlockedForToolIfNeeded(ctx, "open_app"))
        assertEquals(0, unlockCalls.get())
    }
}
