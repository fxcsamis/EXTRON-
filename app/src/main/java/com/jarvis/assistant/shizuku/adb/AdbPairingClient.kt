package com.jarvis.assistant.shizuku.adb

import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.SSLSocket

private const val TAG = "AdbPairClient"

private const val CURRENT_KEY_HEADER_VERSION: Byte = 1
private const val MIN_SUPPORTED_KEY_HEADER_VERSION: Byte = 1
private const val MAX_SUPPORTED_KEY_HEADER_VERSION: Byte = 1
private const val MAX_PEER_INFO_SIZE = 8192
private const val MAX_PAYLOAD_SIZE = MAX_PEER_INFO_SIZE * 2
private const val EXPORTED_KEY_LABEL = "adb-label\u0000"
private const val EXPORTED_KEY_SIZE = 64
private const val PAIRING_PACKET_HEADER_SIZE = 6

data class PeerInfo(
    val type: Byte,
    val rawData: ByteArray
) {
    val data: ByteArray = ByteArray(MAX_PEER_INFO_SIZE - 1).also { dst ->
        rawData.copyInto(dst, 0, 0, rawData.size.coerceAtMost(MAX_PEER_INFO_SIZE - 1))
    }

    enum class Type(val value: Byte) {
        ADB_RSA_PUB_KEY(0.toByte()),
        ADB_DEVICE_GUID(1.toByte())
    }

    fun writeTo(buffer: ByteBuffer) {
        buffer.put(type)
        buffer.put(data)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PeerInfo) return false
        return type == other.type && data.contentEquals(other.data)
    }

    override fun hashCode(): Int = 31 * type.toInt() + data.contentHashCode()

    companion object {
        fun readFrom(buffer: ByteBuffer): PeerInfo {
            val type = buffer.get()
            val data = ByteArray(MAX_PEER_INFO_SIZE - 1)
            buffer.get(data)
            return PeerInfo(type, data)
        }
    }
}

private data class PairingPacketHeader(
    val version: Byte,
    val type: Byte,
    val payload: Int
) {
    enum class Type(val value: Byte) {
        SPAKE2_MSG(0.toByte()),
        PEER_INFO(1.toByte())
    }

    fun writeTo(buffer: ByteBuffer) {
        buffer.put(version)
        buffer.put(type)
        buffer.putInt(payload)
    }

    companion object {
        fun readFrom(buffer: ByteBuffer): PairingPacketHeader? {
            val version = buffer.get()
            val type = buffer.get()
            val payload = buffer.int
            if (version < MIN_SUPPORTED_KEY_HEADER_VERSION || version > MAX_SUPPORTED_KEY_HEADER_VERSION) {
                Log.e(TAG, "PairingPacketHeader version mismatch (us=$CURRENT_KEY_HEADER_VERSION them=$version)")
                return null
            }
            if (type != Type.SPAKE2_MSG.value && type != Type.PEER_INFO.value) {
                Log.e(TAG, "Unknown PairingPacket type=$type")
                return null
            }
            if (payload <= 0 || payload > MAX_PAYLOAD_SIZE) {
                Log.e(TAG, "Header payload size out of bounds: $payload")
                return null
            }
            return PairingPacketHeader(version, type, payload)
        }
    }
}

/**
 * Pure-Kotlin implementation of Android 11+ ADB Pairing Context (SPAKE2 + HKDF-SHA256 + AES-128-GCM).
 * Matches BoringSSL `adb_pairing.cpp` bit-for-bit without requiring native JNI libraries.
 */
class PurePairingContext(
    isClient: Boolean,
    password: ByteArray,
    randomSeed64: ByteArray? = null
) : Closeable {
    private val role = if (isClient) Spake25519.Role.ALICE else Spake25519.Role.BOB
    private val myName = if (isClient) CLIENT_NAME else SERVER_NAME
    private val theirName = if (isClient) SERVER_NAME else CLIENT_NAME
    private val spake = Spake25519.Context(role, myName, theirName, password, randomSeed64)
    private var aesKey: SecretKeySpec? = null
    private var encSequence: Long = 0L
    private var decSequence: Long = 0L

    val msg: ByteArray get() = spake.myMsg.copyOf()

    fun initCipher(theirMsg: ByteArray): Boolean {
        val rawMaterial = spake.processMsg(theirMsg) ?: return false
        val derivedKey = Spake25519.hkdfSha256(rawMaterial, HKDF_INFO, 16)
        aesKey = SecretKeySpec(derivedKey, "AES")
        return true
    }

    fun encrypt(plaintext: ByteArray): ByteArray? {
        val key = aesKey ?: return null
        return try {
            val nonce = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).putLong(encSequence).array()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, nonce))
            val out = cipher.doFinal(plaintext)
            encSequence++
            out
        } catch (t: Throwable) {
            runCatching { Log.e(TAG, "Pairing encrypt failed", t) }
            null
        }
    }

    fun decrypt(ciphertext: ByteArray): ByteArray? {
        val key = aesKey ?: return null
        return try {
            val nonce = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).putLong(decSequence).array()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, nonce))
            val out = cipher.doFinal(ciphertext)
            decSequence++
            out
        } catch (t: Throwable) {
            runCatching { Log.w(TAG, "Pairing decrypt failed (likely wrong pairing code): ${t.message}") }
            null
        }
    }

    override fun close() {
        aesKey = null
    }

    companion object {
        // BoringSSL sizeof("adb pair client") includes NUL terminator
        private val CLIENT_NAME = "adb pair client\u0000".toByteArray(Charsets.US_ASCII)
        private val SERVER_NAME = "adb pair server\u0000".toByteArray(Charsets.US_ASCII)
        // BoringSSL sizeof(info) - 1 omits NUL terminator
        private val HKDF_INFO = "adb pairing_auth aes-128-gcm key".toByteArray(Charsets.US_ASCII)
    }
}

/**
 * Performs Wireless ADB Pairing (Android 11+ / API 30+) directly from ARKITAK using TLSv1.3
 * + Conscrypt RFC 5705 key export + SPAKE25519 + AES-128-GCM peer key exchange.
 */
@RequiresApi(Build.VERSION_CODES.R)
class AdbPairingClient(
    private val host: String,
    private val port: Int,
    private val pairCode: String,
    private val key: AdbKey,
    private val keyingMaterialExporter: (SSLSocket, String, ByteArray?, Int) -> ByteArray = ::defaultExportKeyingMaterial
) : Closeable {

    private enum class State { Ready, ExchangingMsgs, ExchangingPeerInfo, Stopped }

    private var socket: Socket? = null
    private var sslSocket: SSLSocket? = null
    private var inputStream: DataInputStream? = null
    private var outputStream: DataOutputStream? = null
    private val peerInfo: PeerInfo = PeerInfo(PeerInfo.Type.ADB_RSA_PUB_KEY.value, key.adbPublicKey)
    private var pairingContext: PurePairingContext? = null
    private var state: State = State.Ready

    fun start(): Boolean {
        setupTlsConnection()
        state = State.ExchangingMsgs
        if (!doExchangeMsgs()) {
            state = State.Stopped
            return false
        }
        state = State.ExchangingPeerInfo
        if (!doExchangePeerInfo()) {
            state = State.Stopped
            return false
        }
        state = State.Stopped
        return true
    }

    private fun setupTlsConnection() {
        val candidates = when {
            host == "127.0.0.1" -> listOf("127.0.0.1")
            isLocalInterfaceAddress(host) -> listOf("127.0.0.1", host)
            else -> listOf(host, "127.0.0.1")
        }
        var connectedHost = host
        var tcpSocket: Socket? = null
        var connectError: Throwable? = null
        for (targetHost in candidates) {
            val s = Socket()
            try {
                s.tcpNoDelay = true
                s.connect(InetSocketAddress(targetHost, port), 2_500)
                tcpSocket = s
                connectedHost = targetHost
                break
            } catch (t: Throwable) {
                runCatching { s.close() }
                connectError = t
            }
        }
        if (tcpSocket == null) {
            throw AdbException(
                "Unable to connect to Wireless ADB pairing at $host:$port (${connectError?.message ?: "connection refused"}). " +
                    "Keep the 'Pair with device' popup open on screen.",
                connectError
            )
        }
        socket = tcpSocket

        val ssl = key.sslContext.socketFactory.createSocket(tcpSocket, connectedHost, port, true) as SSLSocket
        ssl.soTimeout = 10_000
        ssl.startHandshake()
        sslSocket = ssl
        Log.d(TAG, "TLS handshake succeeded with $connectedHost:$port")

        inputStream = DataInputStream(ssl.inputStream)
        outputStream = DataOutputStream(ssl.outputStream)

        val pairCodeBytes = pairCode.toByteArray(Charsets.UTF_8)
        val keyMaterial = keyingMaterialExporter(ssl, EXPORTED_KEY_LABEL, null, EXPORTED_KEY_SIZE)
        val passwordBytes = ByteArray(pairCodeBytes.size + keyMaterial.size)
        pairCodeBytes.copyInto(passwordBytes)
        keyMaterial.copyInto(passwordBytes, pairCodeBytes.size)

        pairingContext = PurePairingContext(isClient = true, password = passwordBytes)
    }

    private fun createHeader(type: PairingPacketHeader.Type, payloadSize: Int): PairingPacketHeader =
        PairingPacketHeader(CURRENT_KEY_HEADER_VERSION, type.value, payloadSize)

    private fun readHeader(): PairingPacketHeader? {
        val bytes = ByteArray(PAIRING_PACKET_HEADER_SIZE)
        inputStream?.readFully(bytes) ?: return null
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        return PairingPacketHeader.readFrom(buffer)
    }

    private fun writeHeader(header: PairingPacketHeader, payload: ByteArray) {
        val out = outputStream ?: throw AdbException("Pairing output stream closed")
        val buffer = ByteBuffer.allocate(PAIRING_PACKET_HEADER_SIZE).order(ByteOrder.BIG_ENDIAN)
        header.writeTo(buffer)
        out.write(buffer.array())
        out.write(payload)
        out.flush()
    }

    private fun doExchangeMsgs(): Boolean {
        val ctx = pairingContext ?: return false
        val msg = ctx.msg
        writeHeader(createHeader(PairingPacketHeader.Type.SPAKE2_MSG, msg.size), msg)
        val theirHeader = readHeader() ?: return false
        if (theirHeader.type != PairingPacketHeader.Type.SPAKE2_MSG.value) return false
        val theirMessage = ByteArray(theirHeader.payload)
        inputStream?.readFully(theirMessage) ?: return false
        return ctx.initCipher(theirMessage)
    }

    private fun doExchangePeerInfo(): Boolean {
        val ctx = pairingContext ?: return false
        val buf = ByteBuffer.allocate(MAX_PEER_INFO_SIZE).order(ByteOrder.BIG_ENDIAN)
        peerInfo.writeTo(buf)
        val encrypted = ctx.encrypt(buf.array()) ?: return false
        writeHeader(createHeader(PairingPacketHeader.Type.PEER_INFO, encrypted.size), encrypted)

        val theirHeader = readHeader() ?: return false
        if (theirHeader.type != PairingPacketHeader.Type.PEER_INFO.value) return false
        val theirMessage = ByteArray(theirHeader.payload)
        inputStream?.readFully(theirMessage) ?: return false

        val decrypted = ctx.decrypt(theirMessage) ?: throw AdbInvalidPairingCodeException()
        if (decrypted.size != MAX_PEER_INFO_SIZE) {
            Log.e(TAG, "Unexpected PeerInfo size=${decrypted.size} (expected $MAX_PEER_INFO_SIZE)")
            return false
        }
        val theirPeerInfo = PeerInfo.readFrom(ByteBuffer.wrap(decrypted))
        Log.d(TAG, "Verified peer info type=${theirPeerInfo.type}")
        return true
    }

    override fun close() {
        runCatching { inputStream?.close() }
        runCatching { outputStream?.close() }
        runCatching { sslSocket?.close() }
        runCatching { socket?.close() }
        pairingContext?.close()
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

    companion object {
        fun isSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

        @Suppress("UNUSED_PARAMETER")
        fun defaultExportKeyingMaterial(
            sslSocket: SSLSocket,
            label: String,
            context: ByteArray?,
            length: Int
        ): ByteArray {
            val errors = mutableListOf<String>()
            // 1. Primary path: bundled org.conscrypt:conscrypt-android public API (works on all Android 11-16+)
            try {
                if (org.conscrypt.Conscrypt.isConscrypt(sslSocket)) {
                    val res = org.conscrypt.Conscrypt.exportKeyingMaterial(sslSocket, label, context, length)
                    if (res != null && res.size == length) return res
                }
            } catch (t: Throwable) {
                errors += "bundled Conscrypt: ${t.javaClass.simpleName}: ${t.message}"
            }

            // 2. Fallback: direct method on SSLSocket implementation (e.g. ConscryptEngineSocket / OpenSSLSocketImpl)
            try {
                val method = sslSocket.javaClass.getMethod(
                    "exportKeyingMaterial",
                    String::class.java,
                    ByteArray::class.java,
                    Int::class.javaPrimitiveType
                )
                val res = method.invoke(sslSocket, label, context, length) as? ByteArray
                if (res != null && res.size == length) return res
            } catch (t: Throwable) {
                errors += "socket.exportKeyingMaterial: ${t.javaClass.simpleName}: ${t.message}"
            }

            // 3. Fallback: platform or static Conscrypt reflection
            val candidates = listOf(
                "org.conscrypt.Conscrypt",
                "com.android.org.conscrypt.Conscrypt"
            )
            for (clsName in candidates) {
                try {
                    val cls = Class.forName(clsName)
                    val method = cls.getMethod(
                        "exportKeyingMaterial",
                        SSLSocket::class.java,
                        String::class.java,
                        ByteArray::class.java,
                        Int::class.javaPrimitiveType
                    )
                    val res = method.invoke(null, sslSocket, label, context, length) as? ByteArray
                    if (res != null && res.size == length) return res
                } catch (t: Throwable) {
                    errors += "$clsName: ${t.javaClass.simpleName}: ${t.message}"
                }
            }
            throw AdbException(
                "Conscrypt.exportKeyingMaterial unavailable on this device (${errors.joinToString("; ")})"
            )
        }
    }
}
