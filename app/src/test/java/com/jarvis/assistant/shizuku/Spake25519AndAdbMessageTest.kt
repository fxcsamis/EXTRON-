package com.jarvis.assistant.shizuku

import com.jarvis.assistant.shizuku.adb.AdbMessage
import com.jarvis.assistant.shizuku.adb.AdbProtocol
import com.jarvis.assistant.shizuku.adb.PurePairingContext
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class Spake25519AndAdbMessageTest {

    @Test
    fun spake25519_aliceAndBobAgreeOnSharedKeyAndEncryptDecrypt() {
        val password = "123456\u0000adb-export-material-0123456789abcdef".toByteArray(Charsets.UTF_8)
        val seedAlice = ByteArray(64) { (it + 7).toByte() }
        val seedBob = ByteArray(64) { (it * 3 + 11).toByte() }

        PurePairingContext(isClient = true, password = password, randomSeed64 = seedAlice).use { alice ->
            PurePairingContext(isClient = false, password = password, randomSeed64 = seedBob).use { bob ->
                val aliceMsg = alice.msg
                val bobMsg = bob.msg
                assertEquals(32, aliceMsg.size)
                assertEquals(32, bobMsg.size)

                assertTrue(alice.initCipher(bobMsg))
                assertTrue(bob.initCipher(aliceMsg))

                val sample = "arkitak-peer-rsa-pubkey-payload".toByteArray(Charsets.UTF_8)
                val ct1 = alice.encrypt(sample)
                assertNotNull(ct1)
                val pt1 = bob.decrypt(ct1!!)
                assertArrayEquals(sample, pt1)

                val reply = "adbd-server-peer-info".toByteArray(Charsets.UTF_8)
                val ct2 = bob.encrypt(reply)
                assertNotNull(ct2)
                val pt2 = alice.decrypt(ct2!!)
                assertArrayEquals(reply, pt2)
            }
        }
    }

    @Test
    fun spake25519_wrongPairingCodeFailsDecryption() {
        val alice = PurePairingContext(isClient = true, password = "654321".toByteArray())
        val bob = PurePairingContext(isClient = false, password = "999999".toByteArray())

        assertTrue(alice.initCipher(bob.msg))
        assertTrue(bob.initCipher(alice.msg))

        val ciphertext = alice.encrypt("secret-peer-info".toByteArray())
        assertNotNull(ciphertext)
        assertNull("Wrong pairing code must fail AES-GCM authentication", bob.decrypt(ciphertext!!))

        alice.close()
        bob.close()
    }

    @Test
    fun adbMessage_serializesHeaderAndValidatesCrcAndMagic() {
        val msg = AdbMessage(AdbProtocol.A_OPEN, 42, 0, "shell:id")
        assertTrue(msg.validate())

        val bytes = msg.toByteArray()
        assertEquals(AdbMessage.HEADER_LENGTH + "shell:id\u0000".length, bytes.size)

        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(AdbProtocol.A_OPEN, buf.int)
        assertEquals(42, buf.int)
        assertEquals(0, buf.int)

        val badMagic = AdbMessage(AdbProtocol.A_OPEN, 42, 0, 0, 0, 12345, null)
        assertFalse(badMagic.validate())

        val badCrc = AdbMessage(
            AdbProtocol.A_WRTE,
            1,
            2,
            3,
            999999,
            (AdbProtocol.A_WRTE.toLong() xor 0xFFFFFFFFL).toInt(),
            byteArrayOf(1, 2, 3)
        )
        assertFalse(badCrc.validate())
    }

    @Test
    fun peerInfoTypesAndAdbKeySslContext_initializeCleanly() {
        assertEquals(0.toByte(), com.jarvis.assistant.shizuku.adb.PeerInfo.Type.ADB_RSA_PUB_KEY.value)
        assertEquals(1.toByte(), com.jarvis.assistant.shizuku.adb.PeerInfo.Type.ADB_DEVICE_GUID.value)
        val key = com.jarvis.assistant.shizuku.adb.AdbKey(
            com.jarvis.assistant.shizuku.adb.InMemoryAdbKeyStore(),
            "ARKITAK"
        )
        assertNotNull(key.sslContext)
        assertNotNull(key.certificate)
    }
}
