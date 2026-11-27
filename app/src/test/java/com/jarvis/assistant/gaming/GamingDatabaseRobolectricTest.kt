package com.jarvis.assistant.gaming

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.jarvis.assistant.automation.accessibility.LockStateTaskPolicy
import com.jarvis.assistant.automation.agent.SubTaskPlanParser
import com.jarvis.assistant.automation.tools.ArkitakToolCatalog
import com.jarvis.assistant.background.JarvisConversationService
import com.jarvis.assistant.gaming.catalog.BaselineStore
import com.jarvis.assistant.gaming.data.ActivityLogEntity
import com.jarvis.assistant.gaming.data.FrozenAppStateEntity
import com.jarvis.assistant.gaming.data.GameProfileEntity
import com.jarvis.assistant.gaming.data.GamingDatabase
import com.jarvis.assistant.gaming.data.GamingPreferencesStore
import com.jarvis.assistant.gaming.data.GamingRunMode
import com.jarvis.assistant.gaming.data.GamingSessionEntity
import com.jarvis.assistant.gaming.data.MetricModuleId
import com.jarvis.assistant.gaming.data.OverlayLayoutMode
import com.jarvis.assistant.gaming.data.OverlayPresentationMode
import com.jarvis.assistant.gaming.data.ThermalEventEntity
import com.jarvis.assistant.longmem.LongMemory
import com.jarvis.assistant.offline.OfflineCommands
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GamingDatabaseRobolectricTest {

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
    fun gamingDatabaseCrudAndRestoreLifecycleWorks() = runBlocking {
        val profileDao = db.gameProfileDao()
        val sessionDao = db.gamingSessionDao()
        val logDao = db.activityLogDao()
        val thermalDao = db.thermalEventDao()
        val frozenDao = db.frozenAppStateDao()

        profileDao.upsert(
            GameProfileEntity(
                packageName = "com.tencent.ig",
                displayName = "BGMI",
                targetRefreshRateHz = 120,
                frozenPackagesCsv = "com.facebook.katana,com.instagram.android"
            )
        )
        val loadedProfile = profileDao.getByPackage("com.tencent.ig")
        assertNotNull(loadedProfile)
        assertEquals(120, loadedProfile!!.targetRefreshRateHz)
        assertEquals(listOf("com.facebook.katana", "com.instagram.android"), loadedProfile.freezePackageList())

        sessionDao.upsert(
            GamingSessionEntity(
                sessionId = "sess_1",
                gamePackage = "com.tencent.ig",
                gameName = "BGMI",
                modeKey = "gaming",
                startTimeMs = 1000L,
                endTimeMs = 61000L,
                avgFps = 88.5f,
                minFps = 75,
                maxFps = 91,
                fpsStabilityPct = 94.2f,
                avgFrameTimeMs = 11.3f,
                avgCpuPct = 52.0f,
                peakRamUsedGb = 6.2f,
                totalRamGb = 8.0f,
                avgTempC = 39.0f,
                peakTempC = 41.5f,
                thermalWarningsCount = 0,
                batteryStartPct = 85,
                batteryEndPct = 81,
                totalRxKb = 1200L,
                totalTxKb = 400L,
                avgPingMs = 34,
                operationsSummaryJson = "[\"Refresh rate 120Hz\"]",
                freezeEventsJson = "[]",
                samplesJson = "[]"
            )
        )
        assertEquals(1, sessionDao.getAll().size)

        logDao.insert(
            ActivityLogEntity(
                category = "GAMING",
                title = "Gaming Mode On",
                detail = "Switched to 120Hz",
                success = true,
                privilegeMode = "shizuku"
            )
        )
        assertEquals("GAMING", logDao.getRecent(10).first().category)

        thermalDao.insert(
            ThermalEventEntity(
                level = "HIGH",
                cpuTempC = 76.0f,
                gpuTempC = 64.0f,
                batteryTempC = 42.5f,
                skinTempC = 43.0f,
                thermalStatusCode = 3,
                throttlingDetected = true,
                actionTaken = "Stepped down Gaming Mode",
                activePackage = "com.tencent.ig"
            )
        )
        assertTrue(thermalDao.getRecent(10).first().throttlingDetected)

        frozenDao.upsertAll(
            listOf(
                FrozenAppStateEntity("com.facebook.katana", "Facebook", 100L, "FROZEN", "Gaming", "shizuku"),
                FrozenAppStateEntity("com.instagram.android", "Instagram", 100L, "FROZEN", "Gaming", "shizuku")
            )
        )
        assertEquals(2, frozenDao.getCurrentlyFrozen().size)
        frozenDao.markAllRestored()
        assertEquals(0, frozenDao.getCurrentlyFrozen().size)
    }

    @Test
    fun baselineStoreAndPreferencesPersistCleanly() {
        val baselines = BaselineStore(context)
        baselines.clearAll()
        baselines.saveBaseline("global.window_animation_scale", "1.0")
        baselines.saveBaseline("system.touch_response_speed", null)

        // First baseline wins so multi-apply never overwrites original value
        baselines.saveBaseline("global.window_animation_scale", "0.0")
        assertEquals(true to "1.0", baselines.getBaseline("global.window_animation_scale"))
        assertEquals(true to null, baselines.getBaseline("system.touch_response_speed"))
        baselines.removeBaseline("global.window_animation_scale")
        assertEquals(false to null, baselines.getBaseline("global.window_animation_scale"))

        val prefs = GamingPreferencesStore(context)
        prefs.setActiveRunMode(GamingRunMode.GAMING, "com.tencent.ig")
        prefs.updateOverlayConfig {
            it.copy(
                enabled = true,
                layoutMode = OverlayLayoutMode.EXPANDED,
                presentationMode = OverlayPresentationMode.BUBBLE,
                targetedModules = setOf(MetricModuleId.FPS, MetricModuleId.TEMPERATURE),
                opacity = 0.72f
            )
        }
        assertEquals(GamingRunMode.GAMING, prefs.activeRunMode.value)
        assertEquals(OverlayLayoutMode.EXPANDED, prefs.overlayConfig.value.layoutMode)
        assertEquals(OverlayPresentationMode.BUBBLE, prefs.overlayConfig.value.presentationMode)
        assertEquals(setOf(MetricModuleId.FPS, MetricModuleId.TEMPERATURE), prefs.overlayConfig.value.targetedModules)

        prefs.resetOverlayToDefault()
        // resetOverlayToDefault intentionally preserves active enabled state so running overlays keep monitoring
        assertTrue(prefs.overlayConfig.value.enabled)
        assertEquals(OverlayLayoutMode.COMPACT, prefs.overlayConfig.value.layoutMode)
        assertEquals(OverlayPresentationMode.SIMPLE, prefs.overlayConfig.value.presentationMode)
        assertNull(prefs.overlayConfig.value.targetedModules.firstOrNull())

        prefs.setMonitorEnabled(false)
        assertFalse(prefs.overlayConfig.value.enabled)
    }

    @Test
    fun gamingToolsAreRegisteredInCatalogSecurityAndOfflineRouting() {
        val catalogNames = ArkitakToolCatalog.allDeclarations().map { it.getString("name") }.toSet()
        for (toolName in GamingTools.TOOL_NAMES) {
            assertTrue("Missing from ArkitakToolCatalog: $toolName", toolName in catalogNames)
        }

        // Strict owner & plan safety gates
        assertTrue(GamingTools.TOOL_FREEZE in JarvisConversationService.STRICT_OWNER_TOOLS)
        assertTrue(GamingTools.TOOL_COMMAND_CENTER in JarvisConversationService.STRICT_OWNER_TOOLS)
        assertTrue(GamingTools.TOOL_FREEZE in SubTaskPlanParser.DEFAULT_SENSITIVE_TOOLS)
        assertTrue(GamingTools.TOOL_COMMAND_CENTER in SubTaskPlanParser.DEFAULT_SENSITIVE_TOOLS)
        assertTrue(GamingTools.TOOL_MODE in LongMemory.AUDITED_TOOLS)
        assertTrue(GamingTools.TOOL_MONITOR in LockStateTaskPolicy.LOCK_SAFE_TOOLS)
        assertTrue(GamingTools.TOOL_MODE in LockStateTaskPolicy.UNLOCK_REQUIRED_TOOLS)

        // Offline voice/SMS shortcuts
        val fpsMsg = OfflineCommands.handle(context, "fps monitoring", viaSms = true)
        assertNotNull(fpsMsg)
        assertEquals(
            setOf(MetricModuleId.FPS),
            GamingPreferencesStore.getInstance(context).overlayConfig.value.targetedModules
        )

        val stopMsg = OfflineCommands.handle(context, "monitor off", viaSms = true)
        assertNotNull(stopMsg)
        assertFalse(GamingPreferencesStore.getInstance(context).overlayConfig.value.enabled)

        val unlockMsg = OfflineCommands.handle(context, "unlock game", viaSms = true)
        assertNotNull(unlockMsg)
        assertFalse(GamingPreferencesStore.getInstance(context).gestureLockActive.value)
    }
}
