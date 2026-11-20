package com.jarvis.assistant.shizuku

import com.jarvis.assistant.shizuku.adb.AdbMdnsEndpoint
import com.jarvis.assistant.shizuku.adb.WirelessDebuggingStatus

/**
 * Exact 7-state Shizuku & Wireless ADB lifecycle state machine required by ARKITAK Advanced Access.
 *
 * CRITICAL INVARIANT: Pairing success transitions to [PAIRED] ONLY — never [CONNECTED].
 * [CONNECTED] is reached strictly after server initialization succeeds AND live Shizuku Binder
 * communication is verified (`Shizuku.pingBinder() == true`).
 */
enum class ShizukuConnectionState(val label: String) {
    NOT_CONNECTED("Not Connected"),
    PAIRING("Pairing"),
    PAIRED("Paired"),
    STARTING_SERVER("Starting Server"),
    CONNECTED("Connected"),
    CONNECTION_LOST("Connection Lost"),
    ERROR("Error");

    fun isConnected(): Boolean = this == CONNECTED
    fun isPairedOrHigher(): Boolean = this == PAIRED || this == STARTING_SERVER || this == CONNECTED
}

data class ShizukuStatusSnapshot(
    val state: ShizukuConnectionState = ShizukuConnectionState.NOT_CONNECTED,
    val statusDetail: String = "Tap Pair Device or Start Server to configure Advanced Access.",
    val lastError: String? = null,
    val wirelessDebugging: WirelessDebuggingStatus = WirelessDebuggingStatus(
        supportedOnDevice = true,
        developerOptionsEnabled = false,
        adbEnabled = false,
        wirelessDebuggingEnabled = false
    ),
    val pairingEndpoint: AdbMdnsEndpoint? = null,
    val connectEndpoint: AdbMdnsEndpoint? = null,
    val serverUid: Int = -1,
    val serverVersion: Int = -1,
    val serverMode: String = "none",
    val binderAlive: Boolean = false,
    val selfPermissionGranted: Boolean = false,
    val hasPairedBefore: Boolean = false
)
