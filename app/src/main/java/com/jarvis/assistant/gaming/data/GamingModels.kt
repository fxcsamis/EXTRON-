package com.jarvis.assistant.gaming.data

enum class GamingRunMode(val key: String, val label: String, val bnLabel: String) {
    OFF("off", "Off", "বন্ধ"),
    GAMING("gaming", "Gaming Mode", "গেমিং মোড"),
    BALANCED("balanced", "Balanced Mode", "ব্যালেন্সড মোড"),
    COOLING("cooling", "Smart Cooling", "স্মার্ট কুলিং")
}

enum class OverlayLayoutMode(val key: String, val label: String, val bnLabel: String) {
    MINIMAL("minimal", "Minimal Pill", "মিনিমাল"),
    COMPACT("compact", "Compact Bar", "কমপ্যাক্ট"),
    EXPANDED("expanded", "Expanded HUD", "সম্পূর্ণ HUD")
}

enum class OverlayPresentationMode(val key: String, val label: String, val bnLabel: String) {
    SIMPLE("simple", "Simple HUD Overlay", "সিম্পল ওভারলে"),
    BUBBLE("bubble", "Ghost Bubble + Control Panel", "বাবল গেমিং প্যানেল")
}

enum class MetricModuleId(
    val id: String,
    val label: String,
    val shortLabel: String,
    val bnLabel: String
) {
    FPS("fps", "FPS", "FPS", "এফপিএস"),
    FRAME_TIME("frame_time", "Frame Time", "FT", "ফ্রেম টাইম"),
    CPU_USAGE("cpu_usage", "CPU Usage", "CPU%", "সিপিইউ লোড"),
    CPU_FREQ("cpu_freq", "CPU Freq", "MHz", "সিপিইউ স্পিড"),
    GPU_USAGE("gpu_usage", "GPU Monitor", "GPU", "জিপিইউ"),
    RAM_USAGE("ram_usage", "RAM Usage", "RAM", "র‍্যাম"),
    TEMPERATURE("temperature", "Temperatures", "TEMP", "তাপমাত্রা"),
    THERMAL_STATUS("thermal_status", "Thermal Status", "THM", "থার্মাল স্টেটাস"),
    BATTERY_LEVEL("battery_level", "Battery %", "BAT", "ব্যাটারি"),
    NETWORK_SPEED("network_speed", "Network Speed", "NET", "নেট স্পিড"),
    PING("ping", "Ping Latency", "PING", "পিং"),
    SESSION_TIMER("session_timer", "Session Timer", "TIME", "টাইমার")
}

enum class MetricReadStatus(val shortBadge: String, val explanation: String) {
    LOADING("Init", "Reading initial sample"),
    OK("Live", "Live hardware telemetry"),
    NO_SHIZUKU("No Shizuku", "Requires Shizuku or Root access for this metric"),
    PERMISSION_DENIED("Restricted", "Kernel/SELinux restricted on non-root firmware"),
    HARDWARE_UNSUPPORTED("Unsupported", "Not exposed by this device HAL/kernel"),
    EMPTY_OUTPUT("No Signal", "Command returned blank telemetry"),
    PARSE_FAILED("Unavailable", "Unrecognized OEM telemetry format"),
    NO_DATA("Idle", "Waiting for sample"),
    STALE("Cached", "Showing recent valid sample")
}

data class CpuClusterMetric(
    val policyId: Int,
    val label: String,
    val coreIndices: List<Int>,
    val currentMhz: Int,
    val maxMhz: Int,
    val usagePercent: Int?
)

data class RawThermalSensor(
    val name: String,
    val type: Int?,
    val valueC: Float,
    val category: String
)

data class GpuTelemetry(
    val modelName: String = "Unavailable",
    val usagePercent: Int? = null,
    val currentMhz: Int = 0,
    val maxMhz: Int = 0,
    val tempC: Float = 0f,
    val status: MetricReadStatus = MetricReadStatus.LOADING
)

data class ExternalCoolerState(
    val connectedHardwareName: String? = null,
    val manualCoolerAttached: Boolean = false,
    val thermalNote: String = "External physical cooler sensor not exposed by USB/BT HAL"
)

data class MetricsState(
    val timestampMs: Long = 0L,
    val fps: Int = 0,
    val frameTimeMs: Int = 0,
    val jankyFrames: Int = 0,
    val totalFrames: Int = 0,
    val fpsStatus: MetricReadStatus = MetricReadStatus.LOADING,
    val cpuPercentage: Int? = null,
    val cpuPeakMhz: Int = 0,
    val cpuClusterEffMhz: Int? = null,
    val cpuClusterPerfMhz: Int? = null,
    val cpuClusterUltraMhz: Int? = null,
    val cpuClusters: List<CpuClusterMetric> = emptyList(),
    val cpuStatus: MetricReadStatus = MetricReadStatus.LOADING,
    val gpu: GpuTelemetry = GpuTelemetry(),
    val ramUsedGb: Float = 0f,
    val ramTotalGb: Float = 0f,
    val ramAvailableMb: Long = 0L,
    val ramStatus: MetricReadStatus = MetricReadStatus.LOADING,
    val batteryTempC: Float = 0f,
    val batteryLevelPct: Int = -1,
    val isCharging: Boolean = false,
    val plugType: String = "none",
    val powerWatts: Float = 0f,
    val thermalCpuC: Float = 0f,
    val thermalGpuC: Float = 0f,
    val thermalNpuC: Float = 0f,
    val thermalSkinC: Float = 0f,
    val thermalStatusCode: Int = 0,
    val isThrottling: Boolean = false,
    val thermalStatusLabel: String = "OK",
    val thermalReadStatus: MetricReadStatus = MetricReadStatus.LOADING,
    val rawSensors: List<RawThermalSensor> = emptyList(),
    val networkRxKbps: Float = 0f,
    val networkTxKbps: Float = 0f,
    val pingMs: Int = -1,
    val pingTargetHost: String = "1.1.1.1",
    val sessionDurationSec: Long = 0L,
    val coolerState: ExternalCoolerState = ExternalCoolerState()
)

data class OverlayConfig(
    val enabled: Boolean = false,
    val layoutMode: OverlayLayoutMode = OverlayLayoutMode.COMPACT,
    val presentationMode: OverlayPresentationMode = OverlayPresentationMode.SIMPLE,
    val enabledModules: List<MetricModuleId> = MetricModuleId.entries.toList(),
    val targetedModules: Set<MetricModuleId> = emptySet(),
    val posX: Int = 32,
    val posY: Int = 140,
    val opacity: Float = 0.88f,
    val textScale: Float = 1.0f
) {
    fun effectiveModules(): List<MetricModuleId> =
        if (targetedModules.isNotEmpty()) enabledModules.filter { it in targetedModules }.ifEmpty { targetedModules.toList() }
        else enabledModules
}
