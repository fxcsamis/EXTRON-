package com.jarvis.assistant.gaming.thermal

import android.content.Context
import com.jarvis.assistant.gaming.data.GamingPreferencesStore
import com.jarvis.assistant.gaming.data.GamingRepository
import com.jarvis.assistant.gaming.data.GamingRunMode
import com.jarvis.assistant.gaming.data.MetricsState
import com.jarvis.assistant.gaming.data.ThermalEventEntity
import com.jarvis.assistant.gaming.metrics.MetricsEngine
import com.jarvis.assistant.gaming.metrics.SensorTemperatureAdvisory
import com.jarvis.assistant.gaming.privilege.PrivilegeBridge
import com.jarvis.assistant.thermal.CoolingActions
import com.jarvis.assistant.thermal.ThermalAlertUi
import com.jarvis.assistant.thermal.ThermalMonitor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Smart Phone Cooling & Thermal Diagnostics Engine.
 * - Preserves ARKITAK's existing offline ThermalGuard safety net.
 * - Adds multi-sensor CPU/GPU/Skin/Battery telemetry diagnostics, workload analysis,
 *   gaming tweak automatic downshifting under heat, and honest cooling advisories.
 * - Never bypasses Android thermal protection on its own, and never claims software drops silicon heat directly.
 */
object SmartCoolingEngine {

    data class CoolingReport(
        val level: ThermalMonitor.Level,
        val advisory: SensorTemperatureAdvisory,
        val cpuTempC: Float,
        val gpuTempC: Float,
        val batteryTempC: Float,
        val skinTempC: Float,
        val isThrottling: Boolean,
        val topHeatApps: List<ThermalMonitor.HeatApp>,
        val actionsTaken: List<String>,
        val adviceBn: String
    )

    suspend fun runSmartCoolingPass(
        context: Context,
        aggressive: Boolean = false
    ): CoolingReport = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val prefsStore = GamingPreferencesStore.getInstance(app)
        val repo = GamingRepository.getInstance(app)
        val metrics = MetricsEngine.getInstance(app).sampleNow()
        val snap = ThermalMonitor.snapshot(app)
        val level = ThermalMonitor.levelOf(snap)
        val heatApps = ThermalMonitor.heatApps(app, 3)

        val actions = mutableListOf<String>()

        // 1. Always revert thermal override first if it had been enabled manually
        if (prefsStore.thermalOverrideEnabled.value) {
            PrivilegeBridge.getInstance(app).exec("cmd thermalservice reset", 3_000L)
            prefsStore.setThermalOverrideActive(false)
            actions += "Android thermal protection reset to stock"
        }

        // 2. If Gaming Mode was active with aggressive refresh/perf tweaks while hot, step down to COOLING / disable fixed perf
        val activeMode = prefsStore.activeRunMode.value
        if (activeMode == GamingRunMode.GAMING) {
            PrivilegeBridge.getInstance(app).exec("cmd power set-fixed-performance-mode-enabled false", 3_000L)
            prefsStore.setActiveRunMode(GamingRunMode.COOLING, prefsStore.activeGamePackage.value)
            actions += "Stepped down Gaming Mode to Smart Cooling (disabled fixed performance lock)"
        }

        // 3. Reuse ARKITAK's tested real CoolingActions (brightness reduction, torch off, background app kill, optional root/Shizuku stop)
        actions += CoolingActions.lightCooling(app)
        if (aggressive || level >= ThermalMonitor.Level.SEVERE) {
            actions += CoolingActions.aggressiveCooling(app, heatApps)
        }

        // 4. Honest advisory (never pretend software physically chills battery/CPU silicon like a physical fan)
        val adviceBn = buildAdviceBn(metrics, snap, heatApps)
        val adv = SensorTemperatureAdvisory.fromTemperatures(metrics.thermalCpuC, metrics.thermalSkinC, snap.tempC)

        repo.addThermalEvent(
            ThermalEventEntity(
                level = level.name,
                cpuTempC = metrics.thermalCpuC,
                gpuTempC = metrics.thermalGpuC,
                batteryTempC = snap.tempC,
                skinTempC = metrics.thermalSkinC,
                thermalStatusCode = metrics.thermalStatusCode,
                throttlingDetected = metrics.isThrottling,
                actionTaken = actions.joinToString("; "),
                activePackage = prefsStore.activeGamePackage.value
            )
        )
        repo.addLog(
            category = "THERMAL",
            title = "Smart Cooling (${level.name})",
            detail = actions.joinToString(" • "),
            success = true,
            privilegeMode = PrivilegeBridge.getInstance(app).currentMode.value.key
        )

        ThermalAlertUi.notifyStatus(
            app,
            "ARKITAK Smart Cooling",
            adviceBn
        )

        CoolingReport(
            level = level,
            advisory = adv,
            cpuTempC = metrics.thermalCpuC,
            gpuTempC = metrics.thermalGpuC,
            batteryTempC = snap.tempC,
            skinTempC = metrics.thermalSkinC,
            isThrottling = metrics.isThrottling,
            topHeatApps = heatApps,
            actionsTaken = actions,
            adviceBn = adviceBn
        )
    }

    suspend fun recordSnapshotIfElevated(
        context: Context,
        snap: ThermalMonitor.Snapshot,
        level: ThermalMonitor.Level,
        actionNote: String
    ) = withContext(Dispatchers.IO) {
        if (level == ThermalMonitor.Level.NORMAL && actionNote.isBlank()) return@withContext
        val app = context.applicationContext
        val metrics = MetricsEngine.getInstance(app).state.value
        GamingRepository.getInstance(app).addThermalEvent(
            ThermalEventEntity(
                level = level.name,
                cpuTempC = metrics.thermalCpuC,
                gpuTempC = metrics.thermalGpuC,
                batteryTempC = snap.tempC,
                skinTempC = metrics.thermalSkinC,
                thermalStatusCode = snap.thermalStatus.coerceAtLeast(metrics.thermalStatusCode),
                throttlingDetected = metrics.isThrottling || snap.thermalStatus >= 3,
                actionTaken = actionNote,
                activePackage = GamingPreferencesStore.getInstance(app).activeGamePackage.value
            )
        )
    }

    fun buildAdviceBn(
        metrics: MetricsState,
        snap: ThermalMonitor.Snapshot,
        heatApps: List<ThermalMonitor.HeatApp>
    ): String = buildString {
        append("ব্যাটারি ${String.format(java.util.Locale.US, "%.1f", snap.tempC)}°C")
        if (metrics.thermalCpuC > 0f) append(", CPU ${String.format(java.util.Locale.US, "%.1f", metrics.thermalCpuC)}°C")
        if (metrics.isThrottling) append(" (থ্রটলিং চালু)")
        append("। ব্যাকগ্রাউন্ড লোড ও উজ্জ্বলতা কমানো হয়েছে। ")
        if (snap.charging) append("চার্জার খুলে খেলুন ও কভার খুলে রাখুন। ")
        if (metrics.coolerState.manualCoolerAttached || metrics.coolerState.connectedHardwareName != null) {
            append("এক্সটার্নাল কুলার চালু রাখুন। ")
        } else {
            append("তাপ বেশি থাকলে গেম গ্রাফিক্স/FPS কমিয়ে দিন বা কিছুক্ষণ বিশ্রাম দিন।")
        }
        if (heatApps.isNotEmpty()) {
            append(" শীর্ষ লোড: ").append(heatApps.joinToString(", ") { it.label }).append("।")
        }
    }
}
