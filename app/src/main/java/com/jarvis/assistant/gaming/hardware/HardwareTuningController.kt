package com.jarvis.assistant.gaming.hardware

import android.content.Context
import com.jarvis.assistant.gaming.privilege.PrivilegeBridge
import com.jarvis.assistant.gaming.privilege.PrivilegeMode
import com.jarvis.assistant.gaming.privilege.ShellSanitizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class CpuClusterTuningState(
    val policyId: Int,
    val affectedCpus: List<Int>,
    val curFreqKHz: Long,
    val minFreqKHz: Long,
    val maxFreqKHz: Long,
    val hardwareMaxKHz: Long,
    val availableGovernors: List<String>,
    val currentGovernor: String
)

data class GpuTuningState(
    val model: String,
    val isSupported: Boolean,
    val curFreqKHz: Long,
    val minFreqKHz: Long,
    val maxFreqKHz: Long,
    val availableGovernors: List<String>,
    val currentGovernor: String
)

/**
 * Hardware CPU & GPU frequency/governor tuning controllers adapted from FrameX-Android (`hardware/`, MIT).
 * Performs honest hardware probing and read-back verification.
 */
class HardwareTuningController(private val context: Context) {

    private val privilegeBridge = PrivilegeBridge.getInstance(context.applicationContext)

    suspend fun probeCpuClusters(): List<CpuClusterTuningState> = withContext(Dispatchers.IO) {
        if (!privilegeBridge.hasPrivilegedShell()) return@withContext emptyList()
        val script =
            "for p in /sys/devices/system/cpu/cpufreq/policy*; do " +
                "echo \"[P]:\$p\"; " +
                "echo \"aff:\$(cat \$p/affected_cpus 2>/dev/null)\"; " +
                "echo \"cur:\$(cat \$p/scaling_cur_freq 2>/dev/null)\"; " +
                "echo \"min:\$(cat \$p/scaling_min_freq 2>/dev/null)\"; " +
                "echo \"max:\$(cat \$p/scaling_max_freq 2>/dev/null)\"; " +
                "echo \"hw:\$(cat \$p/cpuinfo_max_freq 2>/dev/null)\"; " +
                "echo \"govs:\$(cat \$p/scaling_available_governors 2>/dev/null)\"; " +
                "echo \"gov:\$(cat \$p/scaling_governor 2>/dev/null)\"; " +
                "done"
        val out = privilegeBridge.execText(script, 3_000L)
        if (out.isBlank()) return@withContext emptyList()

        out.split("[P]:").filter { it.isNotBlank() }.mapNotNull { block ->
            val lines = block.lines().map { it.trim() }.filter { it.isNotEmpty() }
            val policyId = lines.firstOrNull()?.substringAfter("policy")?.toIntOrNull() ?: return@mapNotNull null
            var aff = emptyList<Int>(); var cur = 0L; var min = 0L; var max = 0L; var hw = 0L
            var govs = emptyList<String>(); var gov = ""
            lines.drop(1).forEach { line ->
                when {
                    line.startsWith("aff:") -> aff = line.substringAfter("aff:").split(' ', '\t').mapNotNull { it.trim().toIntOrNull() }
                    line.startsWith("cur:") -> cur = line.substringAfter("cur:").trim().toLongOrNull() ?: 0L
                    line.startsWith("min:") -> min = line.substringAfter("min:").trim().toLongOrNull() ?: 0L
                    line.startsWith("max:") -> max = line.substringAfter("max:").trim().toLongOrNull() ?: 0L
                    line.startsWith("hw:") -> hw = line.substringAfter("hw:").trim().toLongOrNull() ?: max
                    line.startsWith("govs:") -> govs = line.substringAfter("govs:").split(' ', '\t').map { it.trim() }.filter { it.isNotBlank() }
                    line.startsWith("gov:") -> gov = line.substringAfter("gov:").trim()
                }
            }
            CpuClusterTuningState(policyId, aff, cur, min, max, hw.coerceAtLeast(max), govs, gov)
        }.sortedBy { it.policyId }
    }

    suspend fun setCpuGovernor(policyId: Int, governor: String): Boolean = withContext(Dispatchers.IO) {
        val gov = ShellSanitizer.sanitizeGovernor(governor) ?: return@withContext false
        if (policyId < 0 || !privilegeBridge.hasPrivilegedShell()) return@withContext false
        val path = "/sys/devices/system/cpu/cpufreq/policy$policyId/scaling_governor"
        writeAndVerify(path, gov)
    }

    suspend fun setAllCpuGovernors(governor: String): Int = withContext(Dispatchers.IO) {
        val clusters = probeCpuClusters()
        var ok = 0
        for (c in clusters) {
            if (governor in c.availableGovernors && setCpuGovernor(c.policyId, governor)) ok++
        }
        ok
    }

    suspend fun resetCpuToDefault(): Boolean = withContext(Dispatchers.IO) {
        val clusters = probeCpuClusters()
        var any = false
        for (c in clusters) {
            val defaultGov = when {
                "schedutil" in c.availableGovernors -> "schedutil"
                "walt" in c.availableGovernors -> "walt"
                "interactive" in c.availableGovernors -> "interactive"
                else -> c.availableGovernors.firstOrNull()
            }
            if (defaultGov != null && setCpuGovernor(c.policyId, defaultGov)) any = true
            if (c.hardwareMaxKHz > 0) {
                writeAndVerify("/sys/devices/system/cpu/cpufreq/policy${c.policyId}/scaling_max_freq", c.hardwareMaxKHz.toString())
            }
        }
        any
    }

    private suspend fun writeAndVerify(path: String, value: String): Boolean {
        val isRoot = privilegeBridge.currentMode.value == PrivilegeMode.ROOT
        if (isRoot) privilegeBridge.exec("chmod 664 '$path' 2>/dev/null", 2_000L)
        val res = privilegeBridge.exec("echo '$value' > '$path' && cat '$path'", 2_500L)
        return res.isSuccess && res.output.trim() == value
    }
}
