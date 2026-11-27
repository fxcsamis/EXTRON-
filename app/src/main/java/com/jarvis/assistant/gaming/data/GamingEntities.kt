package com.jarvis.assistant.gaming.data

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "game_profiles")
data class GameProfileEntity(
    @PrimaryKey val packageName: String,
    val displayName: String,
    val preferredMode: String = GamingRunMode.GAMING.key,
    val targetRefreshRateHz: Int = 90,
    val cleanRamOnLaunch: Boolean = true,
    val autoDnd: Boolean = true,
    val autoFreezeEnabled: Boolean = true,
    val frozenPackagesCsv: String = "",
    val includePhoneFreezeOverride: Boolean = false,
    val autoGestureLock: Boolean = false,
    val overlayPresentation: String = OverlayPresentationMode.SIMPLE.key,
    val performanceGovernorBoost: Boolean = true,
    val networkPriorityBoost: Boolean = true,
    val updatedAtMs: Long = System.currentTimeMillis()
) {
    fun freezePackageList(): List<String> =
        frozenPackagesCsv.split(',').map { it.trim() }.filter { it.isNotEmpty() }
}

@Entity(
    tableName = "gaming_sessions",
    indices = [Index("startTimeMs"), Index("gamePackage")]
)
data class GamingSessionEntity(
    @PrimaryKey val sessionId: String,
    val gamePackage: String,
    val gameName: String,
    val modeKey: String,
    val startTimeMs: Long,
    val endTimeMs: Long,
    val avgFps: Float,
    val minFps: Int,
    val maxFps: Int,
    val fpsStabilityPct: Float,
    val avgFrameTimeMs: Float,
    val avgCpuPct: Float,
    val peakRamUsedGb: Float,
    val totalRamGb: Float,
    val avgTempC: Float,
    val peakTempC: Float,
    val thermalWarningsCount: Int,
    val batteryStartPct: Int,
    val batteryEndPct: Int,
    val totalRxKb: Long,
    val totalTxKb: Long,
    val avgPingMs: Int,
    val operationsSummaryJson: String,
    val freezeEventsJson: String,
    val samplesJson: String
)

@Entity(
    tableName = "gaming_activity_logs",
    indices = [Index("timestampMs"), Index("category")]
)
data class ActivityLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val timestampMs: Long = System.currentTimeMillis(),
    val category: String, // COMMAND, FREEZE, THERMAL, GAMING, RESTORE, SYSTEM
    val title: String,
    val detail: String,
    val success: Boolean,
    val privilegeMode: String
)

@Entity(
    tableName = "thermal_events",
    indices = [Index("timestampMs")]
)
data class ThermalEventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val timestampMs: Long = System.currentTimeMillis(),
    val level: String,
    val cpuTempC: Float,
    val gpuTempC: Float,
    val batteryTempC: Float,
    val skinTempC: Float,
    val thermalStatusCode: Int,
    val throttlingDetected: Boolean,
    val actionTaken: String,
    val activePackage: String?
)

@Entity(tableName = "frozen_app_states")
data class FrozenAppStateEntity(
    @PrimaryKey val packageName: String,
    val displayName: String,
    val frozenAtMs: Long,
    val status: String, // FROZEN, PROTECTED, UNSUPPORTED, RESTORED
    val reason: String,
    val appliedVia: String
)
