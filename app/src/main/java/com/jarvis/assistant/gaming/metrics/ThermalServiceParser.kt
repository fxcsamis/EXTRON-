package com.jarvis.assistant.gaming.metrics

import com.jarvis.assistant.gaming.data.RawThermalSensor
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Multi-sensor thermal telemetry parser for `dumpsys thermalservice` + sysfs fallback zones.
 * Adapted from FrameX-Android (`ThermalServiceParser.kt`, MIT).
 */
object ThermalServiceParser {

    enum class SensorKind { CPU, GPU, SKIN, NPU, BATTERY, UNKNOWN }

    enum class CpuCandidateRank(val priority: Int) {
        PACKAGE_OR_SOC(0),
        CLUSTER_AVERAGE(1),
        CORE_SENSOR(2),
        GENERIC_TSENS(3),
        HOTSPOT_FALLBACK(4)
    }

    data class RawSensor(
        val name: String,
        val type: Int?,
        val valueC: Float,
        val kind: SensorKind
    )

    data class CpuCandidate(
        val sensor: RawSensor,
        val rank: CpuCandidateRank
    )

    data class Result(
        val cpuC: Float? = null,
        val gpuC: Float? = null,
        val skinC: Float? = null,
        val npuC: Float? = null,
        val batteryC: Float? = null,
        val thermalStatus: Int = 0,
        val entryCount: Int = 0,
        val halNotReady: Boolean = false,
        val halReportedNoSensors: Boolean = false,
        val isCpuThrottling: Boolean = false,
        val rawSensors: List<RawSensor> = emptyList(),
        val cpuCandidates: List<CpuCandidate> = emptyList()
    ) {
        val hasAnySensor: Boolean
            get() = cpuC != null || gpuC != null || skinC != null || npuC != null || batteryC != null
        val isThrottling: Boolean
            get() = isCpuThrottling

        fun toModelSensors(): List<RawThermalSensor> = rawSensors.map {
            RawThermalSensor(name = it.name, type = it.type, valueC = it.valueC, category = it.kind.name)
        }
    }

    private val blockRegex = Regex("""Temperature\{([^}]*mValue[^}]*)\}""")
    private val valueRegex = Regex("""mValue\s*=\s*(-?[0-9.]+)""")
    private val typeRegex = Regex("""mType\s*=\s*(\d+)""")
    private val nameRegex = Regex("""mName\s*=\s*([^\s,}]+)""")
    private val statusRegex = Regex("""Thermal Status:\s*(\d+)""")
    private val propStatusRegex = Regex("""(?:sys\.thermal\.status|thermal_status)[:=]\s*(\d+)""")
    private val coolingBlockRegex = Regex("""CoolingDevice\{([^}]*)\}""")
    private val coolingValueRegex = Regex("""mValue\s*=\s*(\d+)""")
    private val coolingTypeRegex = Regex("""mType\s*=\s*(\d+)""")
    private val coolingNameRegex = Regex("""mName\s*=\s*([^\s,}]+)""")

    fun parse(output: String): Result? {
        if (output.isBlank()) return null

        val halSection = if (output.contains("Current temperatures from HAL:")) {
            output.substringAfter("Current temperatures from HAL:")
                .substringBefore("Current cooling devices")
                .substringBefore("Temperature static thresholds")
        } else {
            ""
        }
        val section = if (halSection.isNotBlank()) halSection else output

        val rawSensors = mutableListOf<RawSensor>()
        val cpuCandidates = mutableListOf<CpuCandidate>()
        var gpu: Float? = null
        var skin: Float? = null
        var npu: Float? = null
        var battery: Float? = null
        var entryCount = 0

        for (match in blockRegex.findAll(section)) {
            val body = match.groupValues[1]
            val value = valueRegex.find(body)?.groupValues?.get(1)?.toFloatOrNull() ?: continue
            val type = typeRegex.find(body)?.groupValues?.get(1)?.toIntOrNull()
            val name = nameRegex.find(body)?.groupValues?.get(1).orEmpty()
            if (value !in 0f..120f) continue

            val kind = classify(type, name)
            val raw = RawSensor(name = name, type = type, valueC = value, kind = kind)
            rawSensors.add(raw)
            when (kind) {
                SensorKind.CPU -> {
                    cpuCandidates.add(CpuCandidate(raw, rankCpuCandidate(name)))
                    entryCount++
                }
                SensorKind.GPU -> {
                    if (gpu == null) gpu = value
                    entryCount++
                }
                SensorKind.SKIN -> {
                    if (skin == null) skin = value
                    entryCount++
                }
                SensorKind.NPU -> {
                    if (npu == null) npu = value
                    entryCount++
                }
                SensorKind.BATTERY -> {
                    if (battery == null) battery = value
                    entryCount++
                }
                SensorKind.UNKNOWN -> {}
            }
        }

        var isCpuThrottling = false
        for (match in coolingBlockRegex.findAll(output)) {
            val body = match.groupValues[1]
            val cVal = coolingValueRegex.find(body)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val cType = coolingTypeRegex.find(body)?.groupValues?.get(1)?.toIntOrNull()
            val cName = coolingNameRegex.find(body)?.groupValues?.get(1).orEmpty()
            if (cVal > 0 && isCpuCoolingDevice(cType, cName)) {
                isCpuThrottling = true
                break
            }
        }

        if (!isCpuThrottling) {
            val coolingLine = output.lines().firstOrNull { line ->
                val l = line.lowercase()
                (l.contains("cooling") || l.contains("cooling_device")) &&
                    isCpuCoolingDevice(null, line) &&
                    line.trim().split(Regex("""[:\s]+""")).lastOrNull()?.toIntOrNull()?.let { it > 0 } == true
            }
            if (coolingLine != null) isCpuThrottling = true
        }

        var cpu: Float? = selectRepresentativeCpuTemp(cpuCandidates)
        if (entryCount == 0) {
            val fallback = parseFallbackZones(output)
            if (fallback.entryCount > 0) {
                cpu = fallback.cpuC
                gpu = fallback.gpuC
                skin = fallback.skinC
                npu = fallback.npuC
                battery = fallback.batteryC
                entryCount = fallback.entryCount
                rawSensors.addAll(fallback.rawSensors)
                cpuCandidates.addAll(fallback.cpuCandidates)
                if (fallback.isCpuThrottling) isCpuThrottling = true
            }
        }

        val thermalStatus = statusRegex.find(output)?.groupValues?.get(1)?.toIntOrNull()
            ?: propStatusRegex.find(output)?.groupValues?.get(1)?.toIntOrNull()
            ?: 0

        val halNotReady = output.contains("HAL Ready: false", ignoreCase = true) ||
            output.contains("mHalReady: false", ignoreCase = true) ||
            output.contains("Thermal HAL is not ready", ignoreCase = true)

        return Result(
            cpuC = cpu,
            gpuC = gpu,
            skinC = skin,
            npuC = npu,
            batteryC = battery,
            thermalStatus = thermalStatus,
            entryCount = entryCount,
            halNotReady = halNotReady,
            halReportedNoSensors = entryCount == 0 && halSection.isBlank() &&
                output.contains("Current temperatures from HAL:"),
            isCpuThrottling = isCpuThrottling,
            rawSensors = rawSensors,
            cpuCandidates = cpuCandidates
        )
    }

    fun rankCpuCandidate(name: String): CpuCandidateRank {
        val n = name.uppercase()
        if (n.contains("HOTSPOT") || n.contains("JUNCTION") || n.contains("MAX_TEMP") || n.contains("MAXTEMP")) {
            return CpuCandidateRank.HOTSPOT_FALLBACK
        }
        if (n == "CPU" || n.contains("CPU-PACKAGE") || n.contains("CPUSS") ||
            n.contains("MTKTS_SOC") || n.contains("TS_SOC") || n == "SOC" || n.contains("SOC-THERM")
        ) {
            return CpuCandidateRank.PACKAGE_OR_SOC
        }
        if (n.contains("CLUSTER") || n.contains("GOLD") || n.contains("SILVER") || n.contains("PRIME")) {
            return CpuCandidateRank.CLUSTER_AVERAGE
        }
        if (n.contains("TSENS") && !n.contains("CPU")) {
            return CpuCandidateRank.GENERIC_TSENS
        }
        return CpuCandidateRank.CORE_SENSOR
    }

    fun selectRepresentativeCpuTemp(candidates: List<CpuCandidate>): Float? {
        if (candidates.isEmpty()) return null
        val bestPriority = candidates.minOf { it.rank.priority }
        val best = candidates.filter { it.rank.priority == bestPriority }
        return when (best.first().rank) {
            CpuCandidateRank.PACKAGE_OR_SOC -> best.map { it.sensor.valueC }.average().toFloat()
            CpuCandidateRank.CLUSTER_AVERAGE, CpuCandidateRank.CORE_SENSOR ->
                filteredMeanExcludingOutliers(best.map { it.sensor.valueC })
            CpuCandidateRank.GENERIC_TSENS, CpuCandidateRank.HOTSPOT_FALLBACK ->
                medianValue(best.map { it.sensor.valueC })
        }
    }

    private fun filteredMeanExcludingOutliers(values: List<Float>): Float {
        if (values.size <= 2) return values.average().toFloat()
        val sorted = values.sorted()
        val median = sorted[sorted.size / 2]
        val deviations = sorted.map { abs(it - median) }.sorted()
        val mad = deviations[deviations.size / 2].coerceAtLeast(1.5f)
        val filtered = values.filter { abs(it - median) <= mad * 3.0f }
        return if (filtered.isNotEmpty()) filtered.average().toFloat() else median
    }

    private fun medianValue(values: List<Float>): Float {
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 0) (sorted[mid - 1] + sorted[mid]) / 2f else sorted[mid]
    }

    private fun isCpuCoolingDevice(type: Int?, name: String): Boolean {
        val n = name.uppercase()
        if (n.contains("BATTERY") || n.contains("SKIN") || n.contains("CHARGER") ||
            n.contains("PA") || n.contains("MODEM") || n.contains("CAMERA") ||
            n.contains("DISPLAY") || n.contains("BACKLIGHT") || n.contains("SPEAKER") || n.contains("USB")
        ) return false
        if (type == 0) return true
        if (n.contains("CPU") || n.contains("CPUFREQ") || n.contains("CLUSTER")) return true
        return false
    }

    private fun parseFallbackZones(output: String): Result {
        val rawSensors = mutableListOf<RawSensor>()
        val cpuCandidates = mutableListOf<CpuCandidate>()
        var gpu: Float? = null; var skin: Float? = null; var npu: Float? = null; var battery: Float? = null
        var entryCount = 0
        for (line in output.lines()) {
            if (line.contains("cooling", ignoreCase = true) || line.contains("Thermal Status", ignoreCase = true)) continue
            val parts = line.split(':', '=').map { it.trim() }.filter { it.isNotEmpty() }
            if (parts.size < 2) continue
            val typeStr = parts[0]
            val rawVal = parts.last().toFloatOrNull() ?: continue
            val tempC = if (rawVal > 150f) rawVal / 1000f else rawVal
            if (tempC !in 0f..120f) continue
            val kind = classify(null, typeStr)
            val raw = RawSensor(typeStr, null, tempC, kind)
            rawSensors.add(raw)
            when (kind) {
                SensorKind.CPU -> { cpuCandidates.add(CpuCandidate(raw, rankCpuCandidate(typeStr))); entryCount++ }
                SensorKind.GPU -> { if (gpu == null) gpu = tempC; entryCount++ }
                SensorKind.SKIN -> { if (skin == null) skin = tempC; entryCount++ }
                SensorKind.NPU -> { if (npu == null) npu = tempC; entryCount++ }
                SensorKind.BATTERY -> { if (battery == null) battery = tempC; entryCount++ }
                SensorKind.UNKNOWN -> {}
            }
        }
        return Result(
            cpuC = selectRepresentativeCpuTemp(cpuCandidates),
            gpuC = gpu, skinC = skin, npuC = npu, batteryC = battery,
            entryCount = entryCount, rawSensors = rawSensors, cpuCandidates = cpuCandidates
        )
    }

    internal fun classify(type: Int?, name: String): SensorKind {
        val n = name.uppercase()
        return when {
            type == 0 -> SensorKind.CPU
            type == 1 -> SensorKind.GPU
            type == 2 -> SensorKind.BATTERY
            type == 3 -> SensorKind.SKIN
            type == 9 -> SensorKind.NPU
            n.contains("BATTERY") || n.contains("BAT") -> SensorKind.BATTERY
            n.contains("GPU") || n.contains("GPUPROBE") || n.contains("KGSL") || n.contains("MALI") -> SensorKind.GPU
            n.contains("NPU") || n.contains("TPU") || n.contains("DSP") || n.contains("MDLA") -> SensorKind.NPU
            n.contains("SKIN") || n.contains("SHELL") || n.contains("QUIET") || n.contains("PMIC") ||
                n.contains("XO-THERM") || n.contains("CASE") || n.contains("VIRTUAL-SENSOR") -> SensorKind.SKIN
            n.contains("CPU") || n.contains("SOC") || n.contains("TSENS") || n.contains("CORE") ||
                n.contains("MTKTS") || n.contains("APU") || n.contains("SILVER") ||
                n.contains("GOLD") || n.contains("PRIME") -> SensorKind.CPU
            else -> SensorKind.UNKNOWN
        }
    }
}
