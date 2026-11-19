package com.jarvis.assistant.util

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
import androidx.core.content.ContextCompat
import com.jarvis.assistant.data.memory.DeviceKnowledgeStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Coordinates the one-time deep device scan and incremental delta synchronization via
 * [DeviceKnowledgeStore].
 *
 * - First run: performs one deep scan of hardware, OS, storage, and installed apps.
 * - Subsequent runs, updates, and reboots: loads the persisted structured database (including
 *   SD-card restore if reinstalled) and synchronizes ONLY added / updated / removed packages.
 */
object DeviceProfile {

    private const val TAG = "DeviceProfile"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var appContext: Application? = null

    @Volatile
    private var syncJob: Job? = null

    @Volatile
    private var started = false

    fun init(app: Application) {
        if (started) return
        started = true
        appContext = app

        // Restore or run one-time scan, or reconcile incremental deltas on subsequent launches.
        syncJob?.cancel()
        syncJob = scope.launch {
            try {
                DeviceKnowledgeStore.ensureInitialized(app)
            } catch (e: Exception) {
                Log.w(TAG, "Device knowledge init failed: ${e.message}")
            }
        }

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val pkg = intent.data?.schemeSpecificPart.orEmpty()
                val action = intent.action
                Log.i(TAG, "Incremental package event: $action pkg=$pkg")
                if (pkg.isNotBlank()) {
                    scope.launch {
                        delay(400L)
                        try {
                            DeviceKnowledgeStore.onPackageChanged(app, pkg, action)
                        } catch (e: Exception) {
                            Log.w(TAG, "Incremental update failed for $pkg: ${e.message}")
                        }
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }
        try {
            ContextCompat.registerReceiver(app, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
        } catch (e: Exception) {
            Log.w(TAG, "Could not register package receiver: ${e.message}")
        }
    }

    /** Text added to the system prompt (empty until the first scan finished or restored). */
    fun promptSection(): String {
        val ctx = appContext ?: try {
            com.jarvis.assistant.JarvisApp.instance.applicationContext
        } catch (_: Exception) {
            null
        } ?: return ""
        val summary = DeviceKnowledgeStore.buildPromptSummary(ctx)
        return if (summary.isBlank()) ""
        else "[DEVICE PROFILE - persistent structured device database; use it directly instead of re-asking]:\n$summary\n"
    }

    fun installedAppCount(): Int {
        val ctx = appContext ?: try {
            com.jarvis.assistant.JarvisApp.instance.applicationContext
        } catch (_: Exception) {
            null
        } ?: return 0
        return DeviceKnowledgeStore.installedAppCount(ctx)
    }

    /** One line of the scan status list shown in Setup / Test Mode. */
    data class ScanStep(val name: String, val ok: Boolean, val detail: String, val ms: Long)

    @Volatile
    var lastReport: List<ScanStep> = emptyList()
        private set

    /**
     * Runs a deep scan ONLY when not yet completed (or [forceRescan] is explicitly requested);
     * subsequent calls reconcile incremental package/storage deltas without re-scanning the full device.
     */
    fun scanWithReport(context: Context, forceRescan: Boolean = false): List<ScanStep> {
        val app = context.applicationContext
        if (forceRescan || !DeviceKnowledgeStore.hasCompletedInitialScan(app)) {
            rescan(app)
            return lastReport
        }
        val start = System.currentTimeMillis()
        val deltaReport = try {
            val res = DeviceKnowledgeStore.reconcileDeltas(app)
            val count = DeviceKnowledgeStore.installedAppCount(app)
            listOf(
                ScanStep(
                    "Device knowledge memory",
                    true,
                    "Cached deep scan verified ($count apps; +${res.added} added, -${res.removed} removed, ${res.updated} updated)",
                    (System.currentTimeMillis() - start).coerceAtLeast(1L)
                )
            )
        } catch (e: Exception) {
            listOf(ScanStep("Device knowledge memory", false, "${e.javaClass.simpleName}: ${e.message}", 0L))
        }
        lastReport = deltaReport
        return deltaReport
    }

    /** True ONLY when no initial deep scan (local or SD backup) has completed yet. */
    fun needsFullScan(context: Context): Boolean =
        !DeviceKnowledgeStore.hasCompletedInitialScan(context.applicationContext)

    fun rescan(context: Context) {
        val report = ArrayList<ScanStep>()
        try {
            val app = context.applicationContext
            DeviceKnowledgeStore.performFullScan(app, report)
            Log.i(TAG, "Device knowledge scan completed (${DeviceKnowledgeStore.installedAppCount(app)} apps)")
        } catch (e: Exception) {
            report.add(ScanStep("Scan", false, "${e.javaClass.simpleName}: ${e.message}", 0L))
            Log.e(TAG, "Device scan failed: ${e.message}")
        }
        lastReport = report
    }
}
