package com.jarvis.assistant.gaming.metrics

import android.content.Context
import android.os.Build
import com.jarvis.assistant.gaming.FrameXAttribution
import com.jarvis.assistant.gaming.data.GamingRepository
import com.jarvis.assistant.gaming.data.GamingSessionEntity
import com.jarvis.assistant.gaming.data.MetricsState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.UUID
import kotlin.math.abs

/**
 * Records Gaming & Monitoring sessions into Room (`GamingSessionEntity`) and writes
 * crash-safe CSV / JSON reports adapted from FrameX-Android (`SessionLogger.kt`, MIT).
 */
class SessionLogger(private val context: Context) {

    private val appContext = context.applicationContext
    private val metricsEngine = MetricsEngine.getInstance(appContext)
    private val repository = GamingRepository.getInstance(appContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _isRecording = MutableStateFlow(false)
    val isRecording: StateFlow<Boolean> = _isRecording.asStateFlow()

    private var activeSessionId: String? = null
    private var activeGamePackage: String = "system"
    private var activeGameName: String = "System Monitor"
    private var activeModeKey: String = "gaming"
    private var startTimeMs: Long = 0L
    private var batteryStartPct: Int = -1
    private var thermalWarningsCount = 0
    private val operationsSummary = mutableListOf<String>()
    private val freezeEvents = mutableListOf<String>()
    private val samples = mutableListOf<MetricsState>()
    private var sampleJob: Job? = null
    private val lock = Any()

    fun startSession(
        gamePackage: String,
        gameName: String,
        modeKey: String,
        initialOperations: List<String> = emptyList(),
        initialFreezeEvents: List<String> = emptyList()
    ): String {
        val id = "sess_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}"
        synchronized(lock) {
            activeSessionId = id
            activeGamePackage = gamePackage
            activeGameName = gameName
            activeModeKey = modeKey
            startTimeMs = System.currentTimeMillis()
            batteryStartPct = metricsEngine.state.value.batteryLevelPct
            thermalWarningsCount = 0
            operationsSummary.clear()
            operationsSummary.addAll(initialOperations)
            freezeEvents.clear()
            freezeEvents.addAll(initialFreezeEvents)
            samples.clear()
        }
        metricsEngine.resetSessionTimer(startTimeMs)
        metricsEngine.start(startTimeMs)
        _isRecording.value = true
        sampleJob?.cancel()
        sampleJob = scope.launch {
            while (isActive && _isRecording.value) {
                val cur = metricsEngine.state.value
                if (cur.timestampMs > 0L) {
                    synchronized(lock) {
                        if (samples.size < MAX_SAMPLES) samples.add(cur)
                        if (cur.isThrottling || cur.thermalCpuC >= 75f || cur.batteryTempC >= 43f) {
                            thermalWarningsCount++
                        }
                    }
                }
                delay(1_000L)
            }
        }
        return id
    }

    fun recordOperation(entry: String) {
        synchronized(lock) { operationsSummary.add(entry) }
    }

    fun recordFreezeEvent(entry: String) {
        synchronized(lock) { freezeEvents.add(entry) }
    }

    suspend fun stopAndSaveSession(): GamingSessionEntity? = withContext(Dispatchers.IO) {
        if (!_isRecording.value && activeSessionId == null) return@withContext null
        _isRecording.value = false
        sampleJob?.cancel()
        sampleJob = null

        val snapId: String
        val pkg: String
        val name: String
        val mode: String
        val start: Long
        val batStart: Int
        val warns: Int
        val ops: List<String>
        val freezes: List<String>
        val buf: List<MetricsState>
        synchronized(lock) {
            snapId = activeSessionId ?: return@withContext null
            pkg = activeGamePackage
            name = activeGameName
            mode = activeModeKey
            start = startTimeMs
            batStart = batteryStartPct
            warns = thermalWarningsCount
            ops = operationsSummary.toList()
            freezes = freezeEvents.toList()
            buf = samples.toList()
            activeSessionId = null
        }

        val end = System.currentTimeMillis()
        val endSnap = metricsEngine.state.value
        val validFps = buf.map { it.fps }.filter { it > 0 }
        val avgFps = if (validFps.isNotEmpty()) validFps.average().toFloat() else 0f
        val minFps = validFps.minOrNull() ?: 0
        val maxFps = validFps.maxOrNull() ?: 0
        val stabilityPct = computeFpsStabilityPct(validFps)
        val validFt = buf.map { it.frameTimeMs }.filter { it > 0 }
        val avgFt = if (validFt.isNotEmpty()) validFt.average().toFloat() else 0f
        val cpuVals = buf.mapNotNull { it.cpuPercentage }
        val avgCpu = if (cpuVals.isNotEmpty()) cpuVals.average().toFloat() else 0f
        val peakRam = buf.maxOfOrNull { it.ramUsedGb } ?: endSnap.ramUsedGb
        val totalRam = buf.lastOrNull()?.ramTotalGb ?: endSnap.ramTotalGb
        val temps = buf.map { maxOf(it.thermalCpuC, it.batteryTempC) }.filter { it > 0f }
        val avgTemp = if (temps.isNotEmpty()) temps.average().toFloat() else endSnap.batteryTempC
        val peakTemp = temps.maxOrNull() ?: endSnap.batteryTempC
        val batEnd = endSnap.batteryLevelPct
        val pings = buf.map { it.pingMs }.filter { it > 0 }
        val avgPing = if (pings.isNotEmpty()) pings.average().toInt() else endSnap.pingMs
        val rxKb = buf.sumOf { it.networkRxKbps.toLong() }
        val txKb = buf.sumOf { it.networkTxKbps.toLong() }

        val compressedSamples = downsample(buf, 120).map { s ->
            JSONObject().apply {
                put("t", s.timestampMs)
                put("fps", s.fps)
                put("ft", s.frameTimeMs)
                put("cpu", s.cpuPercentage ?: 0)
                put("mhz", s.cpuPeakMhz)
                put("gpu", s.gpu.usagePercent ?: 0)
                put("ram", s.ramUsedGb)
                put("cpuT", s.thermalCpuC)
                put("batT", s.batteryTempC)
                put("ping", s.pingMs)
            }
        }

        val entity = GamingSessionEntity(
            sessionId = snapId,
            gamePackage = pkg,
            gameName = name,
            modeKey = mode,
            startTimeMs = start,
            endTimeMs = end,
            avgFps = avgFps,
            minFps = minFps,
            maxFps = maxFps,
            fpsStabilityPct = stabilityPct,
            avgFrameTimeMs = avgFt,
            avgCpuPct = avgCpu,
            peakRamUsedGb = peakRam,
            totalRamGb = totalRam,
            avgTempC = avgTemp,
            peakTempC = peakTemp,
            thermalWarningsCount = warns,
            batteryStartPct = batStart,
            batteryEndPct = batEnd,
            totalRxKb = rxKb,
            totalTxKb = txKb,
            avgPingMs = avgPing,
            operationsSummaryJson = JSONArray(ops).toString(),
            freezeEventsJson = JSONArray(freezes).toString(),
            samplesJson = JSONArray(compressedSamples).toString()
        )
        repository.saveSession(entity)
        entity
    }

    suspend fun exportSessionsCsv(): File = withContext(Dispatchers.IO) {
        val dir = File(appContext.filesDir, "gaming_exports").apply { mkdirs() }
        val fmt = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
        val file = File(dir, "arkitak_gaming_sessions_${fmt.format(System.currentTimeMillis())}.csv")
        val sessions = repository.getAllSessions()
        val timeFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

        BufferedWriter(OutputStreamWriter(FileOutputStream(file, false), Charsets.UTF_8)).use { w ->
            w.write("# ARKITAK Gaming & Performance Telemetry Export\n")
            w.write("# Device: ${Build.MANUFACTURER} ${Build.MODEL} | Android ${Build.VERSION.RELEASE}\n")
            w.write("# Includes FrameX-Android engine concepts (${FrameXAttribution.COPYRIGHT_LINE})\n")
            w.write("session_id,game_name,package,mode,start,end,avg_fps,min_fps,max_fps,stability_pct,avg_ft_ms,avg_cpu_pct,peak_ram_gb,avg_temp_c,peak_temp_c,thermal_warnings,bat_start,bat_end,avg_ping_ms\n")
            for (s in sessions) {
                w.write(
                    "${s.sessionId},\"${s.gameName.replace("\"", "'")}\",${s.gamePackage},${s.modeKey}," +
                        "${timeFmt.format(s.startTimeMs)},${timeFmt.format(s.endTimeMs)}," +
                        "${String.format(Locale.US, "%.1f", s.avgFps)},${s.minFps},${s.maxFps}," +
                        "${String.format(Locale.US, "%.1f", s.fpsStabilityPct)}," +
                        "${String.format(Locale.US, "%.1f", s.avgFrameTimeMs)}," +
                        "${String.format(Locale.US, "%.1f", s.avgCpuPct)}," +
                        "${String.format(Locale.US, "%.2f", s.peakRamUsedGb)}," +
                        "${String.format(Locale.US, "%.1f", s.avgTempC)}," +
                        "${String.format(Locale.US, "%.1f", s.peakTempC)}," +
                        "${s.thermalWarningsCount},${s.batteryStartPct},${s.batteryEndPct},${s.avgPingMs}\n"
                )
            }
        }
        file
    }

    suspend fun exportSessionsJson(): File = withContext(Dispatchers.IO) {
        val dir = File(appContext.filesDir, "gaming_exports").apply { mkdirs() }
        val fmt = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
        val file = File(dir, "arkitak_gaming_report_${fmt.format(System.currentTimeMillis())}.json")
        val sessions = repository.getAllSessions()
        val logs = repository.getRecentLogs(200)
        val thermal = repository.getThermalEvents(100)

        val root = JSONObject().apply {
            put("app", "ARKITAK")
            put("attribution", FrameXAttribution.COPYRIGHT_LINE)
            put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
            put("exportedAtMs", System.currentTimeMillis())
            put("sessions", JSONArray().apply {
                sessions.forEach { s ->
                    put(JSONObject().apply {
                        put("sessionId", s.sessionId)
                        put("gameName", s.gameName)
                        put("gamePackage", s.gamePackage)
                        put("mode", s.modeKey)
                        put("startTimeMs", s.startTimeMs)
                        put("endTimeMs", s.endTimeMs)
                        put("avgFps", s.avgFps)
                        put("fpsStabilityPct", s.fpsStabilityPct)
                        put("avgFrameTimeMs", s.avgFrameTimeMs)
                        put("avgCpuPct", s.avgCpuPct)
                        put("peakRamUsedGb", s.peakRamUsedGb)
                        put("avgTempC", s.avgTempC)
                        put("peakTempC", s.peakTempC)
                        put("thermalWarningsCount", s.thermalWarningsCount)
                        put("batteryStartPct", s.batteryStartPct)
                        put("batteryEndPct", s.batteryEndPct)
                        put("avgPingMs", s.avgPingMs)
                    })
                }
            })
            put("recentActivityCount", logs.size)
            put("thermalEventCount", thermal.size)
        }
        file.writeText(root.toString(2))
        file
    }

    companion object {
        private const val MAX_SAMPLES = 3600

        fun computeFpsStabilityPct(fpsValues: List<Int>): Float {
            if (fpsValues.size < 2) return if (fpsValues.isEmpty()) 0f else 100f
            val avg = fpsValues.average().toFloat().coerceAtLeast(1f)
            val meanAbsDev = fpsValues.map { abs(it - avg) }.average().toFloat()
            return ((1f - (meanAbsDev / avg)) * 100f).coerceIn(0f, 100f)
        }

        fun <T> downsample(list: List<T>, maxPoints: Int): List<T> {
            if (list.size <= maxPoints || maxPoints <= 0) return list
            val step = list.size.toFloat() / maxPoints
            val out = ArrayList<T>(maxPoints)
            var idx = 0f
            while (idx < list.size && out.size < maxPoints) {
                out.add(list[idx.toInt()])
                idx += step
            }
            return out
        }

        @Volatile
        private var instance: SessionLogger? = null

        fun getInstance(context: Context): SessionLogger =
            instance ?: synchronized(this) {
                instance ?: SessionLogger(context.applicationContext).also { instance = it }
            }
    }
}
