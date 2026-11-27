package com.jarvis.assistant.gaming

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.jarvis.assistant.gaming.data.GamingDatabase
import com.jarvis.assistant.gaming.data.GamingSessionEntity
import com.jarvis.assistant.gaming.freeze.AppFreezeManager
import com.jarvis.assistant.gaming.freeze.FreezePolicy
import com.jarvis.assistant.gaming.metrics.SessionLogger
import com.jarvis.assistant.gaming.privilege.PrivilegeBridge
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class GamingIntegrationInstrumentedTest {

    private lateinit var context: Context
    private lateinit var db: GamingDatabase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, GamingDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun privilegeBridgeAndToolsReportHonestStatusWithoutCrashing() = runBlocking {
        val caps = PrivilegeBridge.getInstance(context).refreshState()
        assertEquals(PrivilegeBridge.getInstance(context).currentMode.value, caps.mode)

        val monitorStatus = GamingTools.handle(
            GamingTools.TOOL_MONITOR,
            context,
            JSONObject().put("action", "status")
        )
        assertTrue(monitorStatus.getBoolean("success"))
        assertTrue(monitorStatus.has("telemetry"))

        val overlayStatus = GamingTools.handle(
            GamingTools.TOOL_OVERLAY,
            context,
            JSONObject().put("action", "set_layout").put("layout", "expanded")
        )
        assertTrue(overlayStatus.getBoolean("success"))
        assertEquals("expanded", overlayStatus.getString("layout"))

        val coolingStatus = GamingTools.handle(
            GamingTools.TOOL_SMART_COOLING,
            context,
            JSONObject().put("action", "status")
        )
        assertTrue(coolingStatus.getBoolean("success"))
        assertTrue(coolingStatus.has("batteryTempC"))
    }

    @Test
    fun freezeManagerNeverFreezesArkitakSelfPackageOnRealAndroid() = runBlocking {
        val manager = AppFreezeManager.getInstance(context)
        val report = manager.freezePackages(
            candidates = listOf(context.packageName, "com.arkitak.assistant"),
            includePhoneOverride = true
        )
        assertTrue(report.frozenNow.isEmpty())
        assertEquals(FreezePolicy.ProtectionReason.SELF_ARKITAK, report.protectedSkipped[context.packageName])
        assertFalse(report.frozenNow.contains(context.packageName))
    }

    @Test
    fun sessionLoggerExportsCsvAndJsonFilesUnderFilesDir() = runBlocking {
        val singletonDb = GamingDatabase.getInstance(context)
        singletonDb.gamingSessionDao().upsert(
            GamingSessionEntity(
                sessionId = "inst_sess_1",
                gamePackage = "com.tencent.ig",
                gameName = "BGMI",
                modeKey = "gaming",
                startTimeMs = 10_000L,
                endTimeMs = 70_000L,
                avgFps = 90f,
                minFps = 84,
                maxFps = 92,
                fpsStabilityPct = 96.5f,
                avgFrameTimeMs = 11.1f,
                avgCpuPct = 48.0f,
                peakRamUsedGb = 5.5f,
                totalRamGb = 8.0f,
                avgTempC = 38.2f,
                peakTempC = 40.1f,
                thermalWarningsCount = 0,
                batteryStartPct = 90,
                batteryEndPct = 87,
                totalRxKb = 500L,
                totalTxKb = 150L,
                avgPingMs = 28,
                operationsSummaryJson = "[]",
                freezeEventsJson = "[]",
                samplesJson = "[]"
            )
        )

        val logger = SessionLogger.getInstance(context)
        val csv = logger.exportSessionsCsv()
        val json = logger.exportSessionsJson()
        try {
            assertTrue(csv.exists())
            assertTrue(csv.readText().contains("inst_sess_1"))
            assertTrue(csv.readText().contains("MaheshSharan"))

            assertTrue(json.exists())
            val parsed = JSONObject(json.readText())
            assertEquals("ARKITAK", parsed.getString("app"))
            assertTrue(parsed.getJSONArray("sessions").length() >= 1)
        } finally {
            csv.delete()
            json.delete()
        }
    }
}
