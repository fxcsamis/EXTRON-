package com.jarvis.assistant.shizuku.adb

import android.os.Build
import android.util.Log
import com.jarvis.assistant.shizuku.adb.AdbProtocol.ADB_AUTH_RSAPUBLICKEY
import com.jarvis.assistant.shizuku.adb.AdbProtocol.ADB_AUTH_SIGNATURE
import com.jarvis.assistant.shizuku.adb.AdbProtocol.ADB_AUTH_TOKEN
import com.jarvis.assistant.shizuku.adb.AdbProtocol.A_AUTH
import com.jarvis.assistant.shizuku.adb.AdbProtocol.A_CLSE
import com.jarvis.assistant.shizuku.adb.AdbProtocol.A_CNXN
import com.jarvis.assistant.shizuku.adb.AdbProtocol.A_MAXDATA
import com.jarvis.assistant.shizuku.adb.AdbProtocol.A_OKAY
import com.jarvis.assistant.shizuku.adb.AdbProtocol.A_OPEN
import com.jarvis.assistant.shizuku.adb.AdbProtocol.A_STLS
import com.jarvis.assistant.shizuku.adb.AdbProtocol.A_STLS_VERSION
import com.jarvis.assistant.shizuku.adb.AdbProtocol.A_VERSION
import com.jarvis.assistant.shizuku.adb.AdbProtocol.A_WRTE
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.net.ssl.SSLSocket

private const val TAG = "AdbClient"

/**
 * Lightweight ADB client supporting TLS (Android 11+ Wireless Debugging) and RSA A_AUTH
 * authentication, used to launch the Shizuku server over wireless/TCP ADB.
 */
class AdbClient(
    private val host: String,
    private val port: Int,
    private val key: AdbKey
) : Closeable {

    private var socket: Socket? = null
    private var plainInputStream: DataInputStream? = null
    private var plainOutputStream: DataOutputStream? = null
    private var tlsSocket: SSLSocket? = null
    private var tlsInputStream: DataInputStream? = null
    private var tlsOutputStream: DataOutputStream? = null
    private var useTls = false

    private var stage: String = "init"

    private val inputStream: DataInputStream
        get() = if (useTls) tlsInputStream!! else plainInputStream!!

    private val outputStream: DataOutputStream
        get() = if (useTls) tlsOutputStream!! else plainOutputStream!!

    private fun updateSoTimeout(timeoutMs: Int) {
        runCatching { socket?.soTimeout = timeoutMs }
        runCatching { tlsSocket?.soTimeout = timeoutMs }
    }

    fun connect(timeoutMs: Int = 10_000) {
        stage = "tcp_connect"
        val candidates = when {
            host == "127.0.0.1" -> listOf("127.0.0.1")
            isLocalInterfaceAddress(host) -> listOf("127.0.0.1", host)
            else -> listOf(host, "127.0.0.1")
        }
        val connectTimeout = timeoutMs.coerceAtMost(1_500)
        var connectedHost = host
        var rawSocket: Socket? = null
        var connectError: Throwable? = null
        for (targetHost in candidates) {
            val s = Socket()
            try {
                s.tcpNoDelay = true
                s.connect(InetSocketAddress(targetHost, port), connectTimeout)
                s.soTimeout = timeoutMs
                rawSocket = s
                connectedHost = targetHost
                break
            } catch (t: Throwable) {
                runCatching { s.close() }
                connectError = t
            }
        }
        val raw = rawSocket ?: throw AdbException(
            "Unable to connect to ADB at $host:$port (${connectError?.message ?: "connection refused"}). " +
                "Verify Wireless Debugging is ON and retry.",
            connectError
        )
        socket = raw
        plainInputStream = DataInputStream(raw.getInputStream())
        plainOutputStream = DataOutputStream(raw.getOutputStream())

        stage = "adb_cnxn"
        write(A_CNXN, A_VERSION, A_MAXDATA, "host::")
        var message = read()

        if (message.command == A_STLS) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                error("Connect to adb with TLS requires Android 10+")
            }
            stage = "adb_tls_handshake"
            write(A_STLS, A_STLS_VERSION, 0)
            val ssl = key.sslContext.socketFactory.createSocket(raw, connectedHost, port, true) as SSLSocket
            ssl.soTimeout = timeoutMs
            try {
                ssl.startHandshake()
            } catch (t: Throwable) {
                throw AdbException(
                    "ADB TLS handshake rejected at $connectedHost:$port — complete Wireless ADB Pairing first (${t.message})",
                    t
                )
            }
            Log.d(TAG, "ADB TLS handshake succeeded on $connectedHost:$port")
            tlsSocket = ssl
            tlsInputStream = DataInputStream(ssl.inputStream)
            tlsOutputStream = DataOutputStream(ssl.outputStream)
            useTls = true
            stage = "adb_tls_cnxn"
            message = read()
        } else if (message.command == A_AUTH) {
            stage = "adb_auth"
            if (message.arg0 != ADB_AUTH_TOKEN) error("Unexpected A_AUTH arg0=${message.arg0}")
            write(A_AUTH, ADB_AUTH_SIGNATURE, 0, key.sign(message.data))
            message = read()
            if (message.command != A_CNXN) {
                write(A_AUTH, ADB_AUTH_RSAPUBLICKEY, 0, key.adbPublicKey)
                message = read()
            }
        }

        if (message.command != A_CNXN) {
            error("ADB handshake did not return A_CNXN (got ${message.toStringShort()})")
        }
        stage = "connected"
    }

    fun shellCommand(command: String, readTimeoutMs: Int = 20_000, listener: ((ByteArray) -> Unit)? = null) {
        updateSoTimeout(readTimeoutMs)
        val localId = 1
        stage = "adb_shell_open"
        write(A_OPEN, localId, 0, "shell:$command")
        var message = read()
        when (message.command) {
            A_OKAY -> {
                stage = "adb_shell_stream"
                while (true) {
                    message = read()
                    val remoteId = message.arg0
                    if (message.command == A_WRTE) {
                        if (message.dataLength > 0 && message.data != null) {
                            listener?.invoke(message.data)
                        }
                        write(A_OKAY, localId, remoteId)
                    } else if (message.command == A_CLSE) {
                        write(A_CLSE, localId, remoteId)
                        stage = "closed"
                        break
                    } else {
                        error("Unexpected ADB packet in shell stream: ${message.toStringShort()}")
                    }
                }
            }
            A_CLSE -> {
                write(A_CLSE, localId, message.arg0)
                stage = "closed"
            }
            else -> error("Expected A_OKAY or A_CLSE, got ${message.toStringShort()}")
        }
    }

    fun execCollect(command: String, readTimeoutMs: Int = 20_000): String {
        val baos = ByteArrayOutputStream()
        shellCommand(command, readTimeoutMs) { chunk ->
            baos.write(chunk)
        }
        return baos.toString(Charsets.UTF_8.name())
    }

    fun currentStage(): String = stage

    private fun write(command: Int, arg0: Int, arg1: Int, data: ByteArray? = null) =
        write(AdbMessage(command, arg0, arg1, data))

    private fun write(command: Int, arg0: Int, arg1: Int, data: String) =
        write(AdbMessage(command, arg0, arg1, data))

    private fun write(message: AdbMessage) {
        outputStream.write(message.toByteArray())
        outputStream.flush()
    }

    private fun read(): AdbMessage {
        val buffer = ByteBuffer.allocate(AdbMessage.HEADER_LENGTH).order(ByteOrder.LITTLE_ENDIAN)
        inputStream.readFully(buffer.array(), 0, AdbMessage.HEADER_LENGTH)
        val command = buffer.int
        val arg0 = buffer.int
        val arg1 = buffer.int
        val dataLength = buffer.int
        val checksum = buffer.int
        val magic = buffer.int
        val data = if (dataLength > 0) {
            ByteArray(dataLength).also { inputStream.readFully(it, 0, dataLength) }
        } else {
            null
        }
        return AdbMessage(command, arg0, arg1, dataLength, checksum, magic, data).also {
            it.validateOrThrow()
        }
    }

    override fun close() {
        runCatching { plainInputStream?.close() }
        runCatching { plainOutputStream?.close() }
        runCatching { socket?.close() }
        if (useTls) {
            runCatching { tlsInputStream?.close() }
            runCatching { tlsOutputStream?.close() }
            runCatching { tlsSocket?.close() }
        }
    }

    private fun isLocalInterfaceAddress(host: String): Boolean {
        return try {
            NetworkInterface.getNetworkInterfaces()?.toList()?.any { iface ->
                iface.isUp && iface.inetAddresses?.toList()?.any { addr ->
                    addr.hostAddress == host
                } == true
            } == true
        } catch (_: Throwable) {
            false
        }
    }
}
