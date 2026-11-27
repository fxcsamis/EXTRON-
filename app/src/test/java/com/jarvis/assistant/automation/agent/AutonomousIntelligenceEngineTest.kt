package com.jarvis.assistant.automation.agent

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.jarvis.assistant.automation.accessibility.LockStateTaskPolicy
import com.jarvis.assistant.automation.tools.ArkitakToolCatalog
import com.jarvis.assistant.lifemonitor.LifeMonitorDatabase
import com.jarvis.assistant.lifemonitor.LifeMonitorPreferences
import com.jarvis.assistant.longmem.LongMemory
import kotlinx.coroutines.runBlocking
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AutonomousIntelligenceEngineTest {

    private lateinit var context: Context

    @Before
    fun setUp() = runBlocking {
        context = ApplicationProvider.getApplicationContext()
        LifeMonitorPreferences.clearAllPreferences(context)
        LifeMonitorDatabase.wipeAllLocalData(context)
        AutonomousIntelligenceEngine.setEnabled(context, true)
    }

    @After
    fun tearDown() = runBlocking {
        AutonomousIntelligenceEngine.setEnabled(context, true)
        LifeMonitorDatabase.wipeAllLocalData(context)
        LifeMonitorPreferences.clearAllPreferences(context)
    }

    @Test
    fun autonomousCycleRunsClosedLoopWithoutLiveWebSocketAndAuditsCycle() = runBlocking {
        val result = AutonomousIntelligenceEngine.handleToolCommand(
            context,
            JSONObject().put("action", "run_cycle")
        )
        assertTrue(result.optBoolean("success", false))
        assertTrue(result.has("distinctDaysObserved"))
        assertTrue(result.has("strikeLevel"))
        assertTrue(result.has("thermalLevel"))

        val events = LifeMonitorDatabase.getInstance(context).disciplineEventDao().getRecent(10)
        assertTrue("Expected AUTO_INTEL_CYCLE logged in Room", events.any { it.eventType == "AUTO_INTEL_CYCLE" })

        val status = AutonomousIntelligenceEngine.handleToolCommand(context, JSONObject().put("action", "status"))
        assertTrue(status.optBoolean("success", false))
        assertTrue(status.optInt("historyCount", 0) >= 1)

        val disabled = AutonomousIntelligenceEngine.handleToolCommand(context, JSONObject().put("action", "disable"))
        assertFalse(disabled.optBoolean("enabled", true))
        val skipped = AutonomousIntelligenceEngine.runAutonomousCycle(context)
        assertTrue(skipped.optBoolean("skipped", false))
    }

    @Test
    fun autonomousIntelligenceRegisteredInCatalogMemoryAndLockPolicy() {
        assertTrue(ArkitakToolCatalog.allDeclarations().any { it.optString("name") == "autonomous_intelligence" })
        assertEquals("autonomous_core", ArkitakToolCatalog.inferCategory("autonomous_intelligence", ""))
        assertTrue("autonomous_intelligence" in LongMemory.AUDITED_TOOLS)
        assertTrue(LockStateTaskPolicy.canRunWhileLocked("autonomous_intelligence"))
    }
}
