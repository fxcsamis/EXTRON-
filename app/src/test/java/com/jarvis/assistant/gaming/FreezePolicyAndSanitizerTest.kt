package com.jarvis.assistant.gaming

import com.jarvis.assistant.gaming.freeze.FreezePolicy
import com.jarvis.assistant.gaming.privilege.PackageCommands
import com.jarvis.assistant.gaming.privilege.ShellSanitizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FreezePolicyAndSanitizerTest {

    @Test
    fun shellSanitizerRejectsInjectionAndAllowsValidInputs() {
        assertEquals("com.tencent.ig", ShellSanitizer.sanitizePackageName(" com.tencent.ig "))
        assertNull(ShellSanitizer.sanitizePackageName(null))
        assertNull(ShellSanitizer.sanitizePackageName(""))
        assertNull(ShellSanitizer.sanitizePackageName("com.foo; rm -rf /"))
        assertNull(ShellSanitizer.sanitizePackageName("com.foo..bar"))
        assertNull(ShellSanitizer.sanitizePackageName(".com.foo"))
        assertNull(ShellSanitizer.sanitizePackageName("com.foo."))

        assertEquals("peak_refresh_rate", ShellSanitizer.sanitizeSettingsKey("peak_refresh_rate"))
        assertNull(ShellSanitizer.sanitizeSettingsKey("key && id"))

        assertEquals("90.0", ShellSanitizer.sanitizeSettingsValue("90.0"))
        assertNull(ShellSanitizer.sanitizeSettingsValue("1; reboot"))

        assertEquals("performance", ShellSanitizer.sanitizeGovernor("performance"))
        assertNull(ShellSanitizer.sanitizeGovernor("perf\$(whoami)"))
    }

    @Test
    fun packageCommandsNeverSuspendSelfPackageAndParseOutcomesAccurately() {
        val cleaned = PackageCommands.validPackages(
            listOf(
                "com.arkitak.assistant",
                "com.facebook.katana",
                "com.instagram.android",
                "com.facebook.katana",
                "bad;pkg"
            ),
            selfPackage = "com.arkitak.assistant"
        )
        assertEquals(listOf("com.facebook.katana", "com.instagram.android"), cleaned)

        val script = PackageCommands.suspendScript(
            listOf("com.arkitak.assistant", "com.whatsapp"),
            suspended = true,
            selfPackage = "com.arkitak.assistant"
        )
        assertFalse(script.contains("com.arkitak.assistant"))
        assertTrue(script.contains("cmd package suspend --user 0 com.whatsapp"))

        val outcome = PackageCommands.parseSuspendReport(
            listOf("com.app.ok", "com.app.gone", "com.app.unsup", "com.app.fail", "com.app.missing"),
            """
                FXS|com.app.ok|0|0|0
                FXS|com.app.gone|1|1|0
                FXS|com.app.unsup|1|0|1
                FXS|com.app.fail|1|0|0
            """.trimIndent()
        )
        assertEquals(1, outcome.succeededCount)
        assertEquals(listOf("com.app.unsup"), outcome.unsupportedPackages)
        assertEquals(listOf("com.app.fail", "com.app.missing"), outcome.failedPackages)
    }

    @Test
    fun freezePolicyProtectsArkitakAndSystemAlwaysAndPhoneByDefault() {
        val self = "com.arkitak.assistant"
        assertEquals(
            FreezePolicy.ProtectionReason.SELF_ARKITAK,
            FreezePolicy.classifyProtection("com.arkitak.assistant", self, includePhoneOverride = true)
        )
        assertEquals(
            FreezePolicy.ProtectionReason.SELF_ARKITAK,
            FreezePolicy.classifyProtection("com.jarvis.assistant", self, includePhoneOverride = true)
        )
        assertFalse(
            FreezePolicy.canFreezePackage("com.arkitak.assistant", self, includePhoneOverride = true)
        )

        // Phone / Dialer protected by default
        assertEquals(
            FreezePolicy.ProtectionReason.PHONE_DIALER_DEFAULT_SAFE,
            FreezePolicy.classifyProtection(
                packageName = "com.google.android.dialer",
                selfPackage = self,
                defaultDialerPkg = "com.google.android.dialer",
                includePhoneOverride = false
            )
        )
        // Allowed ONLY when owner explicitly overrides
        assertEquals(
            FreezePolicy.ProtectionReason.NONE,
            FreezePolicy.classifyProtection(
                packageName = "com.google.android.dialer",
                selfPackage = self,
                defaultDialerPkg = "com.google.android.dialer",
                includePhoneOverride = true
            )
        )

        // System, Shizuku, Launcher, IME, SMS always protected
        assertEquals(
            FreezePolicy.ProtectionReason.SHIZUKU_BRIDGE,
            FreezePolicy.classifyProtection("moe.shizuku.privileged.api", self)
        )
        assertEquals(
            FreezePolicy.ProtectionReason.LAUNCHER_OR_KEYBOARD,
            FreezePolicy.classifyProtection("com.sec.android.app.launcher", self, defaultLauncherPkg = "com.sec.android.app.launcher")
        )
        assertEquals(
            FreezePolicy.ProtectionReason.LAUNCHER_OR_KEYBOARD,
            FreezePolicy.classifyProtection("com.google.android.inputmethod.latin", self, defaultImePkg = "com.google.android.inputmethod.latin")
        )
        assertEquals(
            FreezePolicy.ProtectionReason.EMERGENCY_OR_SMS,
            FreezePolicy.classifyProtection("com.google.android.apps.messaging", self)
        )

        val (allowed, blocked) = FreezePolicy.filterFreezablePackages(
            candidates = listOf(
                "com.arkitak.assistant",
                "com.google.android.dialer",
                "com.pubg.imobile",
                "com.instagram.android",
                "com.zhiliaoapp.musically"
            ),
            selfPackage = self,
            defaultDialerPkg = "com.google.android.dialer",
            includePhoneOverride = false,
            activeGamePackage = "com.pubg.imobile"
        )
        assertEquals(listOf("com.instagram.android", "com.zhiliaoapp.musically"), allowed)
        assertEquals(FreezePolicy.ProtectionReason.SELF_ARKITAK, blocked["com.arkitak.assistant"])
        assertEquals(FreezePolicy.ProtectionReason.PHONE_DIALER_DEFAULT_SAFE, blocked["com.google.android.dialer"])
        assertNotNull(blocked["com.pubg.imobile"])
    }
}
