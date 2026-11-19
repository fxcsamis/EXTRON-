package com.jarvis.assistant.memory

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.Environment
import androidx.test.core.app.ApplicationProvider
import com.jarvis.assistant.data.memory.DeviceKnowledgeStore
import com.jarvis.assistant.data.memory.SdCardMemory
import com.jarvis.assistant.util.DeviceProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowEnvironment
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DeviceKnowledgeStoreRobolectricTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        try {
            ShadowEnvironment.setExternalStorageState(Environment.MEDIA_MOUNTED)
            ctx.getExternalFilesDirs(null).filterNotNull().forEach { dir ->
                dir.mkdirs()
                ShadowEnvironment.setExternalStorageState(dir, Environment.MEDIA_MOUNTED)
            }
        } catch (_: Throwable) {
        }
        DeviceKnowledgeStore.resetMemoryCacheForTests()
        File(ctx.filesDir, "device_knowledge.json").delete()
        SdCardMemory.readableDirs(ctx).forEach { dir ->
            File(dir, "device_knowledge.json").delete()
            File(dir, "device_knowledge.prev.json").delete()
        }
        installFakePackage("com.example.notes", "Field Notes", versionName = "1.0", versionCode = 1L, isSystem = false)
        installFakePackage("com.android.chrome", "Chrome", versionName = "120.0", versionCode = 120L, isSystem = true)
    }

    private fun installFakePackage(
        pkg: String,
        label: String,
        versionName: String,
        versionCode: Long,
        isSystem: Boolean,
        lastUpdateTime: Long = 1000L
    ) {
        val ai = ApplicationInfo().apply {
            packageName = pkg
            name = label
            nonLocalizedLabel = label
            flags = if (isSystem) ApplicationInfo.FLAG_SYSTEM else 0
            enabled = true
        }
        @Suppress("DEPRECATION")
        val pi = PackageInfo().apply {
            packageName = pkg
            this.versionName = versionName
            this.versionCode = versionCode.toInt()
            longVersionCode = versionCode
            firstInstallTime = 1000L
            this.lastUpdateTime = lastUpdateTime
            applicationInfo = ai
        }
        Shadows.shadowOf(ctx.packageManager).installPackage(pi)
    }

    @Test
    fun firstSetup_runsFullScanOnce_andSubsequentStartsDoNotRepeatFullScan() {
        assertTrue(DeviceProfile.needsFullScan(ctx))

        val first = DeviceKnowledgeStore.ensureInitialized(ctx)
        assertTrue(first.fullScanRan)
        assertFalse(DeviceProfile.needsFullScan(ctx))

        val snap1 = DeviceKnowledgeStore.getSnapshot(ctx)
        assertNotNull(snap1)
        assertEquals(1, snap1!!.fullScanCount)
        assertTrue(snap1.apps.containsKey("com.example.notes"))
        assertEquals("Field Notes", snap1.apps["com.example.notes"]?.appName)

        // Simulate app restart by clearing in-memory cache while preserving persisted disk JSON
        DeviceKnowledgeStore.resetMemoryCacheForTests()
        assertFalse(DeviceProfile.needsFullScan(ctx))

        val second = DeviceKnowledgeStore.ensureInitialized(ctx)
        assertFalse("Subsequent startup must NOT repeat full scan", second.fullScanRan)
        val snap2 = DeviceKnowledgeStore.getSnapshot(ctx)!!
        assertEquals(1, snap2.fullScanCount)
    }

    @Test
    fun incrementalPackageEvents_updateAddedUpdatedRemovedWithoutFullScan() {
        DeviceKnowledgeStore.ensureInitialized(ctx)

        // Install new app -> single package add broadcast
        installFakePackage("com.example.music", "Music Wave", versionName = "2.1", versionCode = 21L, isSystem = false)
        val addedChanged = DeviceKnowledgeStore.onPackageChanged(ctx, "com.example.music", Intent.ACTION_PACKAGE_ADDED)
        assertTrue(addedChanged)

        val afterAdd = DeviceKnowledgeStore.getSnapshot(ctx)!!
        assertEquals(1, afterAdd.fullScanCount)
        assertEquals(1, afterAdd.deltaUpdateCount)
        assertEquals("2.1", afterAdd.apps["com.example.music"]?.versionName)

        // Update existing app -> version increments incrementally
        installFakePackage("com.example.music", "Music Wave", versionName = "2.2", versionCode = 22L, isSystem = false, lastUpdateTime = 2000L)
        val replacedChanged = DeviceKnowledgeStore.onPackageChanged(ctx, "com.example.music", Intent.ACTION_PACKAGE_REPLACED)
        assertTrue(replacedChanged)

        val afterUpdate = DeviceKnowledgeStore.getSnapshot(ctx)!!
        assertEquals(1, afterUpdate.fullScanCount)
        assertEquals(2, afterUpdate.deltaUpdateCount)
        assertEquals("2.2", afterUpdate.apps["com.example.music"]?.versionName)

        // Remove app -> deleted incrementally
        Shadows.shadowOf(ctx.packageManager).removePackage("com.example.music")
        val removedChanged = DeviceKnowledgeStore.onPackageChanged(ctx, "com.example.music", Intent.ACTION_PACKAGE_REMOVED)
        assertTrue(removedChanged)

        val afterRemove = DeviceKnowledgeStore.getSnapshot(ctx)!!
        assertEquals(1, afterRemove.fullScanCount)
        assertEquals(3, afterRemove.deltaUpdateCount)
        assertNull(afterRemove.apps["com.example.music"])
        assertFalse(DeviceProfile.needsFullScan(ctx))
    }

    @Test
    fun reinstallRecovery_restoresPersistedStoreFromSdMirrorWithoutRescan() {
        DeviceKnowledgeStore.ensureInitialized(ctx)
        val initialSnap = DeviceKnowledgeStore.getSnapshot(ctx)!!
        assertEquals(1, initialSnap.fullScanCount)

        // Confirm SD/external mirror file exists or seed mirror explicitly, then simulate local wipe (uninstall)
        val localFile = File(ctx.filesDir, "device_knowledge.json")
        assertTrue(localFile.exists())
        val targets = SdCardMemory.allTargets(ctx)
        assertTrue("Expected at least one app-external backup directory", targets.isNotEmpty())
        targets.forEach { target ->
            target.dir.mkdirs()
            localFile.copyTo(File(target.dir, "device_knowledge.json"), overwrite = true)
        }

        assertTrue(localFile.delete())
        DeviceKnowledgeStore.resetMemoryCacheForTests()

        // Re-initializing after local wipe restores saved DB rather than running another full scan
        val recovered = DeviceKnowledgeStore.ensureInitialized(ctx)
        assertFalse(recovered.fullScanRan)
        val restoredSnap = DeviceKnowledgeStore.getSnapshot(ctx)!!
        assertEquals(1, restoredSnap.fullScanCount)
        assertTrue(restoredSnap.apps.containsKey("com.example.notes"))
        assertTrue(DeviceKnowledgeStore.searchApps(ctx, "Notes").any { it.packageName == "com.example.notes" })
    }

    @Test
    fun deviceProfileScanWithReport_runsFullScanOnceAndReconcilesDeltasAfterward() {
        val firstReport = DeviceProfile.scanWithReport(ctx, forceRescan = false)
        assertTrue(firstReport.isNotEmpty())
        assertEquals(1, DeviceKnowledgeStore.getSnapshot(ctx)!!.fullScanCount)

        // Second call (e.g. reopening SetupActivity) must NOT re-run full scan
        installFakePackage("com.example.reader", "Reader", versionName = "1.0", versionCode = 1L, isSystem = false)
        val secondReport = DeviceProfile.scanWithReport(ctx, forceRescan = false)
        assertTrue(secondReport.any { it.ok && it.detail.contains("Cached deep scan verified") })
        val snap = DeviceKnowledgeStore.getSnapshot(ctx)!!
        assertEquals(1, snap.fullScanCount)
        assertTrue(snap.apps.containsKey("com.example.reader"))
    }
}

