package com.jarvis.assistant.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NmapParserTest {

    @Test
    fun parsesNamedAndBareHosts() {
        val out = """
            Starting Nmap 7.94 ( https://nmap.org ) at 2026-10-22 12:00
            Nmap scan report for router.lan (192.168.1.1)
            Host is up (0.0030s latency).
            Nmap scan report for 192.168.1.23
            Host is up (0.012s latency).
            Nmap done: 256 IP addresses (2 hosts up) scanned in 4.12 seconds
        """.trimIndent().lines()
        val devices = NmapParser.parse(out)
        assertEquals(2, devices.size)
        assertEquals("192.168.1.1", devices[0].ip)
        assertEquals("router.lan", devices[0].name)
        assertEquals("192.168.1.23", devices[1].ip)
        assertNull(devices[1].name)
    }

    @Test
    fun networkCidrIsComputedFromAddressAndPrefix() {
        assertEquals("192.168.1.0/24", NetworkInfoHelper.networkCidr(byteArrayOf(192.toByte(), 168.toByte(), 1, 57), 24))
        assertEquals("10.0.4.64/26", NetworkInfoHelper.networkCidr(byteArrayOf(10, 0, 4, 100), 26))
    }
}
