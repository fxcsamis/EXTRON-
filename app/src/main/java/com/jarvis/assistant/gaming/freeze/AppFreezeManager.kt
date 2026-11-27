package com.jarvis.assistant.gaming.freeze

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.provider.Settings
import android.telecom.TelecomManager
import com.jarvis.assistant.gaming.data.FrozenAppStateEntity
import com.jarvis.assistant.gaming.data.GamingRepository
import com.jarvis.assistant.gaming.privilege.PackageCommands
import com.jarvis.assistant.gaming.privilege.PrivilegeBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class FreezeableAppItem(
    val packageName: String,
    val appName: String,
    val icon: Drawable?,
    val isSuspendedNow: Boolean,
    val protectionReason: FreezePolicy.ProtectionReason,
    val isUnsupportedByOs: Boolean,
    val isSystemApp: Boolean
)

data class FreezeBatchReport(
    val requestedCount: Int,
    val frozenNow: List<String>,
    val unsupported: List<String>,
    val failed: List<String>,
    val protectedSkipped: Map<String, FreezePolicy.ProtectionReason>,
    val message: String
)

/**
 * Advanced Application Freeze Manager.
 * Suspends selected background apps cleanly (via DeviceOwner or Shizuku/Root),
 * marks unsupported apps honestly, logs all freeze/unfreeze events, and provides Emergency UNFREEZE ALL.
 */
class AppFreezeManager(private val context: Context) {

    private val appContext = context.applicationContext
    private val privilegeBridge = PrivilegeBridge.getInstance(appContext)
    private val repository = GamingRepository.getInstance(appContext)

    private fun resolveDefaults(): Triple<String?, String?, String?> {
        val launcher = try {
            val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            appContext.packageManager.resolveActivity(i, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
        } catch (_: Exception) { null }

        val ime = try {
            Settings.Secure.getString(appContext.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)?.substringBefore('/')
        } catch (_: Exception) { null }

        val dialer = try {
            val tm = appContext.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
            tm?.defaultDialerPackage
        } catch (_: Exception) { null }

        return Triple(launcher, ime, dialer)
    }

    suspend fun loadInstalledApps(includeSystemLaunchable: Boolean = false): List<FreezeableAppItem> =
        withContext(Dispatchers.IO) {
            val pm = appContext.packageManager
            val (launcher, ime, dialer) = resolveDefaults()
            val dbStates = repository.getAllFrozenRecords().associateBy { it.packageName }

            val apps = pm.getInstalledApplications(PackageManager.GET_META_DATA)
            apps.mapNotNull { info ->
                val hasLaunchIntent = pm.getLaunchIntentForPackage(info.packageName) != null
                val isSys = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                if (!hasLaunchIntent && isSys) return@mapNotNull null
                if (!includeSystemLaunchable && isSys && !hasLaunchIntent) return@mapNotNull null

                val label = runCatching { pm.getApplicationLabel(info).toString() }.getOrDefault(info.packageName)
                val icon = runCatching { pm.getApplicationIcon(info) }.getOrNull()
                val osSuspended = (info.flags and ApplicationInfo.FLAG_SUSPENDED) != 0
                val rec = dbStates[info.packageName]
                val protection = FreezePolicy.classifyProtection(
                    packageName = info.packageName,
                    selfPackage = appContext.packageName,
                    defaultLauncherPkg = launcher,
                    defaultImePkg = ime,
                    defaultDialerPkg = dialer,
                    includePhoneOverride = false
                )
                FreezeableAppItem(
                    packageName = info.packageName,
                    appName = label,
                    icon = icon,
                    isSuspendedNow = osSuspended || rec?.status == "FROZEN",
                    protectionReason = protection,
                    isUnsupportedByOs = rec?.status == "UNSUPPORTED",
                    isSystemApp = isSys
                )
            }.sortedWith(
                compareByDescending<FreezeableAppItem> { it.isSuspendedNow }
                    .thenBy { it.protectionReason != FreezePolicy.ProtectionReason.NONE }
                    .thenBy { it.appName.lowercase() }
            )
        }

    suspend fun freezePackages(
        candidates: Collection<String>,
        includePhoneOverride: Boolean = false,
        activeGamePackage: String? = null
    ): FreezeBatchReport = withContext(Dispatchers.IO) {
        val caps = privilegeBridge.refreshState()
        val (launcher, ime, dialer) = resolveDefaults()
        val (allowed, blocked) = FreezePolicy.filterFreezablePackages(
            candidates = candidates,
            selfPackage = appContext.packageName,
            defaultLauncherPkg = launcher,
            defaultImePkg = ime,
            defaultDialerPkg = dialer,
            includePhoneOverride = includePhoneOverride,
            activeGamePackage = activeGamePackage
        )

        if (allowed.isEmpty()) {
            return@withContext FreezeBatchReport(
                requestedCount = candidates.size,
                frozenNow = emptyList(),
                unsupported = emptyList(),
                failed = emptyList(),
                protectedSkipped = blocked,
                message = "No eligible non-protected apps selected to freeze."
            )
        }

        if (!caps.canSuspendApps) {
            repository.addLog(
                category = "FREEZE",
                title = "Freeze blocked (permission required)",
                detail = "Need Shizuku, Root, or Device Owner privilege to suspend apps.",
                success = false,
                privilegeMode = caps.mode.key
            )
            return@withContext FreezeBatchReport(
                requestedCount = candidates.size,
                frozenNow = emptyList(),
                unsupported = emptyList(),
                failed = allowed,
                protectedSkipped = blocked,
                message = "Shizuku, Root, or Device Owner is required before suspending apps. Existing permissions were verified and none held suspension rights."
            )
        }

        val outcome = privilegeBridge.suspendPackages(allowed, suspended = true)
        val pm = appContext.packageManager
        val now = System.currentTimeMillis()
        val frozenSet = allowed.filter { it !in outcome.failedPackages && it !in outcome.unsupportedPackages }

        val entities = mutableListOf<FrozenAppStateEntity>()
        for (pkg in frozenSet) {
            val label = runCatching { pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString() }.getOrDefault(pkg)
            entities += FrozenAppStateEntity(
                packageName = pkg,
                displayName = label,
                frozenAtMs = now,
                status = "FROZEN",
                reason = if (includePhoneOverride) "Frozen by user freeze profile" else "Gaming background freeze",
                appliedVia = caps.mode.key
            )
        }
        for (pkg in outcome.unsupportedPackages) {
            val label = runCatching { pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString() }.getOrDefault(pkg)
            entities += FrozenAppStateEntity(
                packageName = pkg,
                displayName = label,
                frozenAtMs = now,
                status = "UNSUPPORTED",
                reason = "OS refused to suspend this protected/system app",
                appliedVia = caps.mode.key
            )
        }
        if (entities.isNotEmpty()) repository.upsertFrozenStates(entities)

        val msg = buildString {
            append("Frozen ${frozenSet.size} app(s)")
            if (outcome.unsupportedPackages.isNotEmpty()) append(", ${outcome.unsupportedPackages.size} unsupported by Android")
            if (outcome.failedPackages.isNotEmpty()) append(", ${outcome.failedPackages.size} failed")
            if (blocked.isNotEmpty()) append(", ${blocked.size} protected (ARKITAK/System/Phone kept safe)")
            append(".")
        }

        repository.addLog(
            category = "FREEZE",
            title = "App Freeze (${frozenSet.size} suspended)",
            detail = msg,
            success = frozenSet.isNotEmpty(),
            privilegeMode = caps.mode.key
        )

        FreezeBatchReport(
            requestedCount = candidates.size,
            frozenNow = frozenSet,
            unsupported = outcome.unsupportedPackages,
            failed = outcome.failedPackages,
            protectedSkipped = blocked,
            message = msg
        )
    }

    suspend fun unfreezePackages(packages: Collection<String>): FreezeBatchReport =
        withContext(Dispatchers.IO) {
            val valid = PackageCommands.validPackages(packages, selfPackage = appContext.packageName)
            if (valid.isEmpty()) {
                return@withContext FreezeBatchReport(0, emptyList(), emptyList(), emptyList(), emptyMap(), "Nothing to unfreeze.")
            }
            val caps = privilegeBridge.refreshState()
            val outcome = privilegeBridge.suspendPackages(valid, suspended = false)

            // Retry individually for stragglers (FrameX GamingSuspendPipeline pattern)
            val stillFailed = mutableListOf<String>()
            for (pkg in outcome.failedPackages) {
                val rc = privilegeBridge.execExit("cmd package unsuspend --user 0 $pkg", 4_000L)
                if (rc != 0) stillFailed.add(pkg)
            }

            val restored = valid.filter { it !in stillFailed }
            val pm = appContext.packageManager
            val now = System.currentTimeMillis()
            val updates = restored.map { pkg ->
                val label = runCatching { pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString() }.getOrDefault(pkg)
                FrozenAppStateEntity(pkg, label, now, "RESTORED", "Unfrozen", caps.mode.key)
            }
            if (updates.isNotEmpty()) repository.upsertFrozenStates(updates)

            val msg = "Unfroze ${restored.size} app(s)" + if (stillFailed.isNotEmpty()) ", ${stillFailed.size} still suspended." else "."
            repository.addLog("FREEZE", "App Unfreeze (${restored.size})", msg, stillFailed.isEmpty(), caps.mode.key)
            FreezeBatchReport(valid.size, restored, outcome.unsupportedPackages, stillFailed, emptyMap(), msg)
        }

    /**
     * Emergency UNFREEZE ALL: collects both persisted FROZEN records AND any live `FLAG_SUSPENDED`
     * packages installed on the device, unsuspends them all, and resets tracking.
     */
    suspend fun emergencyUnfreezeAll(): FreezeBatchReport = withContext(Dispatchers.IO) {
        val persisted = repository.getCurrentlyFrozenApps().map { it.packageName }
        val pm = appContext.packageManager
        val liveSuspended = runCatching {
            pm.getInstalledApplications(PackageManager.GET_META_DATA)
                .filter { (it.flags and ApplicationInfo.FLAG_SUSPENDED) != 0 }
                .map { it.packageName }
        }.getOrDefault(emptyList())

        val union = (persisted + liveSuspended)
            .distinct()
            .filter { it != appContext.packageName && it != "com.arkitak.assistant" }

        if (union.isEmpty()) {
            repository.markAllFrozenRestored()
            return@withContext FreezeBatchReport(0, emptyList(), emptyList(), emptyList(), emptyMap(), "No frozen apps found.")
        }

        val report = unfreezePackages(union)
        if (report.failed.isEmpty()) {
            repository.markAllFrozenRestored()
        }
        report
    }

    companion object {
        @Volatile
        private var instance: AppFreezeManager? = null

        fun getInstance(context: Context): AppFreezeManager =
            instance ?: synchronized(this) {
                instance ?: AppFreezeManager(context.applicationContext).also { instance = it }
            }
    }
}
