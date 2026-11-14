package com.jarvis.assistant.admin

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import java.net.Inet4Address

sealed class WifiIpResult {
    data class Connected(val ipv4: String) : WifiIpResult()
    data class Unavailable(val reason: String) : WifiIpResult()
}

/**
 * Resolves the device's local Wi-Fi IPv4 address for binding the provisioning APK server.
 * Refuses mobile data / cellular-only connections cleanly with an actionable message.
 */
object WifiIpResolver {

    fun resolveLocalWifiIpv4(ctx: Context): WifiIpResult {
        val app = ctx.applicationContext
        val wifi = app.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        if (wifi != null && !wifi.isWifiEnabled) {
            return WifiIpResult.Unavailable(
                "Wi-Fi is turned off. Connect this phone to the same Wi-Fi network as the factory-reset device before generating the QR code."
            )
        }

        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (cm != null) {
            val active = cm.activeNetwork
            val caps = active?.let { cm.getNetworkCapabilities(it) }
            if (caps != null && !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                return WifiIpResult.Unavailable(
                    "Phone is currently on mobile data or a non-Wi-Fi network. Connect to Wi-Fi first so the reset device on the same Wi-Fi can reach this local server."
                )
            }
            if (active != null && caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
                val linkProps = cm.getLinkProperties(active)
                val v4 = linkProps?.linkAddresses
                    ?.mapNotNull { it.address as? Inet4Address }
                    ?.firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
                    ?.hostAddress
                if (!v4.isNullOrBlank()) {
                    return WifiIpResult.Connected(v4)
                }
            }
        }

        @Suppress("DEPRECATION")
        val legacyIp = wifi?.connectionInfo?.ipAddress ?: 0
        val formatted = DeviceOwnerPolicy.formatIpv4FromWifiInt(legacyIp)
        if (!formatted.isNullOrBlank()) {
            return WifiIpResult.Connected(formatted)
        }

        return WifiIpResult.Unavailable(
            "No active Wi-Fi IPv4 address detected. Connect to a Wi-Fi network (not cellular data) and try again."
        )
    }
}
