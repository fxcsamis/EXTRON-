/*
 * Adapted from AmniShield VpnBlockerService / DNS Filtering Engine
 * Copyright (C) Alhaq Studio / AmniShield Contributors — GPL-3.0
 */
package com.arkitak.guardian.website

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.app.NotificationCompat
import com.arkitak.guardian.core.GuardianAuditLogger
import com.arkitak.guardian.core.GuardianConstants
import com.arkitak.guardian.data.GuardianKeys
import com.arkitak.guardian.data.GuardianRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.Locale

/**
 * Pure Kotlin RFC-1035 DNS query parser & NXDOMAIN/sinkhole response builder.
 * Separated as a standalone object so it is deterministically testable in JVM unit tests.
 */
object DnsPacketCodec {

    data class DnsQuestion(
        val domain: String,
        val qType: Int,
        val qClass: Int,
        val questionEndOffset: Int
    )

    fun extractDnsQueryDomain(dnsPayload: ByteArray, length: Int = dnsPayload.size): DnsQuestion? {
        if (length < 12) return null
        val qdCount = ((dnsPayload[4].toInt() and 0xFF) shl 8) or (dnsPayload[5].toInt() and 0xFF)
        if (qdCount < 1) return null

        var offset = 12
        val labels = ArrayList<String>()
        while (offset < length) {
            val len = dnsPayload[offset].toInt() and 0xFF
            offset++
            if (len == 0) break
            if ((len and 0xC0) == 0xC0) return null // compressed pointer unexpected in first question
            if (offset + len > length) return null
            labels.add(String(dnsPayload, offset, len, Charsets.US_ASCII))
            offset += len
        }
        if (labels.isEmpty() || offset + 4 > length) return null
        val qType = ((dnsPayload[offset].toInt() and 0xFF) shl 8) or (dnsPayload[offset + 1].toInt() and 0xFF)
        val qClass = ((dnsPayload[offset + 2].toInt() and 0xFF) shl 8) or (dnsPayload[offset + 3].toInt() and 0xFF)
        return DnsQuestion(
            domain = labels.joinToString(".").lowercase(Locale.ROOT),
            qType = qType,
            qClass = qClass,
            questionEndOffset = offset + 4
        )
    }

    fun buildNxDomainResponse(queryPayload: ByteArray, length: Int = queryPayload.size): ByteArray {
        val respLen = length.coerceAtLeast(12)
        val resp = queryPayload.copyOf(respLen)
        // QR = 1 (response), preserve RD (bit 8), set RA = 1, RCODE = 3 (NXDOMAIN)
        resp[2] = ((resp[2].toInt() and 0x79) or 0x80).toByte()
        resp[3] = 0x83.toByte()
        // Zero ANCOUNT, NSCOUNT, ARCOUNT
        for (i in 6 until 12) resp[i] = 0
        return resp
    }

    fun isDomainBlocked(
        queryDomain: String,
        blockedDomains: Set<String>,
        allowlistedDomains: Set<String>
    ): Boolean {
        val clean = WebsiteBlockerDetector.extractHost(queryDomain)
        if (clean.isBlank() || !clean.contains('.')) return false
        if (WebsiteBlockerDetector.isDomainMatched(clean, allowlistedDomains) != null) return false
        return WebsiteBlockerDetector.isDomainMatched(clean, blockedDomains) != null
    }
}

class GuardianDnsVpnService : VpnService() {

    private var vpnInterface: ParcelFileDescriptor? = null
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var tunnelJob: Job? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopVpnInternal()
            stopSelf()
            return START_NOT_STICKY
        }
        startVpnInternal()
        return START_STICKY
    }

    private fun startVpnInternal() {
        if (vpnInterface != null) return
        startForegroundNotification()

        try {
            val builder = Builder()
                .setSession("Arkitak Guardian DNS Shield")
                .addAddress(LOCAL_TUN_IP, 32)
                .addDnsServer(LOCAL_DNS_IP)
                .addRoute(LOCAL_DNS_IP, 32)
                .setMtu(1500)

            runCatching { builder.addDisallowedApplication(packageName) }

            vpnInterface = builder.establish()
            if (vpnInterface == null) {
                Log.w(TAG, "VpnService.prepare() consent not granted; stopping.")
                _isRunning.value = false
                stopSelf()
                return
            }

            _isRunning.value = true
            serviceScope.launch {
                val dataStore = GuardianRepository.getInstance(applicationContext).dataStore
                _blockedQueriesToday.value = dataStore.getTodayCounter("dns_blocked_queries")
                dataStore.update {
                    it[GuardianKeys.DNS_VPN_ENABLED] = true
                }
            }
            tunnelJob = serviceScope.launch { runDnsPacketLoop() }
        } catch (t: Throwable) {
            Log.e(TAG, "Failed starting GuardianDnsVpnService: ${t.message}")
            stopVpnInternal()
            stopSelf()
        }
    }

    private fun runDnsPacketLoop() {
        val fd = vpnInterface ?: return
        val input = FileInputStream(fd.fileDescriptor)
        val output = FileOutputStream(fd.fileDescriptor)
        val packet = ByteArray(32767)
        val repo = GuardianRepository.getInstance(applicationContext)

        while (serviceScope.isActive && vpnInterface != null) {
            val len = try {
                input.read(packet)
            } catch (_: Throwable) {
                break
            }
            if (len <= 0) {
                try { Thread.sleep(10) } catch (_: InterruptedException) { break }
                continue
            }

            // Parse IPv4 UDP DNS queries only
            val version = (packet[0].toInt() ushr 4) and 0x0F
            if (version != 4 || len < 28) continue
            val ihl = (packet[0].toInt() and 0x0F) * 4
            if (ihl < 20 || len < ihl + 8) continue
            val protocol = packet[9].toInt() and 0xFF
            if (protocol != 17) continue // UDP

            val dstPort = ((packet[ihl + 2].toInt() and 0xFF) shl 8) or (packet[ihl + 3].toInt() and 0xFF)
            if (dstPort != 53) continue

            val udpLen = ((packet[ihl + 4].toInt() and 0xFF) shl 8) or (packet[ihl + 5].toInt() and 0xFF)
            val dnsOffset = ihl + 8
            val dnsLen = minOf(len - dnsOffset, udpLen - 8)
            if (dnsLen < 12) continue

            val dnsPayload = packet.copyOfRange(dnsOffset, dnsOffset + dnsLen)
            val question = DnsPacketCodec.extractDnsQueryDomain(dnsPayload, dnsLen)

            val snap = repo.dataStore.getHotSnapshot()
            val dnsResponse = if (question != null && snap.websiteBlockerEnabled) {
                val cleanHost = WebsiteBlockerDetector.extractHost(question.domain)
                val allowlisted = repo.getCachedAllowlistedDomains()
                val shouldBlock = cleanHost.isNotBlank() && cleanHost.contains('.') &&
                    WebsiteBlockerDetector.isDomainMatched(cleanHost, allowlisted) == null &&
                    (
                        WebsiteBlockerDetector.isDomainMatched(cleanHost, repo.getCachedBlockedDomains()) != null ||
                            repo.domainBlocklistEngine.findMatchingSuffix(cleanHost) != null
                        )
                if (shouldBlock) {
                    _blockedQueriesToday.value = repo.dataStore.incrementTodayCounter("dns_blocked_queries", 1)
                    GuardianAuditLogger.logBlockingAsync(
                        applicationContext,
                        domainType = "WEBSITE",
                        target = cleanHost,
                        action = "DNS_VPN_BLOCKED",
                        source = "DNS_VPN"
                    )
                    DnsPacketCodec.buildNxDomainResponse(dnsPayload, dnsLen)
                } else {
                    forwardDnsUpstream(dnsPayload, snap.safeSearchEnforced) ?: continue
                }
            } else {
                forwardDnsUpstream(dnsPayload, snap.safeSearchEnforced) ?: continue
            }

            val ipReply = buildIpv4UdpReply(packet, ihl, dnsResponse)
            runCatching { output.write(ipReply) }
        }
    }

    private fun forwardDnsUpstream(query: ByteArray, familySafeUpstream: Boolean): ByteArray? {
        val upstreamIp = if (familySafeUpstream) "1.1.1.3" else "1.1.1.1"
        var socket: DatagramSocket? = null
        return try {
            socket = DatagramSocket()
            if (!protect(socket)) return null
            socket.soTimeout = 2_500
            val addr = InetAddress.getByName(upstreamIp)
            socket.send(DatagramPacket(query, query.size, addr, 53))
            val buf = ByteArray(4096)
            val respPkt = DatagramPacket(buf, buf.size)
            socket.receive(respPkt)
            buf.copyOf(respPkt.length)
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { socket?.close() }
        }
    }

    private fun buildIpv4UdpReply(reqPacket: ByteArray, reqIhl: Int, udpPayload: ByteArray): ByteArray {
        val ipHeaderLen = 20
        val udpLen = 8 + udpPayload.size
        val totalLen = ipHeaderLen + udpLen
        val out = ByteArray(totalLen)
        val bb = ByteBuffer.wrap(out)

        // IPv4 Header
        out[0] = 0x45.toByte()
        out[1] = 0
        bb.putShort(2, totalLen.toShort())
        bb.putShort(4, 0)
        bb.putShort(6, 0x4000.toShort()) // DF
        out[8] = 64.toByte() // TTL
        out[9] = 17.toByte() // UDP
        // Swap src <-> dst IP
        System.arraycopy(reqPacket, 16, out, 12, 4)
        System.arraycopy(reqPacket, 12, out, 16, 4)
        bb.putShort(10, computeIpChecksum(out, ipHeaderLen).toShort())

        // UDP Header (swap src <-> dst port)
        out[ipHeaderLen] = reqPacket[reqIhl + 2]
        out[ipHeaderLen + 1] = reqPacket[reqIhl + 3]
        out[ipHeaderLen + 2] = reqPacket[reqIhl]
        out[ipHeaderLen + 3] = reqPacket[reqIhl + 1]
        bb.putShort(ipHeaderLen + 4, udpLen.toShort())
        bb.putShort(ipHeaderLen + 6, 0) // UDP checksum optional in IPv4

        System.arraycopy(udpPayload, 0, out, ipHeaderLen + 8, udpPayload.size)
        return out
    }

    private fun computeIpChecksum(buf: ByteArray, len: Int): Int {
        var sum = 0
        var i = 0
        while (i < len) {
            if (i != 10) {
                val word = ((buf[i].toInt() and 0xFF) shl 8) or (buf[i + 1].toInt() and 0xFF)
                sum += word
                while ((sum ushr 16) != 0) {
                    sum = (sum and 0xFFFF) + (sum ushr 16)
                }
            }
            i += 2
        }
        return sum.inv() and 0xFFFF
    }

    private fun startForegroundNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm != null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    GuardianConstants.NOTIFICATION_CHANNEL_VPN,
                    "Arkitak DNS Protection",
                    NotificationManager.IMPORTANCE_LOW
                )
            )
        }
        val stopIntent = Intent(this, GuardianDnsVpnService::class.java).apply { action = ACTION_STOP }
        val stopPi = PendingIntent.getService(
            this, 6105, stopIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, GuardianConstants.NOTIFICATION_CHANNEL_VPN)
            .setSmallIcon(com.jarvis.assistant.R.drawable.ic_stat_arkitak)
            .setContentTitle("Arkitak Guardian DNS Shield")
            .setContentText("Filtering harmful domains locally via DNS VPN")
            .setOngoing(true)
            .addAction(android.R.drawable.ic_media_pause, "Stop", stopPi)
            .build()
        startForeground(GuardianConstants.NOTIF_ID_DNS_VPN, notification)
    }

    private fun stopVpnInternal() {
        tunnelJob?.cancel()
        tunnelJob = null
        runCatching { vpnInterface?.close() }
        vpnInterface = null
        _isRunning.value = false
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    override fun onDestroy() {
        stopVpnInternal()
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "GuardianDnsVpn"
        private const val LOCAL_TUN_IP = "10.0.0.2"
        private const val LOCAL_DNS_IP = "10.0.0.1"
        const val ACTION_START = "com.arkitak.guardian.vpn.START"
        const val ACTION_STOP = "com.arkitak.guardian.vpn.STOP"

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        private val _blockedQueriesToday = MutableStateFlow(0)
        val blockedQueriesToday: StateFlow<Int> = _blockedQueriesToday.asStateFlow()

        fun start(context: Context): Boolean {
            if (VpnService.prepare(context) != null) return false
            val intent = Intent(context, GuardianDnsVpnService::class.java).apply { action = ACTION_START }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
            return true
        }

        fun stop(context: Context) {
            val intent = Intent(context, GuardianDnsVpnService::class.java).apply { action = ACTION_STOP }
            runCatching { context.startService(intent) }
        }
    }
}
