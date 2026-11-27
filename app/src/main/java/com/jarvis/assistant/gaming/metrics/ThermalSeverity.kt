package com.jarvis.assistant.gaming.metrics

object ThermalThresholds {
    const val DEFAULT_CPU_WARM_C = 65f
    const val DEFAULT_CPU_HOT_C = 75f
    const val DEFAULT_CPU_CRIT_C = 85f
    const val DEFAULT_SKIN_WARM_C = 40f
    const val DEFAULT_SKIN_HOT_C = 43f
    const val DEFAULT_SKIN_CRIT_C = 48f
    const val DEFAULT_BAT_WARM_C = 39f
    const val DEFAULT_BAT_HOT_C = 43f
    const val DEFAULT_BAT_CRIT_C = 46f
}

enum class SensorTemperatureAdvisory(
    val shortLabel: String,
    val displayLabel: String,
    val bnLabel: String,
    val colorInt: Int
) {
    NOMINAL("OK", "Nominal", "স্বাভাবিক", 0xFF10B981.toInt()),
    ELEVATED("WARM", "Warm", "হালকা গরম", 0xFFF59E0B.toInt()),
    HIGH("HOT", "Hot", "অতিরিক্ত গরম", 0xFFEF4444.toInt()),
    EXTREME("CRIT", "Critical Heat", "বিপজ্জনক গরম", 0xFFDC2626.toInt());

    companion object {
        fun fromTemperatures(
            cpuTempC: Float,
            skinTempC: Float = 0f,
            batteryTempC: Float = 0f
        ): SensorTemperatureAdvisory = when {
            cpuTempC >= ThermalThresholds.DEFAULT_CPU_CRIT_C ||
                skinTempC >= ThermalThresholds.DEFAULT_SKIN_CRIT_C ||
                batteryTempC >= ThermalThresholds.DEFAULT_BAT_CRIT_C -> EXTREME
            cpuTempC >= ThermalThresholds.DEFAULT_CPU_HOT_C ||
                skinTempC >= ThermalThresholds.DEFAULT_SKIN_HOT_C ||
                batteryTempC >= ThermalThresholds.DEFAULT_BAT_HOT_C -> HIGH
            cpuTempC >= ThermalThresholds.DEFAULT_CPU_WARM_C ||
                skinTempC >= ThermalThresholds.DEFAULT_SKIN_WARM_C ||
                batteryTempC >= ThermalThresholds.DEFAULT_BAT_WARM_C -> ELEVATED
            else -> NOMINAL
        }
    }
}

object ThermalStatusLabeler {
    fun buildLabel(
        status: Int,
        isThrottling: Boolean,
        cpuTempC: Float,
        skinTempC: Float = 0f,
        batteryTempC: Float = 0f
    ): String {
        val isErroneousHighStatus = status >= 3 && cpuTempC > 0f && cpuTempC < 45f && skinTempC < 38f
        if (status > 0 && !isErroneousHighStatus) {
            return when (status) {
                1 -> "LGT"
                2 -> "WARM"
                3 -> "HOT"
                4 -> "CRIT"
                5, 6 -> "EMERG"
                else -> "THROT"
            }
        }
        if (isThrottling) return "THROT"
        return SensorTemperatureAdvisory.fromTemperatures(cpuTempC, skinTempC, batteryTempC).shortLabel
    }
}
