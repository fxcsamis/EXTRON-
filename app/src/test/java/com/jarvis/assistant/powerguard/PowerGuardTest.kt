package com.jarvis.assistant.powerguard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PowerGuardTest {
    @Test fun stockPowerMenuIsRecognised() =
        assertTrue(PowerMenuDetector.looksLikePowerMenu(listOf("Power off", "Restart", "Emergency"), emptyList()))

    @Test fun samsungStyleMenuIsRecognised() =
        assertTrue(PowerMenuDetector.looksLikePowerMenu(listOf("Power off", "Restart"), emptyList()))

    @Test fun banglaMenuIsRecognised() =
        assertTrue(PowerMenuDetector.looksLikePowerMenu(listOf("পাওয়ার অফ", "রিস্টার্ট"), emptyList()))

    @Test fun viewIdAloneIsEnough() =
        assertTrue(PowerMenuDetector.looksLikePowerMenu(emptyList(), listOf("com.android.systemui:id/global_actions_grid")))

    @Test fun normalNotificationShadeIsNotAPowerMenu() =
        assertFalse(PowerMenuDetector.looksLikePowerMenu(listOf("Wi-Fi", "Bluetooth", "Flashlight", "Battery 80%"), listOf("com.android.systemui:id/quick_settings_panel")))

    @Test fun onlySystemUiWindowsAreChecked() {
        assertTrue(PowerMenuDetector.isSystemUiPackage("com.android.systemui"))
        assertTrue(PowerMenuDetector.isSystemUiPackage("android"))
        assertFalse(PowerMenuDetector.isSystemUiPackage("com.whatsapp"))
    }

    @Test fun reasonAfterNormalShutdown() = assertEquals("normal shutdown or restart (power menu)", PowerGuard.reasonText(60_000L, 50, false))
    @Test fun reasonAfterDeadBattery() = assertEquals("the battery ran out", PowerGuard.reasonText(null, 2, false))
    @Test fun reasonWhenNothingIsKnown() = assertTrue(PowerGuard.reasonText(null, 60, false).startsWith("unexpected power loss"))
}
