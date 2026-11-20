package com.jarvis.assistant.shizuku

import android.content.Context
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import com.jarvis.assistant.audio.OwnerVoiceManager
import com.jarvis.assistant.audio.auth.VoicePermission
import com.jarvis.assistant.audio.auth.VoicePermissionPolicy
import com.jarvis.assistant.audio.auth.VoiceRole
import com.jarvis.assistant.audio.auth.VoiceSecurityGate
import com.jarvis.assistant.data.preferences.AppPreferences
import com.jarvis.assistant.remote.SensitiveRemoteToolPolicy
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ShizukuPermissionAndVoiceControlTest {

    private lateinit var context: Context
    private val binderFlagUpdates = mutableListOf<Triple<Int, Int, Int>>()
    private val binderDispatches = mutableListOf<Triple<Int, Int, Boolean>>()
    private lateinit var store: ShizukuPermissionStore

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        binderFlagUpdates.clear()
        binderDispatches.clear()
        store = ShizukuPermissionStore(
            context = context,
            binderBridge = BinderBridge(
                isAlive = { true },
                updateFlagsForUid = { uid, mask, value -> binderFlagUpdates.add(Triple(uid, mask, value)) },
                getFlagsForUid = { _, _ -> 0 },
                dispatchConfirmationResult = { uid, reqCode, _, bundle ->
                    binderDispatches.add(Triple(uid, reqCode, bundle.getBoolean("allowed", true)))
                }
            )
        )
        store.clearAllForTest()
    }

    @After
    fun tearDown() {
        store.clearAllForTest()
        VoiceSecurityGate.resetCountersForTest()
    }

    @Test
    fun unrequestedAppsAreNeverListedAsPending() {
        assertTrue(store.getPendingRequests().isEmpty())
        assertEquals(ShizukuAccessStatus.NOT_REQUESTED, store.getStatusForPackage("com.whatsapp"))
    }

    @Test
    fun grantPendingByVoice_matchesFuzzyNamePushesBinderAndClearsPending() {
        store.onIncomingPermissionRequest(uid = 10250, pid = 2001, requestCode = 7, packageName = "com.termux", appLabel = "Termux")
        store.onIncomingPermissionRequest(uid = 10251, pid = 2002, requestCode = 8, packageName = "bin.mt.plus", appLabel = "MT Manager")
        assertEquals(2, store.getPendingRequests().size)

        val granted = store.grantPendingByVoice("termux")
        assertTrue(granted.optBoolean("success", false))
        assertTrue(granted.optBoolean("granted", false))
        assertEquals("com.termux", granted.optString("package_name"))
        assertEquals(1, store.getPendingRequests().size)
        assertEquals(1, store.getGrantedApps().size)
        assertEquals(ShizukuAccessStatus.GRANTED, store.getStatusForPackage("com.termux"))
        assertTrue(binderFlagUpdates.any { it.first == 10250 })
        assertTrue(binderDispatches.any { it.first == 10250 })
    }

    @Test
    fun denyPendingByVoice_returnsExactMessageWhenNotPendingAndClarifiesWhenAmbiguous() {
        store.onIncomingPermissionRequest(uid = 10301, pid = 3001, requestCode = 1, packageName = "com.example.foo1", appLabel = "File Cleaner One")
        store.onIncomingPermissionRequest(uid = 10302, pid = 3002, requestCode = 2, packageName = "com.example.foo2", appLabel = "File Cleaner Two")

        val ambiguous = store.grantPendingByVoice("File Cleaner")
        assertFalse(ambiguous.optBoolean("success", true))
        assertTrue(ambiguous.optBoolean("ambiguous", false))
        assertEquals(2, store.getPendingRequests().size)

        val missing = store.denyPendingByVoice("Instagram")
        assertFalse(missing.optBoolean("success", true))
        assertEquals("No pending Shizuku request from Instagram, My King.", missing.optString("message"))

        val denied = store.denyPendingByVoice("File Cleaner One")
        assertTrue(denied.optBoolean("success", false))
        assertTrue(denied.optBoolean("denied", false))
        assertEquals(ShizukuAccessStatus.DENIED, store.getStatusForPackage("com.example.foo1"))
        assertEquals(1, store.getPendingRequests().size)
    }

    @Test
    fun voiceSecurityAndRemotePolicyProtectGrantAndDenyShizukuTools() {
        assertEquals(VoicePermission.SYSTEM_ADMIN, VoicePermissionPolicy.permissionForTool("grant_shizuku_access"))
        assertEquals(VoicePermission.SYSTEM_ADMIN, VoicePermissionPolicy.permissionForTool("deny_shizuku_access"))
        assertEquals(VoicePermission.SYSTEM_ADMIN, VoicePermissionPolicy.permissionForTool("shizuku"))
        assertTrue(VoicePermission.SYSTEM_ADMIN in VoicePermissionPolicy.OWNER_ONLY_PERMISSIONS)

        assertTrue("grant_shizuku_access" in VoicePermissionPolicy.SENSITIVE_TOOLS)
        assertTrue("deny_shizuku_access" in VoicePermissionPolicy.SENSITIVE_TOOLS)
        assertTrue("shizuku" in VoicePermissionPolicy.SENSITIVE_TOOLS)

        assertFalse(
            VoicePermissionPolicy.isAllowed(
                VoiceRole.TRUSTED_SECONDARY,
                setOf(VoicePermission.SYSTEM_ADMIN),
                VoicePermission.SYSTEM_ADMIN
            )
        )
        assertTrue(
            VoicePermissionPolicy.isAllowed(
                VoiceRole.PRIMARY_OWNER,
                emptySet(),
                VoicePermission.SYSTEM_ADMIN
            )
        )

        assertTrue(SensitiveRemoteToolPolicy.isSensitive("grant_shizuku_access"))
        assertTrue(SensitiveRemoteToolPolicy.isSensitive("deny_shizuku_access"))
        assertTrue(SensitiveRemoteToolPolicy.isSensitive("shizuku"))

        val prefs = AppPreferences(context)
        val vec = FloatArray(16) { if (it == 0) 1f else 0f }
        prefs.isOwnerVoiceEnabled = true
        prefs.saveAdaptedOwnerVoice(vec, listOf(vec))
        prefs.ownerVoiceThreshold = OwnerVoiceManager.DEFAULT_THRESHOLD

        val blocked = VoiceSecurityGate.authorizeSensitiveOperation(
            ctx = context,
            prefs = prefs,
            toolName = "grant_shizuku_access",
            toolArgs = JSONObject().put("app_name", "Termux"),
            speakerVector = null,
            pcmAudio = null,
            isTurnOwnerVerified = false,
            lastMatchDistance = 0.9f,
            lastThreshold = 0.35f,
            lastMatchAgeMs = 1000L
        )
        assertFalse(blocked.allowed)

        assertEquals("grant_shizuku_access", ShizukuTool.grantAccessDeclaration().optString("name"))
        assertEquals("deny_shizuku_access", ShizukuTool.denyAccessDeclaration().optString("name"))
    }
}
