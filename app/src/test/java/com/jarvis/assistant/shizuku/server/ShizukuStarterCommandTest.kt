package com.jarvis.assistant.shizuku.server

import android.content.Context
import android.content.pm.ApplicationInfo
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ShizukuStarterCommandTest {

    @Test
    fun buildLaunchCommand_usesBracketedPatternSoPkillNeverKillsOuterShell() {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        ctx.applicationInfo.sourceDir = "/data/app/com.arkitak.assistant/base.apk"
        ctx.applicationInfo.splitSourceDirs = arrayOf(
            "/data/app/com.arkitak.assistant/split_config.arm64_v8a.apk"
        )

        val cmd = ShizukuStarter.buildLaunchCommand(ctx)
        assertFalse(
            "pkill -f must bracket class prefix so sh -c never kills itself",
            cmd.contains("pkill -f '${ArkitakShizukuServerMain::class.java.name}'") ||
                cmd.contains("pkill -9 -f '${ArkitakShizukuServerMain::class.java.name}'")
        )
        assertTrue(cmd.contains("pkill -9 -f '[c]om.jarvis.assistant.shizuku.server.ArkitakShizukuServerMain'"))
        assertTrue(cmd.contains("/data/app/com.arkitak.assistant/base.apk:/data/app/com.arkitak.assistant/split_config.arm64_v8a.apk"))
        assertTrue(cmd.contains("LAUNCH_OK"))
        assertTrue(cmd.contains("LAUNCH_EXITED"))
    }
}
