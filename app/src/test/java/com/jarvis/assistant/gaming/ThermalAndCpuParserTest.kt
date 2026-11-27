package com.jarvis.assistant.gaming

import com.jarvis.assistant.gaming.catalog.CommandEntry
import com.jarvis.assistant.gaming.catalog.CommandPlanner
import com.jarvis.assistant.gaming.catalog.CommandRenderer
import com.jarvis.assistant.gaming.catalog.CommandRisk
import com.jarvis.assistant.gaming.catalog.CommandToggle
import com.jarvis.assistant.gaming.catalog.GamingCommandCatalog
import com.jarvis.assistant.gaming.catalog.ResolveContext
import com.jarvis.assistant.gaming.data.MetricModuleId
import com.jarvis.assistant.gaming.data.MetricReadStatus
import com.jarvis.assistant.gaming.data.OverlayConfig
import com.jarvis.assistant.gaming.metrics.CpuTopologyParser
import com.jarvis.assistant.gaming.metrics.SessionLogger
import com.jarvis.assistant.gaming.metrics.ThermalServiceParser
import com.jarvis.assistant.gaming.metrics.ThermalStatusLabeler
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ThermalAndCpuParserTest {

    @Test
    fun thermalServiceParserExtractsSensorsAndThrottlingState() {
        val sample = """
            Is HAL Ready: true
            Current temperatures from HAL:
                Temperature{mValue=68.5, mType=0, mName=cpu-package, mStatus=2}
                Temperature{mValue=61.0, mType=1, mName=gpuss-0, mStatus=1}
                Temperature{mValue=39.2, mType=3, mName=skin-therm, mStatus=1}
                Temperature{mValue=37.4, mType=2, mName=battery, mStatus=0}
                Temperature{mValue=54.0, mType=9, mName=npu-0, mStatus=0}
            Current cooling devices from HAL:
                CoolingDevice{mValue=2, mType=0, mName=cpu-cluster0-cooling}
            Thermal Status: 2
        """.trimIndent()

        val result = ThermalServiceParser.parse(sample)
        assertNotNull(result)
        result!!
        assertEquals(68.5f, result.cpuC ?: 0f, 0.01f)
        assertEquals(61.0f, result.gpuC ?: 0f, 0.01f)
        assertEquals(39.2f, result.skinC ?: 0f, 0.01f)
        assertEquals(37.4f, result.batteryC ?: 0f, 0.01f)
        assertEquals(54.0f, result.npuC ?: 0f, 0.01f)
        assertEquals(2, result.thermalStatus)
        assertTrue(result.isCpuThrottling)
        assertTrue(result.hasAnySensor)
        assertEquals(5, result.entryCount)
    }

    @Test
    fun thermalStatusLabelerRejectsErroneousHighStatusWhenSocIsCool() {
        val label = ThermalStatusLabeler.buildLabel(
            status = 4,
            isThrottling = false,
            cpuTempC = 36f,
            skinTempC = 32f,
            batteryTempC = 31f
        )
        assertEquals("OK", label)

        val realHot = ThermalStatusLabeler.buildLabel(
            status = 3,
            isThrottling = true,
            cpuTempC = 79f,
            skinTempC = 44f,
            batteryTempC = 42f
        )
        assertEquals("HOT", realHot)
    }

    @Test
    fun cpuTopologyParserCalculatesClusterMhzAndUsageDeltas() {
        val t1 = """
            P|0|0 1 2 3|1400000|1800000
            P|4|4 5 6|2100000|2400000
            P|7|7|2850000|3000000
            cpu  1000 100 500 8400 0 0 0 0
            cpu0 200 0 100 700 0 0 0 0
            cpu1 200 0 100 700 0 0 0 0
            cpu2 200 0 100 700 0 0 0 0
            cpu3 200 0 100 700 0 0 0 0
            cpu4 100 0 50 850 0 0 0 0
            cpu5 100 0 50 850 0 0 0 0
            cpu6 100 0 50 850 0 0 0 0
            cpu7 300 0 200 500 0 0 0 0
        """.trimIndent()
        val (snap1, times1) = CpuTopologyParser.parseBatchScriptOutput(t1, emptyMap(), 8)
        assertEquals(2850, snap1.peakMhz)
        assertEquals(1400, snap1.effMhz)
        assertEquals(2100, snap1.perfMhz)
        assertEquals(2850, snap1.ultraMhz)
        assertEquals(MetricReadStatus.OK, snap1.readStatus)

        val t2 = """
            P|0|0 1 2 3|1600000|1800000
            P|4|4 5 6|2200000|2400000
            P|7|7|3000000|3000000
            cpu  1500 100 700 8700 0 0 0 0
            cpu0 300 0 150 750 0 0 0 0
            cpu1 300 0 150 750 0 0 0 0
            cpu2 300 0 150 750 0 0 0 0
            cpu3 300 0 150 750 0 0 0 0
            cpu4 200 0 100 900 0 0 0 0
            cpu5 200 0 100 900 0 0 0 0
            cpu6 200 0 100 900 0 0 0 0
            cpu7 500 0 300 500 0 0 0 0
        """.trimIndent()
        val (snap2, _) = CpuTopologyParser.parseBatchScriptOutput(t2, times1, 8)
        assertEquals(70, snap2.totalUsagePercent) // (1000 total delta - 300 idle delta)/1000 = 70%
        assertEquals(3, snap2.clusters.size)
        assertEquals("CPU 0~3", snap2.clusters[0].label)
        assertEquals(100, snap2.clusters[2].usagePercent)
    }

    @Test
    fun sessionLoggerStabilityAndOverlayTargetFilteringWork() {
        assertEquals(100f, SessionLogger.computeFpsStabilityPct(listOf(60, 60, 60, 60)), 0.01f)
        val jittery = SessionLogger.computeFpsStabilityPct(listOf(30, 60, 30, 60))
        assertTrue(jittery in 60f..70f)

        val fpsOnly = OverlayConfig(
            enabled = true,
            targetedModules = setOf(MetricModuleId.FPS)
        )
        assertEquals(listOf(MetricModuleId.FPS), fpsOnly.effectiveModules())

        val allModules = OverlayConfig(enabled = true)
        assertEquals(MetricModuleId.entries.toList(), allModules.effectiveModules())

        assertEquals(
            setOf(MetricModuleId.FPS),
            GamingTools.parseModuleIds(JSONObject().put("modules", listOf("fps")))
        )
        assertTrue(
            GamingTools.parseModuleIds(JSONObject().put("modules", listOf("all"))).isEmpty()
        )
    }

    @Test
    fun gamingCommandCatalogEnforcesThermalSafetyAndBaselines() {
        assertFalse(CommandToggle.THERMAL_OVERRIDE.defaultEnabled)
        val thermalEntry = GamingCommandCatalog.findById(CommandEntry.THERMAL_OVERRIDE_STABLE_ID)
        assertNotNull(thermalEntry)
        assertEquals(CommandRisk.EXPERIMENTAL_CONFIRM, thermalEntry!!.risk)

        val defaultPlan = CommandPlanner.buildSessionPlan()
        assertFalse(defaultPlan.any { it.isThermalOverride })
        assertFalse(defaultPlan.any { it.risk == CommandRisk.EXPERIMENTAL_CONFIRM })

        val refreshEntry = GamingCommandCatalog.findById("system.peak_refresh_rate")!!
        val ctx = ResolveContext(packageName = "com.dts.freefireth", refreshRateHz = 120)
        assertEquals("settings get system peak_refresh_rate 2>/dev/null", CommandRenderer.captureCommand(refreshEntry, ctx))
        assertEquals("settings put system peak_refresh_rate 120", CommandRenderer.applyCommand(refreshEntry, ctx))
        assertEquals("settings put system peak_refresh_rate 60.0", CommandRenderer.restoreCommand(refreshEntry, "60.0", ctx))
        assertEquals("settings delete system peak_refresh_rate", CommandRenderer.restoreCommand(refreshEntry, "null", ctx))

        // Injection via ResolveContext packageName is blocked cleanly
        val badEntry = GamingCommandCatalog.findById("network_deviceidle_whitelist")!!
        assertNull(CommandRenderer.applyCommand(badEntry, ResolveContext(packageName = "bad;id")))
    }
}
