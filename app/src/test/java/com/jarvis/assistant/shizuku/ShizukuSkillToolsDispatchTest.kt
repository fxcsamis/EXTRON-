package com.jarvis.assistant.shizuku

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.jarvis.assistant.audio.auth.VoicePermission
import com.jarvis.assistant.audio.auth.VoicePermissionPolicy
import com.jarvis.assistant.longmem.LongMemory
import com.jarvis.assistant.remote.SensitiveRemoteToolPolicy
import com.jarvis.assistant.shizuku.tools.ShellEnv
import com.jarvis.assistant.shizuku.tools.ShizukuSkillTools
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ShizukuSkillToolsDispatchTest {

    private val stubEnv = object : ShellEnv {
        override fun isReady(): Boolean = true
        override fun uid(): Int = 2000
        override fun sdkInt(): Int = 34
        override fun exec(command: String, timeoutMs: Long): ShizukuManager.Result =
            ShizukuManager.Result(true, 0, "stub_ok")
    }

    @Test
    fun all7DomainToolsHaveSchemasPoliciesAndAuditRegistration() {
        val decls = ShizukuSkillTools.declarations()
        assertEquals(7, decls.size)

        val names = decls.map { it.optString("name") }.toSet()
        assertEquals(ShizukuSkillTools.ALL_TOOL_NAMES, names)

        for (d in decls) {
            val name = d.optString("name")
            val params = d.getJSONObject("parameters")
            assertEquals("OBJECT", params.optString("type"))
            assertTrue("Missing 'action' property in $name", params.getJSONObject("properties").has("action"))

            assertEquals(VoicePermission.SYSTEM_ADMIN, VoicePermissionPolicy.permissionForTool(name))
            assertTrue("$name must be in SENSITIVE_TOOLS", name in VoicePermissionPolicy.SENSITIVE_TOOLS)
            assertTrue("$name must be in SensitiveRemoteToolPolicy", SensitiveRemoteToolPolicy.isSensitive(name))
            assertTrue("$name must be in LongMemory.AUDITED_TOOLS", name in LongMemory.AUDITED_TOOLS)
        }
    }

    @Test
    fun dispatcherRoutesAll7ToolsAndRejectsUnknownTool() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()

        val calls = listOf(
            ShizukuSkillTools.TOOL_SYSTEM_CONTROL to JSONObject().put("action", "binder_services"),
            ShizukuSkillTools.TOOL_APP_INTELLIGENCE to JSONObject().put("action", "manifest_metadata").put("package", ctx.packageName),
            ShizukuSkillTools.TOOL_PERMISSIONS_AUDIT to JSONObject().put("action", "special_access_audit"),
            ShizukuSkillTools.TOOL_HARDWARE_BATTERY to JSONObject().put("action", "cpu_telemetry"),
            ShizukuSkillTools.TOOL_STORAGE_NETWORK to JSONObject().put("action", "storage_overview"),
            ShizukuSkillTools.TOOL_DIAGNOSTICS_UI_MEDIA to JSONObject().put("action", "boot_diagnostics"),
            ShizukuSkillTools.TOOL_AUTOMATION to JSONObject().put("action", "capability_matrix")
        )

        for ((tool, args) in calls) {
            val res = ShizukuSkillTools.handle(tool, ctx, args, stubEnv)
            assertTrue("Dispatch failed for $tool: $res", res.optBoolean("success", false))
        }

        val unknown = ShizukuSkillTools.handle("shizuku_nonexistent", ctx, JSONObject(), stubEnv)
        assertFalse(unknown.optBoolean("success", true))
    }
}
