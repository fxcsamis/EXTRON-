package com.jarvis.assistant.shizuku.server

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ShizukuStarterCommandTest {

    @Test
    fun buildLaunchCommand_neverUsesSelfKillingPkillAndIncludesSafeProcCleanup() {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        ctx.applicationInfo.sourceDir = "/data/app/com.arkitak.assistant/base.apk"
        ctx.applicationInfo.splitSourceDirs = arrayOf(
            "/data/app/com.arkitak.assistant/split_config.arm64_v8a.apk"
        )

        val cmd = ShizukuStarter.buildLaunchCommand(ctx)
        assertFalse(
            "Launch command must NEVER use pkill -f because outer sh -c cmdline contains ArkitakShizukuServerMain",
            cmd.contains("pkill")
        )
        assertFalse(
            "Launch command must NEVER scan /proc/[0-9]* in shell (forks ~1500 subshells and causes ADB Read timed out)",
            cmd.contains("/proc/[0-9]*")
        )
        assertTrue(cmd.contains("PID_FILE"))
        assertTrue(cmd.contains("pidof"))
        assertTrue(cmd.contains("\$\$"))
        assertTrue(cmd.contains("\$PPID"))
        assertTrue(cmd.contains("ArkitakShizukuServerMain"))
        assertTrue(cmd.contains("/data/app/com.arkitak.assistant/base.apk:/data/app/com.arkitak.assistant/split_config.arm64_v8a.apk"))
        assertTrue(cmd.contains("LAUNCH_OK"))
        assertTrue(cmd.contains("LAUNCH_EXITED"))
        assertTrue(cmd.endsWith("echo LAUNCHED"))
    }

    @Test
    fun cleanupSnippet_executedInsideRealShC_neverKillsOuterShellContainingMainClassName() {
        val probeCmd = "${ShizukuStarter.buildCleanupSnippet()}; " +
            "# com.jarvis.assistant.shizuku.server.ArkitakShizukuServerMain --nice-name=shizuku_server\n" +
            "echo SHELL_SURVIVED"
        val proc = ProcessBuilder("sh", "-c", probeCmd).redirectErrorStream(true).start()
        assertTrue("sh -c timed out", proc.waitFor(5, TimeUnit.SECONDS))
        val out = proc.inputStream.bufferedReader().readText()
        assertEquals("Outer sh -c should exit 0, output=$out", 0, proc.exitValue())
        assertTrue("Outer sh -c must survive cleanup and print marker; got: $out", out.contains("SHELL_SURVIVED"))
    }

    @Test
    fun userServiceMainClass_isPackagedInsideApk() {
        val cls = Class.forName(ArkitakUserServiceMain::class.java.name)
        val mainMethod = cls.getMethod("main", Array<String>::class.java)
        assertTrue(java.lang.reflect.Modifier.isStatic(mainMethod.modifiers))
    }

    @Test
    fun adbKey_getOrCreate_cachesInstanceForPreferenceStore() {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val prefs = ctx.getSharedPreferences("arkitak_shizuku_adb_test", Context.MODE_PRIVATE)
        val first = com.jarvis.assistant.shizuku.adb.AdbKey.getOrCreate(
            com.jarvis.assistant.shizuku.adb.PreferenceAdbKeyStore(prefs),
            "ARKITAK"
        )
        val second = com.jarvis.assistant.shizuku.adb.AdbKey.getOrCreate(
            com.jarvis.assistant.shizuku.adb.PreferenceAdbKeyStore(prefs),
            "ARKITAK"
        )
        assertTrue(first === second)
    }
}
