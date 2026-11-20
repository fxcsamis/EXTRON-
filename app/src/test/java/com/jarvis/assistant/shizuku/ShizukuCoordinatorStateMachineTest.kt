package com.jarvis.assistant.shizuku

import android.content.Context
import androidx.test.core.app.ApplicationProvider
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
class ShizukuCoordinatorStateMachineTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        ShizukuCoordinator.resetForTest(context)
    }

    @After
    fun tearDown() {
        ShizukuCoordinator.resetForTest(context)
    }

    @Test
    fun allSevenStatesHaveExactLabelsAndPairedIsNeverConnected() {
        assertEquals("Not Connected", ShizukuConnectionState.NOT_CONNECTED.label)
        assertEquals("Pairing", ShizukuConnectionState.PAIRING.label)
        assertEquals("Paired", ShizukuConnectionState.PAIRED.label)
        assertEquals("Starting Server", ShizukuConnectionState.STARTING_SERVER.label)
        assertEquals("Connected", ShizukuConnectionState.CONNECTED.label)
        assertEquals("Connection Lost", ShizukuConnectionState.CONNECTION_LOST.label)
        assertEquals("Error", ShizukuConnectionState.ERROR.label)

        ShizukuCoordinator.transitionForTest(
            ShizukuConnectionState.PAIRED,
            "Paired only"
        )
        val snap = ShizukuCoordinator.snapshot.value
        assertEquals(ShizukuConnectionState.PAIRED, snap.state)
        assertFalse(snap.state.isConnected())
        assertTrue(snap.state.isPairedOrHigher())
        assertFalse(snap.binderAlive)
    }

    @Test
    fun pairDevice_rejectsInvalidPortAndInvalidPairingCodeWithErrorState() = runBlocking {
        val badPort = ShizukuCoordinator.pairDevice(context, "127.0.0.1", 0, "123456")
        assertFalse(badPort.success)
        assertEquals(ShizukuConnectionState.ERROR, badPort.state)
        assertEquals(ShizukuConnectionState.ERROR, ShizukuCoordinator.snapshot.value.state)

        val badCode = ShizukuCoordinator.pairDevice(context, "127.0.0.1", 37123, "123")
        assertFalse(badCode.success)
        assertEquals(ShizukuConnectionState.ERROR, badCode.state)
        assertTrue(badCode.message.contains("6-digit", ignoreCase = true))
    }

    @Test
    fun connectionLostAndDiagnosticsReportReflectStateAccurately() {
        ShizukuCoordinator.transitionForTest(
            ShizukuConnectionState.CONNECTION_LOST,
            "Binder died",
            error = "Binder died"
        )
        val report = ShizukuCoordinator.buildDiagnosticsReport(context)
        assertTrue(report.contains("Connection State: Connection Lost"))
        assertTrue(report.contains("Binder Alive: false"))
    }
}
