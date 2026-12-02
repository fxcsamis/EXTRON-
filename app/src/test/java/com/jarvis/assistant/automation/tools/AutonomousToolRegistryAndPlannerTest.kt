package com.jarvis.assistant.automation.tools

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.jarvis.assistant.automation.agent.AutonomousToolPlanner
import com.jarvis.assistant.data.model.GeminiConstants
import com.jarvis.assistant.util.PromptGenerator
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AutonomousToolRegistryAndPlannerTest {

    private lateinit var context: Context
    private lateinit var tempSdDir: File
    private lateinit var internalFile: File

    private fun makeFakeDecl(name: String, desc: String, paramName: String = "target"): JSONObject =
        JSONObject().apply {
            put("name", name)
            put("description", desc)
            put("parameters", JSONObject().apply {
                put("type", "OBJECT")
                put("properties", JSONObject().apply {
                    put(paramName, JSONObject().apply {
                        put("type", "STRING")
                        put("description", "Parameter $paramName for $name")
                    })
                })
                put("required", JSONArray().put(paramName))
            })
        }

    private fun sampleEnv(
        locked: Boolean = false,
        hasPin: Boolean = true,
        a11y: Boolean = true,
        shizuku: Boolean = true,
        net: Boolean = true
    ) = PersistentToolRegistry.LiveEnvSnapshot(
        isDeviceLocked = locked,
        isScreenInteractive = !locked,
        hasSavedVaultPin = hasPin,
        accessibilityReady = a11y,
        shizukuReady = shizuku,
        networkConnected = net,
        allFilesGranted = true,
        notificationListenerGranted = true,
        overlayGranted = true,
        foregroundPackage = "com.android.launcher3",
        missingRuntimePermissions = emptySet()
    )

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PersistentToolRegistry.resetForTest()
        tempSdDir = File(context.cacheDir, "fake_sdcard_arkitak_memory").apply {
            deleteRecursively()
            mkdirs()
        }
        internalFile = File(context.filesDir, PersistentToolRegistry.INTERNAL_FILE).apply { delete() }
        File(context.filesDir, PersistentToolRegistry.INTERNAL_PREV_FILE).delete()
        PersistentToolRegistry.sdTargetDirsProvider = { listOf(tempSdDir) }
        PersistentToolRegistry.sdReadableDirsProvider = { listOf(tempSdDir) }
    }

    @After
    fun tearDown() {
        PersistentToolRegistry.resetForTest()
        tempSdDir.deleteRecursively()
        internalFile.delete()
        File(context.filesDir, PersistentToolRegistry.INTERNAL_PREV_FILE).delete()
    }

    @Test
    fun firstScanPersistsFullCatalogToInternalAndSdCardAndReusesCacheWithoutRescanning() {
        var now = 1_000_000L
        PersistentToolRegistry.clockMs = { now }
        PersistentToolRegistry.envProbe = { sampleEnv() }
        PersistentToolRegistry.appVersionProvider = { 200L to "2.0.0" }

        val firstReport = PersistentToolRegistry.syncIfNeeded(context)
        assertEquals(SyncMode.FULL_FIRST_SCAN, firstReport.delta.syncMode)
        assertTrue(firstReport.document.tools.size >= 50)
        assertEquals(firstReport.document.tools.size, firstReport.delta.addedIds.size)
        assertTrue(internalFile.exists())
        val sdCopy = File(tempSdDir, PersistentToolRegistry.SD_FILE)
        assertTrue(sdCopy.exists())

        // Verify full structured fields are stored for real tools
        val openApp = firstReport.document.tools["open_app"]
        assertNotNull(openApp)
        assertTrue(openApp!!.preconditions.requiresUnlockedScreen)
        assertTrue(openApp.howToExecute.parameters.any { it.name == "app_name" && it.required })
        assertTrue(openApp.schemaHash.length == 64)
        assertEquals(1_000_000L, openApp.firstRegisteredAt)

        // Second launch with no changes: reuses 100% of saved registry entries without re-scanning
        now = 2_000_000L
        val secondReport = PersistentToolRegistry.syncIfNeeded(context)
        assertEquals(SyncMode.REUSED_CACHE, secondReport.delta.syncMode)
        assertEquals(firstReport.document.tools.size, secondReport.delta.reusedIds.size)
        assertTrue(secondReport.delta.addedIds.isEmpty())
        assertTrue(secondReport.delta.updatedIds.isEmpty())
        assertTrue(secondReport.delta.removedIds.isEmpty())
        assertEquals(1_000_000L, secondReport.document.tools["open_app"]!!.firstRegisteredAt)
    }

    @Test
    fun differentialApkUpdateProcessesOnlyAddedModifiedAndRemovedTools() {
        var now = 10_000L
        PersistentToolRegistry.clockMs = { now }
        PersistentToolRegistry.envProbe = { sampleEnv() }
        PersistentToolRegistry.appVersionProvider = { 100L to "1.0.0" }

        val initial20 = (1..20).map { i ->
            makeFakeDecl("tool_$i", "Initial description for tool $i")
        }
        PersistentToolRegistry.declarationSource = { initial20 }

        val first = PersistentToolRegistry.syncIfNeeded(context)
        assertEquals(SyncMode.FULL_FIRST_SCAN, first.delta.syncMode)
        assertEquals(20, first.delta.addedIds.size)

        // Simulate APK update: 18 unchanged, 1 modified (tool_2), 1 removed (tool_20), 5 brand-new (tool_21..25)
        now = 50_000L
        PersistentToolRegistry.appVersionProvider = { 105L to "1.5.0" }
        val updatedCatalog = buildList {
            for (i in 1..19) {
                if (i == 2) {
                    add(makeFakeDecl("tool_2", "Updated v1.5 description for tool 2", "extra_arg"))
                } else {
                    add(makeFakeDecl("tool_$i", "Initial description for tool $i"))
                }
            }
            for (i in 21..25) {
                add(makeFakeDecl("tool_$i", "Brand new capability added in v1.5 for $i"))
            }
        }
        PersistentToolRegistry.declarationSource = { updatedCatalog }

        val updateReport = PersistentToolRegistry.syncIfNeeded(context)
        assertEquals(SyncMode.DIFFERENTIAL_UPDATE, updateReport.delta.syncMode)
        assertEquals(18, updateReport.delta.reusedIds.size)
        assertEquals(5, updateReport.delta.addedIds.size)
        assertEquals(listOf("tool_2"), updateReport.delta.updatedIds)
        assertEquals(listOf("tool_20"), updateReport.delta.removedIds)
        assertEquals(24, updateReport.document.tools.size)

        // Unchanged tool kept its original firstRegisteredAt and lastUpdatedAt from v1.0.0
        val unchanged = updateReport.document.tools["tool_1"]!!
        assertEquals(10_000L, unchanged.firstRegisteredAt)
        assertEquals(10_000L, unchanged.lastUpdatedAt)
        assertEquals(1, unchanged.toolRevision)

        // Modified tool incremented revision and updated timestamp
        val modified = updateReport.document.tools["tool_2"]!!
        assertEquals(10_000L, modified.firstRegisteredAt)
        assertEquals(50_000L, modified.lastUpdatedAt)
        assertEquals(2, modified.toolRevision)

        // New tool got new timestamps
        val added = updateReport.document.tools["tool_25"]!!
        assertEquals(50_000L, added.firstRegisteredAt)
        assertEquals(1, added.toolRevision)
    }

    @Test
    fun recoversFromSdCardAfterInternalWipeAndRebuildsIfCorrupted() {
        PersistentToolRegistry.envProbe = { sampleEnv() }
        PersistentToolRegistry.appVersionProvider = { 200L to "2.0.0" }
        val decls = (1..8).map { makeFakeDecl("cap_$it", "Capability $it") }
        PersistentToolRegistry.declarationSource = { decls }

        PersistentToolRegistry.syncIfNeeded(context)
        assertTrue(internalFile.exists())
        val sdCopy = File(tempSdDir, PersistentToolRegistry.SD_FILE)
        assertTrue(sdCopy.exists())

        // Simulate app reinstall wiping internal storage while SD card backup survives
        internalFile.delete()
        File(context.filesDir, PersistentToolRegistry.INTERNAL_PREV_FILE).delete()
        PersistentToolRegistry.syncIfNeeded(context) // ensure clean memory reload below via reset + re-attach
        PersistentToolRegistry.resetForTest()
        PersistentToolRegistry.sdTargetDirsProvider = { listOf(tempSdDir) }
        PersistentToolRegistry.sdReadableDirsProvider = { listOf(tempSdDir) }
        PersistentToolRegistry.declarationSource = { decls }
        PersistentToolRegistry.envProbe = { sampleEnv() }
        PersistentToolRegistry.appVersionProvider = { 200L to "2.0.0" }
        internalFile.delete()
        File(context.filesDir, PersistentToolRegistry.INTERNAL_PREV_FILE).delete()

        val restored = PersistentToolRegistry.syncIfNeeded(context)
        assertTrue(restored.delta.restoredFromSdCard)
        assertEquals(SyncMode.REUSED_CACHE, restored.delta.syncMode)
        assertEquals(8, restored.delta.reusedIds.size)

        // Now corrupt ALL copies and verify automatic integrity-check failure recovery
        internalFile.writeText("{corrupted-json")
        File(context.filesDir, PersistentToolRegistry.INTERNAL_PREV_FILE).writeText("{bad-prev")
        sdCopy.writeText("{\"schemaVersion\":1,\"integritySha256\":\"deadbeef\",\"tools\":[]}")
        File(tempSdDir, PersistentToolRegistry.SD_PREV_FILE).delete()

        val recovered = PersistentToolRegistry.syncIfNeeded(context)
        assertEquals(SyncMode.RECOVERED_CORRUPTED, recovered.delta.syncMode)
        assertTrue(recovered.delta.recoveredFromCorruption)
        assertEquals(8, recovered.document.tools.size)
    }

    @Test
    fun autonomousPlannerChainsUnlockBeforeOpenAppWhenPhoneIsLockedAndSkipsWhenUnlocked() {
        PersistentToolRegistry.envProbe = { sampleEnv(locked = true, hasPin = true, a11y = true) }
        PersistentToolRegistry.syncIfNeeded(context)

        val lockedPlan = AutonomousToolPlanner.plan(
            context,
            "আমার ফোনে Telegram Open করো",
            envOverride = sampleEnv(locked = true, hasPin = true, a11y = true)
        )
        assertTrue(lockedPlan.steps.size >= 2)
        assertEquals("unlock_phone", lockedPlan.steps[0].toolId)
        assertTrue(lockedPlan.steps[0].isPrerequisite)
        val openStep = lockedPlan.steps.firstOrNull { it.toolId == "open_app" }
        assertNotNull(openStep)
        assertEquals("Telegram", openStep!!.suggestedArgs.optString("app_name"))
        assertTrue(openStep.dependsOn.contains(lockedPlan.steps[0].stepId))

        // Same user request when phone is ALREADY unlocked: does NOT insert unlock_phone
        val unlockedPlan = AutonomousToolPlanner.plan(
            context,
            "আমার ফোনে Telegram Open করো",
            envOverride = sampleEnv(locked = false, hasPin = true, a11y = true)
        )
        assertFalse(unlockedPlan.steps.any { it.toolId == "unlock_phone" })
        assertEquals("open_app", unlockedPlan.steps[0].toolId)
        assertEquals("Telegram", unlockedPlan.steps[0].suggestedArgs.optString("app_name"))
    }

    @Test
    fun autonomousPlannerRecoversDynamicallyOnUnexpectedLockAndAccessibilityFallback() = runBlocking {
        PersistentToolRegistry.envProbe = { sampleEnv(locked = false, a11y = true, shizuku = true) }
        PersistentToolRegistry.syncIfNeeded(context)

        val plan = AutonomousToolPlanner.plan(
            context,
            "Telegram Open করো",
            envOverride = sampleEnv(locked = false, a11y = true, shizuku = true)
        )

        var unlockedRuntime = false
        val executedTools = mutableListOf<String>()
        val outcome = AutonomousToolPlanner.executePlan(context, plan) { toolId, args ->
            executedTools += toolId
            when (toolId) {
                "open_app" -> if (!unlockedRuntime) {
                    JSONObject().put("success", false).put("locked", true).put("message", "Device became locked")
                } else {
                    JSONObject().put("success", true).put("verified", true).put("message", "Opened ${args.optString("app_name")}")
                }
                "unlock_phone" -> {
                    unlockedRuntime = true
                    JSONObject().put("success", true).put("verified", true).put("message", "Unlocked")
                }
                "inspect_screen" -> {
                    // Fail primary inspect_screen once -> planner adapts dynamically to fallbackToolId (shizuku_automation)
                    JSONObject().put("success", false).put("message", "Accessibility window busy")
                }
                "shizuku_automation" -> {
                    JSONObject().put("success", true).put("verified", true).put("message", "Verified Telegram in foreground via Shizuku")
                }
                else -> JSONObject().put("success", true)
            }
        }

        assertTrue(outcome.completed)
        assertEquals(2, outcome.adaptedCount)
        assertEquals(
            listOf("open_app", "unlock_phone", "open_app", "inspect_screen", "shizuku_automation"),
            executedTools
        )
    }

    @Test
    fun architectIntegrationAndDomainPlanningWorks() {
        PersistentToolRegistry.envProbe = { sampleEnv(locked = false, a11y = true, shizuku = true, net = true) }
        PersistentToolRegistry.syncIfNeeded(context)

        val arkitakPrompt = PromptGenerator.generateSystemPrompt(
            personality = GeminiConstants.PERSONALITY_ARKITAK,
            userName = "Shanto"
        )
        assertTrue(arkitakPrompt.contains("ARKITAK — THE ARCHITECT"))
        assertTrue(arkitakPrompt.contains("[ARKITAK — THE ARCHITECT: INTEGRATED 16-PHASE INTELLIGENCE SYSTEM]"))
        assertTrue(arkitakPrompt.contains("[PERSISTENT TOOL REGISTRY & AUTONOMOUS DECISION CORE]"))

        val architectPrompt = PromptGenerator.generateSystemPrompt(
            personality = GeminiConstants.PERSONALITY_ARCHITECT,
            userName = "Shanto"
        )
        assertTrue(architectPrompt.contains("PERSONALITY: ARKITAK — THE ARCHITECT"))
        assertTrue(architectPrompt.contains("Think deeply. Research intelligently. Act responsibly. Verify everything. Deliver results."))

        val securityPlan = AutonomousToolPlanner.plan(
            context,
            "Run permission risk and security audit on my phone",
            envOverride = sampleEnv(locked = false, a11y = true, shizuku = true, net = true)
        )
        assertTrue(securityPlan.steps.any { it.toolId == "shizuku_permissions_audit" })

        val usagePlan = AutonomousToolPlanner.plan(
            context,
            "Check my screen time habit today",
            envOverride = sampleEnv(locked = false, a11y = true, shizuku = true, net = true)
        )
        assertTrue(usagePlan.steps.any { it.toolId == "guardian_get_daily_screen_time" || it.toolId == "app_usage" })

        val focusPlan = AutonomousToolPlanner.plan(
            context,
            "Activate Strike Mode focus session",
            envOverride = sampleEnv(locked = false, a11y = true, shizuku = true, net = true)
        )
        assertTrue(
            focusPlan.steps.any {
                it.toolId == "guardian_activate_strike_mode" ||
                    it.toolId == "guardian_start_focus" ||
                    it.toolId == "panic_mode" ||
                    it.toolId == "power_settings"
            }
        )
    }
}
