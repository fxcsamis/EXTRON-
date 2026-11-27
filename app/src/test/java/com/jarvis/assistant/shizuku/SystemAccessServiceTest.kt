package com.jarvis.assistant.shizuku

import android.content.Context
import androidx.test.core.app.ApplicationProvider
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
class SystemAccessServiceTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    @Test
    fun auditCapabilitiesCoversAll16CategoriesAndReflectsDisconnectedUidCorrectly() {
        val disconnected = SystemAccessService(
            isBinderReady = { false },
            serverUidProvider = { -1 },
            shellRunner = { _, _ -> throw AssertionError("Should not execute shell when disconnected") }
        )
        val capsDisconnected = disconnected.auditCapabilities(context)
        assertEquals(19, capsDisconnected.size)
        assertTrue(capsDisconnected.all { it.availability == CapabilityAvailability.UNAVAILABLE_DISCONNECTED })

        val refused = disconnected.runShell("pm list packages")
        assertFalse(refused.success)
        assertTrue(refused.message.contains("not connected", ignoreCase = true))
    }

    @Test
    fun shellUidVsRootUidDifferentiatesRootOnlyCapabilitiesAndGuardsRiskyActions() {
        val commandsRan = mutableListOf<String>()
        val adbShell = SystemAccessService(
            isBinderReady = { true },
            serverUidProvider = { 2000 },
            shellRunner = { cmd, _ ->
                commandsRan.add(cmd)
                ShizukuManager.Result(true, 0, "ok")
            }
        )
        assertFalse(adbShell.isRoot())
        val adbCaps = adbShell.auditCapabilities(context)
        assertEquals(CapabilityAvailability.ROOT_ONLY, adbCaps.first { it.id == "root_fs" }.availability)
        assertEquals(CapabilityAvailability.AVAILABLE, adbCaps.first { it.id == "shell" }.availability)

        val rootService = SystemAccessService(
            isBinderReady = { true },
            serverUidProvider = { 0 },
            shellRunner = { _, _ -> ShizukuManager.Result(true, 0, "ok") }
        )
        assertTrue(rootService.isRoot())
        assertEquals(
            CapabilityAvailability.AVAILABLE,
            rootService.auditCapabilities(context).first { it.id == "root_fs" }.availability
        )

        val denied = adbShell.runShell("rm -rf /sdcard/Download")
        assertFalse(denied.success)
        assertTrue(commandsRan.isEmpty())

        val needConfirm = adbShell.clearAppData("com.example.demo", context.packageName, confirmed = false)
        assertFalse(needConfirm.success)
        assertTrue(needConfirm.requiresConfirmation)
        assertTrue(commandsRan.isEmpty())

        val selfClear = adbShell.clearAppData(context.packageName, context.packageName, confirmed = true)
        assertFalse(selfClear.success)
        assertTrue(commandsRan.isEmpty())
    }
}
