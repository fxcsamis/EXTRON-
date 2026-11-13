package com.jarvis.assistant.terminal

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.Inet4Address

/** Reads the phone's Wi-Fi (or Ethernet) network through Android's own API, so no root or special permission is needed. */
object NetworkInfoHelper {

    data class WifiNet(
        val ip: String,
        val prefix: Int,
        /** Network to scan, e.g. 192.168.1.0/24 (never larger than a /24). */
        val cidr: String,
        val gateway: String?,
        val iface: String?,
        val dns: List<String>
    )

    fun wifi(ctx: Context): WifiNet? {
        return try {
            val cm = ctx.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val net = cm.activeNetwork ?: return null
            val caps = cm.getNetworkCapabilities(net) ?: return null
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
                return null
            }
            val lp = cm.getLinkProperties(net) ?: return null
            val la = lp.linkAddresses.firstOrNull { it.address is Inet4Address } ?: return null
            val ip = la.address.hostAddress ?: return null
            val prefix = la.prefixLength
            val scanPrefix = if (prefix < 24) 24 else prefix
            val cidr = networkCidr(la.address.address, scanPrefix)
            val gateway = lp.routes.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }?.gateway?.hostAddress
            WifiNet(ip, prefix, cidr, gateway, lp.interfaceName, lp.dnsServers.mapNotNull { it.hostAddress })
        } catch (_: Exception) {
            null
        }
    }

    /** Network address with prefix for an IPv4 address, e.g. (192.168.1.57, 24) -> "192.168.1.0/24". */
    internal fun networkCidr(addr: ByteArray, prefix: Int): String {
        val v = ((addr[0].toLong() and 0xFF) shl 24) or
            ((addr[1].toLong() and 0xFF) shl 16) or
            ((addr[2].toLong() and 0xFF) shl 8) or
            (addr[3].toLong() and 0xFF)
        val mask = if (prefix <= 0) 0L else (0xFFFFFFFFL shl (32 - prefix)) and 0xFFFFFFFFL
        val n = v and mask
        return "${(n shr 24) and 0xFF}.${(n shr 16) and 0xFF}.${(n shr 8) and 0xFF}.${n and 0xFF}/$prefix"
    }
}
