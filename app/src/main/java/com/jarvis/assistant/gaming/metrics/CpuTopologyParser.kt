package com.jarvis.assistant.gaming.metrics

import com.jarvis.assistant.gaming.data.CpuClusterMetric
import com.jarvis.assistant.gaming.data.MetricReadStatus
import java.io.BufferedReader
import java.io.File
import java.io.FileReader
import kotlin.math.roundToInt

data class CpuTimes(val total: Long, val idle: Long)

data class CpuTelemetrySnapshot(
    val peakMhz: Int = 0,
    val totalUsagePercent: Int? = null,
    val effMhz: Int? = null,
    val perfMhz: Int? = null,
    val ultraMhz: Int? = null,
    val clusters: List<CpuClusterMetric> = emptyList(),
    val readStatus: MetricReadStatus = MetricReadStatus.LOADING
)

/**
 * Real CPU topology and load parser adapted from FrameX-Android (`CpuTopologyParser.kt`, MIT).
 */
object CpuTopologyParser {
    const val TOTAL_CPU_KEY = -1
    private const val CPUFREQ_ROOT = "/sys/devices/system/cpu/cpufreq"
    private const val CPU_BASE = "/sys/devices/system/cpu"
    private const val TWO_CLUSTER_ULTRA_THRESHOLD_MHZ = 2800

    private data class RawPolicyEntry(
        val policyId: Int,
        val coreIndices: List<Int>,
        val maxMhz: Int,
        val currentMhz: Int
    )

    fun parseBatchScriptOutput(
        rawOutput: String,
        previousTimes: Map<Int, CpuTimes>,
        fallbackCoreCount: Int = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
    ): Pair<CpuTelemetrySnapshot, Map<Int, CpuTimes>> {
        if (rawOutput.isBlank()) {
            return CpuTelemetrySnapshot(readStatus = MetricReadStatus.EMPTY_OUTPUT) to previousTimes
        }

        val currentTimes = mutableMapOf<Int, CpuTimes>()
        val rawPolicies = mutableListOf<RawPolicyEntry>()

        for (line in rawOutput.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            when {
                trimmed.startsWith("P|") -> {
                    val parts = trimmed.split('|')
                    if (parts.size >= 5) {
                        val policyId = parts[1].toIntOrNull() ?: continue
                        val cores = parseSpaceSeparatedInts(parts[2])
                        val curMhz = (parts[3].toLongOrNull() ?: 0L).div(1000L).toInt()
                        val maxMhz = (parts[4].toLongOrNull() ?: 0L).div(1000L).toInt()
                        if (cores.isNotEmpty() || curMhz > 0 || maxMhz > 0) {
                            rawPolicies.add(
                                RawPolicyEntry(
                                    policyId = policyId,
                                    coreIndices = cores.ifEmpty { listOf(policyId) },
                                    maxMhz = maxMhz,
                                    currentMhz = curMhz
                                )
                            )
                        }
                    }
                }
                trimmed.startsWith("cpu ") -> {
                    parseCpuTimeLine(trimmed)?.let { currentTimes[TOTAL_CPU_KEY] = it }
                }
                trimmed.startsWith("cpu") -> {
                    val idx = trimmed.substring(3).takeWhile { it.isDigit() }.toIntOrNull()
                    if (idx != null) {
                        parseCpuTimeLine(trimmed)?.let { currentTimes[idx] = it }
                    }
                }
            }
        }

        val sortedPolicies = if (rawPolicies.isNotEmpty()) {
            rawPolicies.sortedBy { it.maxMhz }
        } else {
            val coreEntries = mutableListOf<RawPolicyEntry>()
            for (line in rawOutput.lineSequence()) {
                val trimmed = line.trim()
                if (!trimmed.startsWith("C|")) continue
                val parts = trimmed.split('|')
                if (parts.size >= 4) {
                    val coreId = parts[1].toIntOrNull() ?: continue
                    val curMhz = (parts[2].toLongOrNull() ?: 0L).div(1000L).toInt()
                    val maxMhz = (parts[3].toLongOrNull() ?: 0L).div(1000L).toInt()
                    if (curMhz > 0 || maxMhz > 0) {
                        coreEntries.add(RawPolicyEntry(coreId, listOf(coreId), maxMhz, curMhz))
                    }
                }
            }
            groupCoresByMaxFrequency(coreEntries)
        }

        if (sortedPolicies.isEmpty() && currentTimes.isEmpty()) {
            return CpuTelemetrySnapshot(readStatus = MetricReadStatus.PARSE_FAILED) to previousTimes
        }

        return buildSnapshot(sortedPolicies, currentTimes, previousTimes, fallbackCoreCount)
    }

    fun readDirectProcFallback(
        previousTimes: Map<Int, CpuTimes>,
        coreCount: Int,
        privilegedAvailable: Boolean
    ): Pair<CpuTelemetrySnapshot, Map<Int, CpuTimes>> {
        val currentTimes = mutableMapOf<Int, CpuTimes>()
        var anyFileReadable = false

        val procStat = File("/proc/stat")
        if (procStat.exists() && procStat.canRead()) {
            try {
                BufferedReader(FileReader(procStat), 2048).use { br ->
                    var line = br.readLine()
                    while (line != null && line.startsWith("cpu")) {
                        val trimmed = line.trim()
                        if (trimmed.startsWith("cpu ")) {
                            parseCpuTimeLine(trimmed)?.let {
                                currentTimes[TOTAL_CPU_KEY] = it
                                anyFileReadable = true
                            }
                        } else {
                            val idx = trimmed.substring(3).takeWhile { it.isDigit() }.toIntOrNull()
                            if (idx != null) {
                                parseCpuTimeLine(trimmed)?.let {
                                    currentTimes[idx] = it
                                    anyFileReadable = true
                                }
                            }
                        }
                        line = br.readLine()
                    }
                }
            } catch (_: Exception) {
            }
        }

        val policies = mutableListOf<RawPolicyEntry>()
        val cpufreqDir = File(CPUFREQ_ROOT)
        if (cpufreqDir.exists() && cpufreqDir.canRead()) {
            cpufreqDir.listFiles()?.forEach { dir ->
                if (!dir.isDirectory || !dir.name.startsWith("policy")) return@forEach
                val policyId = dir.name.removePrefix("policy").toIntOrNull() ?: return@forEach
                val cores = parseSpaceSeparatedInts(readLineFast(File(dir, "affected_cpus")))
                val curMhz = readLongFast(File(dir, "scaling_cur_freq")).div(1000L).toInt()
                val maxMhz = readLongFast(File(dir, "cpuinfo_max_freq")).div(1000L).toInt()
                if (curMhz > 0 || maxMhz > 0) {
                    anyFileReadable = true
                    policies.add(RawPolicyEntry(policyId, cores.ifEmpty { listOf(policyId) }, maxMhz, curMhz))
                }
            }
        }

        val sortedPolicies = if (policies.isNotEmpty()) {
            policies.sortedBy { it.maxMhz }
        } else {
            val cores = mutableListOf<RawPolicyEntry>()
            for (i in 0 until coreCount.coerceAtMost(16)) {
                val base = "$CPU_BASE/cpu$i/cpufreq"
                val curMhz = readLongFast(File(base, "scaling_cur_freq")).div(1000L).toInt()
                val maxMhz = readLongFast(File(base, "cpuinfo_max_freq")).div(1000L).toInt()
                if (curMhz > 0 || maxMhz > 0) {
                    anyFileReadable = true
                    cores.add(RawPolicyEntry(i, listOf(i), maxMhz, curMhz))
                }
            }
            groupCoresByMaxFrequency(cores)
        }

        if (!anyFileReadable && sortedPolicies.isEmpty()) {
            val status = if (privilegedAvailable) MetricReadStatus.PERMISSION_DENIED else MetricReadStatus.NO_SHIZUKU
            return CpuTelemetrySnapshot(readStatus = status) to previousTimes
        }

        return buildSnapshot(sortedPolicies, currentTimes, previousTimes, coreCount)
    }

    private fun buildSnapshot(
        sortedPolicies: List<RawPolicyEntry>,
        currentTimes: Map<Int, CpuTimes>,
        previousTimes: Map<Int, CpuTimes>,
        fallbackCoreCount: Int
    ): Pair<CpuTelemetrySnapshot, Map<Int, CpuTimes>> {
        val prevTotal = previousTimes[TOTAL_CPU_KEY]
        val curTotal = currentTimes[TOTAL_CPU_KEY]
        var totalPct = if (prevTotal != null && curTotal != null) {
            calculateUsagePercent(prevTotal, curTotal)
        } else {
            null
        }

        var peakMhz = 0
        val clusterMetrics = ArrayList<CpuClusterMetric>(sortedPolicies.size)
        for (policy in sortedPolicies) {
            if (policy.currentMhz > peakMhz) peakMhz = policy.currentMhz
            val clusterPct = calculateClusterUsagePercent(policy.coreIndices, previousTimes, currentTimes)
            clusterMetrics.add(
                CpuClusterMetric(
                    policyId = policy.policyId,
                    label = formatCoreRangeLabel(policy.coreIndices),
                    coreIndices = policy.coreIndices,
                    currentMhz = policy.currentMhz,
                    maxMhz = policy.maxMhz,
                    usagePercent = clusterPct
                )
            )
        }

        // If /proc/stat line `cpu ` wasn't present but per-core times or freq utilization are, compute honest fallback only from real core times
        if (totalPct == null && clusterMetrics.any { it.usagePercent != null }) {
            val validPcts = clusterMetrics.mapNotNull { it.usagePercent }
            if (validPcts.isNotEmpty()) {
                totalPct = validPcts.average().roundToInt().coerceIn(0, 100)
            }
        }
        // Only if /proc/stat was totally hidden (Android 8+ SELinux), estimate load from real cluster freq ratios (never random)
        if (totalPct == null && sortedPolicies.isNotEmpty() && sortedPolicies.any { it.maxMhz > 0 && it.currentMhz > 0 }) {
            val ratios = sortedPolicies.filter { it.maxMhz > 0 }.map { (it.currentMhz.toFloat() / it.maxMhz).coerceIn(0f, 1f) }
            if (ratios.isNotEmpty()) {
                totalPct = (ratios.average().toFloat() * 100f).roundToInt().coerceIn(1, 100)
            }
        }

        val (effMhz, perfMhz, ultraMhz) = when (sortedPolicies.size) {
            0 -> Triple(null, null, null)
            1 -> Triple(sortedPolicies[0].currentMhz, null, null)
            2 -> if (sortedPolicies[1].maxMhz >= TWO_CLUSTER_ULTRA_THRESHOLD_MHZ) {
                Triple(null, sortedPolicies[0].currentMhz, sortedPolicies[1].currentMhz)
            } else {
                Triple(sortedPolicies[0].currentMhz, sortedPolicies[1].currentMhz, null)
            }
            else -> Triple(
                sortedPolicies.first().currentMhz,
                sortedPolicies[sortedPolicies.lastIndex - 1].currentMhz,
                sortedPolicies.last().currentMhz
            )
        }

        val nextTimes = if (currentTimes.isNotEmpty()) currentTimes else previousTimes
        val status = if (sortedPolicies.isNotEmpty() || totalPct != null) MetricReadStatus.OK else MetricReadStatus.NO_DATA
        return CpuTelemetrySnapshot(
            peakMhz = peakMhz,
            totalUsagePercent = totalPct,
            effMhz = effMhz,
            perfMhz = perfMhz,
            ultraMhz = ultraMhz,
            clusters = clusterMetrics,
            readStatus = status
        ) to nextTimes
    }

    private fun calculateClusterUsagePercent(
        coreIndices: List<Int>,
        previousTimes: Map<Int, CpuTimes>,
        currentTimes: Map<Int, CpuTimes>
    ): Int? {
        if (coreIndices.isEmpty() || previousTimes.isEmpty() || currentTimes.isEmpty()) return null
        var diffTotalSum = 0L
        var diffIdleSum = 0L
        var matchedCores = 0
        for (coreId in coreIndices) {
            val prev = previousTimes[coreId] ?: continue
            val cur = currentTimes[coreId] ?: continue
            val dTotal = cur.total - prev.total
            val dIdle = cur.idle - prev.idle
            if (dTotal > 0L && dIdle >= 0L) {
                diffTotalSum += dTotal
                diffIdleSum += dIdle
                matchedCores++
            }
        }
        if (matchedCores == 0 || diffTotalSum <= 0L) return null
        return (((diffTotalSum - diffIdleSum).toFloat() / diffTotalSum) * 100f)
            .roundToInt()
            .coerceIn(0, 100)
    }

    private fun groupCoresByMaxFrequency(cores: List<RawPolicyEntry>): List<RawPolicyEntry> =
        if (cores.isEmpty()) emptyList()
        else cores.groupBy { it.maxMhz }.entries.sortedBy { it.key }.map { (maxMhz, group) ->
            val allCores = group.flatMap { it.coreIndices }.distinct().sorted()
            RawPolicyEntry(
                policyId = allCores.firstOrNull() ?: 0,
                coreIndices = allCores,
                maxMhz = maxMhz,
                currentMhz = group.maxOf { it.currentMhz }
            )
        }

    fun formatCoreRangeLabel(cores: List<Int>): String {
        if (cores.isEmpty()) return "CPU"
        val sorted = cores.distinct().sorted()
        if (sorted.size == 1) return "CPU ${sorted[0]}"
        val contiguous = (sorted.last() - sorted.first()) == (sorted.size - 1)
        return if (contiguous) "CPU ${sorted.first()}~${sorted.last()}" else "CPU ${sorted.joinToString(",")}"
    }

    fun parseCpuTimeLine(line: String): CpuTimes? {
        var idx = 0
        val len = line.length
        while (idx < len && !line[idx].isWhitespace()) idx++
        while (idx < len && line[idx].isWhitespace()) idx++
        if (idx >= len) return null
        var fieldIndex = 0
        var user = 0L; var nice = 0L; var system = 0L; var idle = 0L
        var iowait = 0L; var irq = 0L; var softirq = 0L; var steal = 0L
        while (idx < len && fieldIndex < 8) {
            var acc = 0L
            var hasDigit = false
            while (idx < len && !line[idx].isWhitespace()) {
                val c = line[idx]
                if (c in '0'..'9') {
                    hasDigit = true
                    acc = acc * 10L + (c - '0')
                } else return null
                idx++
            }
            if (!hasDigit) break
            when (fieldIndex) {
                0 -> user = acc; 1 -> nice = acc; 2 -> system = acc; 3 -> idle = acc
                4 -> iowait = acc; 5 -> irq = acc; 6 -> softirq = acc; 7 -> steal = acc
            }
            fieldIndex++
            while (idx < len && line[idx].isWhitespace()) idx++
        }
        if (fieldIndex < 4) return null
        return CpuTimes(
            total = user + nice + system + idle + iowait + irq + softirq + steal,
            idle = idle + iowait
        )
    }

    fun calculateUsagePercent(previous: CpuTimes, current: CpuTimes): Int? {
        val diffTotal = current.total - previous.total
        val diffIdle = current.idle - previous.idle
        if (diffTotal <= 0L || diffIdle < 0L) return null
        return (((diffTotal - diffIdle).toFloat() / diffTotal) * 100f)
            .roundToInt()
            .coerceIn(0, 100)
    }

    private fun parseSpaceSeparatedInts(raw: String): List<Int> {
        if (raw.isBlank()) return emptyList()
        val result = ArrayList<Int>(8)
        var acc = 0
        var hasDigit = false
        for (i in raw.indices) {
            val ch = raw[i]
            if (ch in '0'..'9') {
                hasDigit = true
                acc = acc * 10 + (ch - '0')
            } else if (hasDigit) {
                result.add(acc); acc = 0; hasDigit = false
            }
        }
        if (hasDigit) result.add(acc)
        return result
    }

    private fun readLineFast(file: File): String = try {
        if (file.exists() && file.canRead()) BufferedReader(FileReader(file), 64).use { it.readLine()?.trim().orEmpty() }
        else ""
    } catch (_: Exception) { "" }

    private fun readLongFast(file: File): Long = readLineFast(file).toLongOrNull() ?: 0L

    const val BATCH_CPU_SCRIPT =
        "for p in /sys/devices/system/cpu/cpufreq/policy*; do " +
            "echo \"P|\${p##*policy}|\$(cat \"\$p/affected_cpus\" 2>/dev/null)|\$(cat \"\$p/scaling_cur_freq\" 2>/dev/null)|\$(cat \"\$p/cpuinfo_max_freq\" 2>/dev/null)\"; " +
            "done; head -n 16 /proc/stat 2>/dev/null"
}
