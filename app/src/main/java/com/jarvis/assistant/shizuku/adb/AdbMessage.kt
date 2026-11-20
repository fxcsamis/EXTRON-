package com.jarvis.assistant.shizuku.adb

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32

/**
 * Serializes and validates ADB transport packets (24-byte header + optional payload).
 */
class AdbMessage(
    val command: Int,
    val arg0: Int,
    val arg1: Int,
    val dataLength: Int,
    val dataCrc32: Int,
    val magic: Int,
    val data: ByteArray?
) {

    constructor(command: Int, arg0: Int, arg1: Int, data: String) : this(
        command,
        arg0,
        arg1,
        "$data\u0000".toByteArray()
    )

    constructor(command: Int, arg0: Int, arg1: Int, data: ByteArray? = null) : this(
        command,
        arg0,
        arg1,
        data?.size ?: 0,
        crc32(data),
        (command.toLong() xor 0xFFFFFFFFL).toInt(),
        data
    )

    fun validate(): Boolean {
        if (command != magic.inv()) return false
        if (dataLength != 0 && crc32(data) != dataCrc32) return false
        return true
    }

    fun validateOrThrow() {
        if (!validate()) throw IllegalArgumentException("Bad ADB message: ${toStringShort()}")
    }

    fun toByteArray(): ByteArray {
        val length = HEADER_LENGTH + (data?.size ?: 0)
        return ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(command)
            putInt(arg0)
            putInt(arg1)
            putInt(dataLength)
            putInt(dataCrc32)
            putInt(magic)
            if (data != null) put(data)
        }.array()
    }

    fun toStringShort(): String {
        val commandString = when (command) {
            AdbProtocol.A_SYNC -> "A_SYNC"
            AdbProtocol.A_CNXN -> "A_CNXN"
            AdbProtocol.A_AUTH -> "A_AUTH"
            AdbProtocol.A_OPEN -> "A_OPEN"
            AdbProtocol.A_OKAY -> "A_OKAY"
            AdbProtocol.A_CLSE -> "A_CLSE"
            AdbProtocol.A_WRTE -> "A_WRTE"
            AdbProtocol.A_STLS -> "A_STLS"
            else -> "0x${command.toUInt().toString(16)}"
        }
        return "command=$commandString, arg0=$arg0, arg1=$arg1, data_length=$dataLength"
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false
        other as AdbMessage
        if (command != other.command) return false
        if (arg0 != other.arg0) return false
        if (arg1 != other.arg1) return false
        if (dataLength != other.dataLength) return false
        if (dataCrc32 != other.dataCrc32) return false
        if (magic != other.magic) return false
        if (data != null) {
            if (other.data == null) return false
            if (!data.contentEquals(other.data)) return false
        } else if (other.data != null) return false
        return true
    }

    override fun hashCode(): Int {
        var result = command
        result = 31 * result + arg0
        result = 31 * result + arg1
        result = 31 * result + dataLength
        result = 31 * result + dataCrc32
        result = 31 * result + magic
        result = 31 * result + (data?.contentHashCode() ?: 0)
        return result
    }

    companion object {
        const val HEADER_LENGTH = 24

        private fun crc32(data: ByteArray?): Int {
            if (data == null) return 0
            // ADB wire protocol checksum is unsigned byte sum across payload
            var res = 0
            for (b in data) {
                res += b.toInt() and 0xFF
            }
            return res
        }

        @Suppress("unused")
        private fun legacyCrc32(data: ByteArray?): Long {
            if (data == null) return 0
            val crc = CRC32()
            crc.update(data)
            return crc.value
        }
    }
}
