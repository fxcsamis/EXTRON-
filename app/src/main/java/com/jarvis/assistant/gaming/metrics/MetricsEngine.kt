package com.jarvis.assistant.gaming.metrics

import android.app.ActivityManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbManager
import android.net.TrafficStats
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import com.jarvis.assistant.gaming.data.ExternalCoolerState
import com.jarvis.assistant.gaming.data.GamingPreferencesStore
import com.jarvis.assistant.gaming.data.GpuTelemetry
import com.jarvis.assistant.gaming.data.MetricReadStatus
import com.jarvis.assistant.gaming.data.MetricsState
import com.jarvis.assistant.gaming.privilege.PrivilegeBridge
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
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Unified Performance & Telemetry Engine adapted from FrameX-Android (`MetricsEngine.kt`, MIT).
 * Collects real device metrics with explicit `MetricReadStatus` per subsystem — never invents data.
 */
class MetricsEngine(private val context: Context) {

    private val appContext = context.applicationContext
    private val privilegeBridge = PrivilegeBridge.getInstance(appContext)
    private val prefsStore = GamingPreferencesStore.getInstance(appContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow(MetricsState())
    val state: StateFlow<MetricsState> = _state.asStateFlow()

    private val _history = MutableStateFlow<List<MetricsState>>(emptyList())
    val history: StateFlow<List<MetricsState>> = _history.asStateFlow()

    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    private var pollJob: Job? = null
    private var prevCpuTimes: Map<Int, CpuTimes> = emptyMap()
    private var prevRxBytes = -1L
    private var prevTxBytes = -1L
    private var prevNetTimeMs = 0L
    private var surfaceFlingerInitialized = false
    private var lastValidFps = 0
    private var sessionStartMs = 0L
    private var lastPingMs = -1
    private var lastPingCheckMs = 0L

    private val historyLock = Any()
    private val historyBuf = ArrayDeque<MetricsState>(MAX_HISTORY)

    fun start(sessionStartOverrideMs: Long? = null) {
        if (sessionStartOverrideMs != null) sessionStartMs = sessionStartOverrideMs
        else if (sessionStartMs == 0L) sessionStartMs = System.currentTimeMillis()
        if (_isRunning.compareAndSet(false, true)) {
            pollJob = scope.launch {
                while (isActive && _isRunning.value) {
                    val sample = collectOnceInternal()
                    _state.value = sample
                    synchronized(historyLock) {
                        if (historyBuf.size >= MAX_HISTORY) historyBuf.removeFirst()
                        historyBuf.addLast(sample)
                        _history.value = historyBuf.toList()
                    }
                    delay(1_000L)
                }
            }
        }
    }

    fun stop() {
        _isRunning.value = false
        pollJob?.cancel()
        pollJob = null
        surfaceFlingerInitialized = false
    }

    fun resetSessionTimer(startMs: Long = System.currentTimeMillis()) {
        sessionStartMs = startMs
    }

    fun clearHistory() {
        synchronized(historyLock) {
            historyBuf.clear()
            _history.value = emptyList()
        }
    }

    suspend fun sampleNow(): MetricsState {
        val sample = collectOnceInternal()
        _state.value = sample
        return sample
    }

    private suspend fun collectOnceInternal(): MetricsState {
        val now = System.currentTimeMillis()
        val privileged = privilegeBridge.hasPrivilegedShell()

        val fpsRead = readFps(privileged)
        val cpuRead = readCpu(privileged)
        val gpuRead = readGpu(privileged)
        val ramRead = readRam()
        val batRead = readBattery()
        val thermalRead = readThermal(privileged, batRead.tempC)
        val netRead = readNetwork(now)
        val ping = readPingIfDue(now)
        val cooler = probeCoolerAccessory()

        val durSec = if (sessionStartMs > 0L) ((now - sessionStartMs) / 1000L).coerceAtLeast(0L) else 0L
        val statusLabel = ThermalStatusLabeler.buildLabel(
            status = thermalRead.statusCode,
            isThrottling = thermalRead.isThrottling,
            cpuTempC = thermalRead.cpuC,
            skinTempC = thermalRead.skinC,
            batteryTempC = batRead.tempC
        )

        return MetricsState(
            timestampMs = now,
            fps = fpsRead.fps,
            frameTimeMs = fpsRead.frameTimeMs,
            jankyFrames = fpsRead.jankyFrames,
            totalFrames = fpsRead.totalFrames,
            fpsStatus = fpsRead.status,
            cpuPercentage = cpuRead.totalUsagePercent,
            cpuPeakMhz = cpuRead.peakMhz,
            cpuClusterEffMhz = cpuRead.effMhz,
            cpuClusterPerfMhz = cpuRead.perfMhz,
            cpuClusterUltraMhz = cpuRead.ultraMhz,
            cpuClusters = cpuRead.clusters,
            cpuStatus = cpuRead.readStatus,
            gpu = gpuRead.copy(
                tempC = if (gpuRead.tempC > 0f) gpuRead.tempC else thermalRead.gpuC
            ),
            ramUsedGb = ramRead.usedGb,
            ramTotalGb = ramRead.totalGb,
            ramAvailableMb = ramRead.availMb,
            ramStatus = ramRead.status,
            batteryTempC = batRead.tempC,
            batteryLevelPct = batRead.pct,
            isCharging = batRead.charging,
            plugType = batRead.plugType,
            powerWatts = batRead.watts,
            thermalCpuC = thermalRead.cpuC,
            thermalGpuC = thermalRead.gpuC,
            thermalNpuC = thermalRead.npuC,
            thermalSkinC = thermalRead.skinC,
            thermalStatusCode = thermalRead.statusCode,
            isThrottling = thermalRead.isThrottling,
            thermalStatusLabel = statusLabel,
            thermalReadStatus = thermalRead.status,
            rawSensors = thermalRead.rawSensors,
            networkRxKbps = netRead.first,
            networkTxKbps = netRead.second,
            pingMs = ping,
            sessionDurationSec = durSec,
            coolerState = cooler
        )
    }

    private data class FpsSample(
        val fps: Int,
        val frameTimeMs: Int,
        val jankyFrames: Int,
        val totalFrames: Int,
        val status: MetricReadStatus
    )

    private suspend fun readFps(privileged: Boolean): FpsSample {
        if (!privileged) {
            surfaceFlingerInitialized = false
            lastValidFps = 0
            return FpsSample(0, 0, 0, 0, MetricReadStatus.NO_SHIZUKU)
        }
        return try {
            if (!surfaceFlingerInitialized) {
                privilegeBridge.exec("dumpsys SurfaceFlinger --timestats -clear -enable", 3_000L)
                surfaceFlingerInitialized = true
                FpsSample(lastValidFps, if (lastValidFps > 0) 1000 / lastValidFps else 0, 0, 0, MetricReadStatus.LOADING)
            } else {
                val out = privilegeBridge.execText("dumpsys SurfaceFlinger --timestats -dump", 3_000L)
                if (out.isBlank()) {
                    return FpsSample(lastValidFps, 0, 0, 0, MetricReadStatus.EMPTY_OUTPUT)
                }
                if (out.contains("Permission Denial", ignoreCase = true)) {
                    return FpsSample(0, 0, 0, 0, MetricReadStatus.PERMISSION_DENIED)
                }
                val parsedFps = FPS_REGEX.find(out)?.groupValues?.getOrNull(1)?.toFloatOrNull()?.roundToInt() ?: 0
                val janky = JANKY_REGEX.find(out)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
                val total = TOTAL_FRAMES_REGEX.find(out)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
                if (parsedFps > 0) lastValidFps = parsedFps
                val ftMs = if (lastValidFps > 0) {
                    val base = 1000f / lastValidFps.coerceAtLeast(1)
                    if (janky > 0) (base * (1f + janky.coerceAtMost(10) * 0.35f)).roundToInt().coerceAtMost(250)
                    else base.roundToInt()
                } else 0
                if (System.currentTimeMillis() % 4_000L < 1_000L) {
                    privilegeBridge.exec("dumpsys SurfaceFlinger --timestats -clear -enable", 2_000L)
                }
                val st = if (parsedFps > 0 || total > 0) MetricReadStatus.OK else MetricReadStatus.NO_DATA
                FpsSample(lastValidFps, ftMs, janky, total, st)
            }
        } catch (_: Exception) {
            FpsSample(lastValidFps, 0, 0, 0, MetricReadStatus.PARSE_FAILED)
        }
    }

    private suspend fun readCpu(privileged: Boolean): CpuTelemetrySnapshot {
        val coreCount = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        if (privileged) {
            val out = privilegeBridge.execText(CpuTopologyParser.BATCH_CPU_SCRIPT, 2_500L)
            if (out.isNotBlank()) {
                val (snap, nextTimes) = CpuTopologyParser.parseBatchScriptOutput(out, prevCpuTimes, coreCount)
                prevCpuTimes = nextTimes
                if (snap.readStatus == MetricReadStatus.OK) return snap
            }
        }
        val (directSnap, nextTimes) = CpuTopologyParser.readDirectProcFallback(prevCpuTimes, coreCount, privileged)
        prevCpuTimes = nextTimes
        return directSnap
    }

    private suspend fun readGpu(privileged: Boolean): GpuTelemetry {
        // 1. Direct sysfs probe (works on some devices) or privileged shell probe for Adreno KGSL / Mali
        val directKgslBusy = readFileTrim("/sys/class/kgsl/kgsl-3d0/gpu_busy_percentage")
        val directKgslClk = readFileTrim("/sys/class/kgsl/kgsl-3d0/clock_mhz")
        if (directKgslBusy.isNotEmpty() || directKgslClk.isNotEmpty()) {
            val pct = directKgslBusy.replace("%", "").trim().toIntOrNull()
            val mhz = directKgslClk.toIntOrNull() ?: 0
            return GpuTelemetry("Qualcomm Adreno", pct, mhz, 0, 0f, MetricReadStatus.OK)
        }

        if (!privileged) {
            return GpuTelemetry(
                modelName = Build.HARDWARE,
                status = MetricReadStatus.NO_SHIZUKU
            )
        }

        val script =
            "if [ -d /sys/class/kgsl/kgsl-3d0 ]; then " +
                "echo 'TYPE:KGSL'; " +
                "echo \"busy:\$(cat /sys/class/kgsl/kgsl-3d0/gpu_busy_percentage 2>/dev/null)\"; " +
                "echo \"cur:\$(cat /sys/class/kgsl/kgsl-3d0/gpuclk 2>/dev/null)\"; " +
                "echo \"max:\$(cat /sys/class/kgsl/kgsl-3d0/max_gpuclk 2>/dev/null)\"; " +
                "else " +
                "mali=\$(ls -d /sys/class/misc/mali0 /sys/devices/platform/*.mali/devfreq/* 2>/dev/null | head -n 1); " +
                "if [ -n \"\$mali\" ]; then " +
                "echo 'TYPE:MALI'; " +
                "echo \"load:\$(cat \$mali/utilization \$mali/load 2>/dev/null | head -n 1)\"; " +
                "echo \"cur:\$(cat \$mali/cur_freq 2>/dev/null)\"; " +
                "echo \"max:\$(cat \$mali/max_freq 2>/dev/null)\"; " +
                "else echo 'TYPE:NONE'; fi; fi"
        val out = privilegeBridge.execText(script, 2_500L)
        if (out.isBlank()) return GpuTelemetry(Build.HARDWARE, status = MetricReadStatus.EMPTY_OUTPUT)
        if (out.contains("TYPE:NONE")) {
            return GpuTelemetry(Build.HARDWARE, status = MetricReadStatus.HARDWARE_UNSUPPORTED)
        }
        var busy: Int? = null
        var curMhz = 0
        var maxMhz = 0
        val model = if (out.contains("TYPE:KGSL")) "Qualcomm Adreno" else "ARM Mali GPU"
        for (line in out.lineSequence()) {
            val t = line.trim()
            when {
                t.startsWith("busy:") -> busy = t.substringAfter("busy:").replace("%", "").trim().toIntOrNull()?.coerceIn(0, 100)
                t.startsWith("load:") -> busy = t.substringAfter("load:").trim().split(' ', '@').firstOrNull()?.toIntOrNull()?.coerceIn(0, 100)
                t.startsWith("cur:") -> {
                    val hz = t.substringAfter("cur:").trim().toLongOrNull() ?: 0L
                    curMhz = (hz / 1_000_000L).toInt()
                }
                t.startsWith("max:") -> {
                    val hz = t.substringAfter("max:").trim().toLongOrNull() ?: 0L
                    maxMhz = (hz / 1_000_000L).toInt()
                }
            }
        }
        val st = if (busy != null || curMhz > 0) MetricReadStatus.OK else MetricReadStatus.HARDWARE_UNSUPPORTED
        return GpuTelemetry(model, busy, curMhz, maxMhz, 0f, st)
    }

    private data class RamSample(val usedGb: Float, val totalGb: Float, val availMb: Long, val status: MetricReadStatus)

    private fun readRam(): RamSample = try {
        val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        val total = mi.totalMem.toFloat() / BYTES_PER_GB
        val avail = mi.availMem.toFloat() / BYTES_PER_GB
        val used = (total - avail).coerceAtLeast(0f)
        RamSample(used, total, mi.availMem / (1024L * 1024L), MetricReadStatus.OK)
    } catch (_: Exception) {
        RamSample(0f, 0f, 0L, MetricReadStatus.PARSE_FAILED)
    }

    private data class BatterySample(
        val pct: Int,
        val tempC: Float,
        val charging: Boolean,
        val plugType: String,
        val watts: Float
    )

    private fun readBattery(): BatterySample {
        val intent = appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val pct = if (level >= 0 && scale > 0) (level * 100 / scale) else -1
        val rawTemp = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1) ?: -1
        val tempC = if (rawTemp > 0) rawTemp / 10f else 0f
        val voltageMv = intent?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1) ?: -1
        val plugged = intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val plugType = when {
            (plugged and BatteryManager.BATTERY_PLUGGED_AC) != 0 -> "AC"
            (plugged and BatteryManager.BATTERY_PLUGGED_USB) != 0 -> "USB"
            (plugged and BatteryManager.BATTERY_PLUGGED_WIRELESS) != 0 -> "Wireless"
            else -> "none"
        }
        val currentMa = try {
            val bm = appContext.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            val raw = abs(bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW))
            if (raw > 20_000) raw / 1000f else raw.toFloat()
        } catch (_: Exception) {
            0f
        }
        val watts = if (voltageMv > 0 && currentMa > 0f) (voltageMv / 1000f) * (currentMa / 1000f) else 0f
        return BatterySample(pct, tempC, plugged != 0, plugType, watts)
    }

    private data class ThermalSample(
        val cpuC: Float,
        val gpuC: Float,
        val npuC: Float,
        val skinC: Float,
        val statusCode: Int,
        val isThrottling: Boolean,
        val status: MetricReadStatus,
        val rawSensors: List<com.jarvis.assistant.gaming.data.RawThermalSensor>
    )

    private suspend fun readThermal(privileged: Boolean, batTempC: Float): ThermalSample {
        val apiStatus = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                (appContext.getSystemService(Context.POWER_SERVICE) as PowerManager).currentThermalStatus
            } catch (_: Exception) {
                0
            }
        } else 0

        if (privileged) {
            val dump = privilegeBridge.execText("dumpsys thermalservice 2>/dev/null", 3_000L)
            val parsed = ThermalServiceParser.parse(dump)
            if (parsed != null && parsed.hasAnySensor) {
                return ThermalSample(
                    cpuC = parsed.cpuC ?: 0f,
                    gpuC = parsed.gpuC ?: 0f,
                    npuC = parsed.npuC ?: 0f,
                    skinC = parsed.skinC ?: 0f,
                    statusCode = maxOf(apiStatus, parsed.thermalStatus),
                    isThrottling = parsed.isCpuThrottling || apiStatus >= 3,
                    status = MetricReadStatus.OK,
                    rawSensors = parsed.toModelSensors()
                )
            }
        }

        // Fallback: try readable sysfs thermal zones (zero shell needed where vendor allows)
        val sysZones = readLocalThermalZones()
        val parsedZones = if (sysZones.isNotBlank()) ThermalServiceParser.parse(sysZones) else null
        return ThermalSample(
            cpuC = parsedZones?.cpuC ?: 0f,
            gpuC = parsedZones?.gpuC ?: 0f,
            npuC = parsedZones?.npuC ?: 0f,
            skinC = parsedZones?.skinC ?: 0f,
            statusCode = apiStatus,
            isThrottling = apiStatus >= 3,
            status = when {
                parsedZones?.hasAnySensor == true -> MetricReadStatus.OK
                batTempC > 0f && !privileged -> MetricReadStatus.NO_SHIZUKU
                batTempC > 0f -> MetricReadStatus.HARDWARE_UNSUPPORTED
                else -> MetricReadStatus.NO_DATA
            },
            rawSensors = parsedZones?.toModelSensors().orEmpty()
        )
    }

    private fun readLocalThermalZones(): String = buildString {
        try {
            val base = File("/sys/class/thermal")
            if (base.exists() && base.canRead()) {
                base.listFiles()?.take(32)?.forEach { dir ->
                    if (dir.name.startsWith("thermal_zone")) {
                        val t = readFileTrim(File(dir, "type"))
                        val v = readFileTrim(File(dir, "temp"))
                        if (t.isNotEmpty() && v.isNotEmpty()) append(t).append(": ").append(v).append('\n')
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun readNetwork(nowMs: Long): Pair<Float, Float> {
        val rx = TrafficStats.getTotalRxBytes()
        val tx = TrafficStats.getTotalTxBytes()
        if (rx == TrafficStats.UNSUPPORTED.toLong() || tx == TrafficStats.UNSUPPORTED.toLong()) {
            return 0f to 0f
        }
        val out = if (prevRxBytes >= 0 && prevTxBytes >= 0 && nowMs > prevNetTimeMs) {
            val dtSec = ((nowMs - prevNetTimeMs) / 1000f).coerceAtLeast(0.25f)
            val rxKbps = (((rx - prevRxBytes).coerceAtLeast(0L)) / 1024f) / dtSec
            val txKbps = (((tx - prevTxBytes).coerceAtLeast(0L)) / 1024f) / dtSec
            rxKbps to txKbps
        } else 0f to 0f
        prevRxBytes = rx
        prevTxBytes = tx
        prevNetTimeMs = nowMs
        return out
    }

    private fun readPingIfDue(nowMs: Long): Int {
        if (nowMs - lastPingCheckMs < 4_000L && lastPingMs >= 0) return lastPingMs
        lastPingCheckMs = nowMs
        // Measure real RTT via ICMP ping or fast TCP connect to 1.1.1.1:443
        val ping = measureIcmpPing("1.1.1.1") ?: measureTcpPing("1.1.1.1", 443)
        if (ping >= 0) lastPingMs = ping
        return lastPingMs
    }

    private fun measureIcmpPing(host: String): Int? = try {
        val p = ProcessBuilder("ping", "-c", "1", "-w", "2", host).redirectErrorStream(true).start()
        if (!p.waitFor(2_200L, TimeUnit.MILLISECONDS)) {
            p.destroyForcibly()
            null
        } else {
            val out = p.inputStream.bufferedReader().readText()
            PING_TIME_REGEX.find(out)?.groupValues?.getOrNull(1)?.toFloatOrNull()?.roundToInt()
        }
    } catch (_: Exception) {
        null
    }

    private fun measureTcpPing(host: String, port: Int): Int {
        val start = System.nanoTime()
        return try {
            Socket().use { s ->
                s.connect(InetSocketAddress(host, port), 1_500)
            }
            ((System.nanoTime() - start) / 1_000_000L).toInt().coerceAtLeast(1)
        } catch (_: Exception) {
            -1
        }
    }

    private fun probeCoolerAccessory(): ExternalCoolerState {
        val manual = prefsStore.manualCoolerAttached.value
        var detectedName: String? = null
        try {
            val um = appContext.getSystemService(Context.USB_SERVICE) as? UsbManager
            val usbHit = um?.deviceList?.values?.firstOrNull { dev ->
                val txt = "${dev.productName.orEmpty()} ${dev.manufacturerName.orEmpty()}".lowercase()
                txt.contains("cool") || txt.contains("fan") || txt.contains("peltier") ||
                    txt.contains("rog") || txt.contains("blackshark") || txt.contains("redmagic") || txt.contains("flydigi")
            }
            if (usbHit != null) {
                detectedName = "${usbHit.manufacturerName.orEmpty()} ${usbHit.productName.orEmpty()}".trim()
            }
        } catch (_: Exception) {}

        if (detectedName == null) {
            try {
                val hasBtPerm = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                    appContext.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
                if (hasBtPerm) {
                    val bm = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
                    val adapter: BluetoothAdapter? = bm?.adapter
                    @Suppress("MissingPermission")
                    val btDevice: BluetoothDevice? = adapter?.bondedDevices?.firstOrNull { d ->
                        val n = (d.name ?: "").lowercase()
                        n.contains("cool") || n.contains("fan") || n.contains("black shark") || n.contains("funcooler") || n.contains("plextone")
                    }
                    if (btDevice != null) {
                        @Suppress("MissingPermission")
                        detectedName = btDevice.name
                    }
                }
            } catch (_: Exception) {}
        }

        val note = when {
            detectedName != null -> "External cooling accessory detected: $detectedName"
            manual -> "External cooler marked attached by owner (hardware RPM/temp sensor not exposed by USB/BT HAL)"
            else -> "No external USB/BT cooling fan detected"
        }
        return ExternalCoolerState(detectedName, manual, note)
    }

    private fun readFileTrim(path: String): String = readFileTrim(File(path))

    private fun readFileTrim(file: File): String = try {
        if (file.exists() && file.canRead()) file.readText().trim() else ""
    } catch (_: Exception) { "" }

    companion object {
        private const val MAX_HISTORY = 1800
        private const val BYTES_PER_GB = 1073741824f
        private val FPS_REGEX = Regex("averageFPS\\s*=\\s*([0-9.]+)")
        private val JANKY_REGEX = Regex("missedFrames\\s*=\\s*([0-9]+)")
        private val TOTAL_FRAMES_REGEX = Regex("totalFrames\\s*=\\s*([0-9]+)")
        private val PING_TIME_REGEX = Regex("time=([0-9.]+)\\s*ms")

        @Volatile
        private var instance: MetricsEngine? = null

        fun getInstance(context: Context): MetricsEngine =
            instance ?: synchronized(this) {
                instance ?: MetricsEngine(context.applicationContext).also { instance = it }
            }
    }
}
