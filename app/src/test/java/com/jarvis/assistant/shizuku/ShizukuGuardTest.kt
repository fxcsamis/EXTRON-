package com.jarvis.assistant.shizuku

import org.junit.Assert.assertEquals
import org.junit.Test

class ShizukuGuardTest {
    private fun risk(c: String) = ShizukuGuard.classify(c).risk

    @Test fun harmlessCommandsRun() {
        assertEquals(ShizukuGuard.Risk.SAFE, risk("input tap 100 200"))
        assertEquals(ShizukuGuard.Risk.SAFE, risk("dumpsys battery | head -20"))
        assertEquals(ShizukuGuard.Risk.SAFE, risk("screencap -p /sdcard/a.png"))
        assertEquals(ShizukuGuard.Risk.SAFE, risk("settings put system screen_brightness 100"))
        assertEquals(ShizukuGuard.Risk.SAFE, risk("am force-stop com.whatsapp"))
    }

    @Test fun wipingIsNeverAllowed() {
        assertEquals(ShizukuGuard.Risk.DENY, risk("rm -rf /"))
        assertEquals(ShizukuGuard.Risk.DENY, risk("rm -rf /sdcard/*"))
        assertEquals(ShizukuGuard.Risk.DENY, risk("echo hi; rm -rf /data"))
        assertEquals(ShizukuGuard.Risk.DENY, risk("reboot recovery"))
        assertEquals(ShizukuGuard.Risk.DENY, risk("dd if=/dev/zero of=/dev/block/sda"))
    }

    @Test fun riskyThingsNeedAYes() {
        assertEquals(ShizukuGuard.Risk.CONFIRM, risk("reboot"))
        assertEquals(ShizukuGuard.Risk.CONFIRM, risk("pm uninstall com.example.app"))
        assertEquals(ShizukuGuard.Risk.CONFIRM, risk("rm /sdcard/Download/a.txt"))
        assertEquals(ShizukuGuard.Risk.CONFIRM, risk("settings put global adb_enabled 0"))
    }

    @Test fun emptyIsRefused() = assertEquals(ShizukuGuard.Risk.DENY, risk("  "))
}
