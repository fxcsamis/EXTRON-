package com.jarvis.assistant.shizuku.adb

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import java.io.IOException
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket

data class AdbMdnsEndpoint(
    val host: String,
    val port: Int,
    val serviceName: String
)

/**
 * Discovers Wireless ADB pairing (`_adb-tls-pairing._tcp`) and connect (`_adb-tls-connect._tcp`)
 * services advertised by Android 11+ adbd via NsdManager mDNS.
 */
@RequiresApi(Build.VERSION_CODES.R)
class AdbMdns(
    context: Context,
    private val serviceType: String,
    private val onEndpointChanged: (AdbMdnsEndpoint?) -> Unit
) {
    private var registered = false
    private var running = false
    private var currentServiceName: String? = null
    private val listener = DiscoveryListener(this)
    private val nsdManager: NsdManager? = context.getSystemService(NsdManager::class.java)

    fun start() {
        if (running) return
        running = true
        val mgr = nsdManager ?: return
        if (!registered) {
            try {
                mgr.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener)
            } catch (t: Throwable) {
                Log.w(TAG, "discoverServices($serviceType) failed: ${t.message}")
                running = false
            }
        }
    }

    fun stop() {
        if (!running) return
        running = false
        val mgr = nsdManager ?: return
        if (registered) {
            try {
                mgr.stopServiceDiscovery(listener)
            } catch (t: Throwable) {
                Log.w(TAG, "stopServiceDiscovery($serviceType) failed: ${t.message}")
            }
        }
    }

    private fun onDiscoveryStart() {
        registered = true
        if (!running) {
            try {
                nsdManager?.stopServiceDiscovery(listener)
            } catch (t: Throwable) {
                Log.w(TAG, "Deferred stopServiceDiscovery($serviceType) failed: ${t.message}")
            }
        }
    }

    private fun onDiscoveryStop() {
        registered = false
    }

    private fun onServiceFound(info: NsdServiceInfo) {
        try {
            @Suppress("DEPRECATION")
            nsdManager?.resolveService(info, ResolveListener(this))
        } catch (t: Throwable) {
            Log.w(TAG, "resolveService failed: ${t.message}")
        }
    }

    private fun onServiceLost(info: NsdServiceInfo) {
        if (info.serviceName == currentServiceName) {
            currentServiceName = null
            onEndpointChanged(null)
        }
    }

    private fun onServiceResolved(resolvedService: NsdServiceInfo) {
        if (!running) return
        @Suppress("DEPRECATION")
        val resolvedHost = resolvedService.host?.hostAddress ?: return
        val port = resolvedService.port
        if (port <= 0) return

        val matchesLocalHost = try {
            NetworkInterface.getNetworkInterfaces()
                ?.asSequence()
                ?.any { iface ->
                    iface.inetAddresses?.asSequence()?.any { addr -> addr.hostAddress == resolvedHost } == true
                } == true || resolvedHost == "127.0.0.1"
        } catch (_: Throwable) {
            true
        }

        if (matchesLocalHost && (isPortBound("127.0.0.1", port) || isPortBound(resolvedHost, port))) {
            currentServiceName = resolvedService.serviceName
            onEndpointChanged(AdbMdnsEndpoint(resolvedHost, port, resolvedService.serviceName))
        }
    }

    private fun isPortBound(host: String, port: Int): Boolean = try {
        ServerSocket().use {
            it.bind(InetSocketAddress(host, port), 1)
            false
        }
    } catch (_: IOException) {
        true
    }

    internal class DiscoveryListener(private val adbMdns: AdbMdns) : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(serviceType: String) {
            Log.v(TAG, "onDiscoveryStarted: $serviceType")
            adbMdns.onDiscoveryStart()
        }

        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
            Log.v(TAG, "onStartDiscoveryFailed: $serviceType, $errorCode")
            adbMdns.running = false
            adbMdns.registered = false
        }

        override fun onDiscoveryStopped(serviceType: String) {
            Log.v(TAG, "onDiscoveryStopped: $serviceType")
            adbMdns.onDiscoveryStop()
        }

        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
            Log.v(TAG, "onStopDiscoveryFailed: $serviceType, $errorCode")
            adbMdns.registered = false
        }

        override fun onServiceFound(serviceInfo: NsdServiceInfo) {
            Log.v(TAG, "onServiceFound: ${serviceInfo.serviceName}")
            adbMdns.onServiceFound(serviceInfo)
        }

        override fun onServiceLost(serviceInfo: NsdServiceInfo) {
            Log.v(TAG, "onServiceLost: ${serviceInfo.serviceName}")
            adbMdns.onServiceLost(serviceInfo)
        }
    }

    internal class ResolveListener(private val adbMdns: AdbMdns) : NsdManager.ResolveListener {
        override fun onResolveFailed(nsdServiceInfo: NsdServiceInfo, errorCode: Int) {
            Log.v(TAG, "onResolveFailed: ${nsdServiceInfo.serviceName} code=$errorCode")
        }

        override fun onServiceResolved(nsdServiceInfo: NsdServiceInfo) {
            adbMdns.onServiceResolved(nsdServiceInfo)
        }
    }

    companion object {
        const val TLS_CONNECT = "_adb-tls-connect._tcp"
        const val TLS_PAIRING = "_adb-tls-pairing._tcp"
        private const val TAG = "AdbMdns"
    }
}
