/*
 * Adapted from AmniShield AntiUninstallDetector
 * Copyright (C) Alhaq Studio / AmniShield Contributors — GPL-3.0
 */
package com.arkitak.guardian.security

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.arkitak.guardian.core.GuardianAuditLogger
import com.arkitak.guardian.core.GuardianConstants
import com.arkitak.guardian.data.GuardianRepository
import java.util.Locale

object AntiUninstallDetector {

    data class DetectionResult(
        val detected: Boolean,
        val reason: String = ""
    )

    private val MONITORED_SETTINGS_PACKAGES = setOf(
        "com.android.settings",
        "com.miui.securitycenter",
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.samsung.android.lool",
        "com.coloros.safecenter",
        "com.oplus.safecenter"
    )

    private val SELF_APP_MARKERS = listOf(
        "arkitak",
        "arkitak guardian",
        "com.arkitak.assistant"
    )

    private val TAMPER_KEYWORDS = listOf(
        "uninstall",
        "force stop",
        "deactivate",
        "remove active admin",
        "turn off",
        "disable app",
        "stop service",
        "use service",
        "accessibility",
        "device admin"
    )

    @Volatile
    private var lastMitigationAtMs = 0L

    /**
     * Inspects Settings/Installer UI tree without recycling [rootNode] (caller owns rootNode).
     */
    fun inspectForTamperAttempt(
        context: Context,
        packageName: String,
        className: String,
        rootNode: AccessibilityNodeInfo?,
        nowMs: Long = System.currentTimeMillis()
    ): DetectionResult {
        val repo = GuardianRepository.getInstance(context)
        val snap = repo.dataStore.getHotSnapshot()
        if (!snap.antiUninstallEnabled && !snap.strictModeEnabled) {
            return DetectionResult(false)
        }
        if (repo.dataStore.isPinVerifiedInSession(nowMs)) {
            return DetectionResult(false)
        }
        val pkg = packageName.trim().lowercase(Locale.ROOT)
        if (pkg !in MONITORED_SETTINGS_PACKAGES) {
            return DetectionResult(false)
        }
        val root = rootNode ?: return DetectionResult(false)

        val collected = StringBuilder()
        collectNodeTextBounded(root, collected, depth = 0, maxDepth = 7, maxChars = 4000)
        val body = collected.toString().lowercase(Locale.ROOT)
        if (body.isBlank()) return DetectionResult(false)

        val mentionsSelf = SELF_APP_MARKERS.any { body.contains(it) } ||
            className.contains("DeviceAdminAdd", ignoreCase = true)
        if (!mentionsSelf) return DetectionResult(false)

        val mentionsTamper = TAMPER_KEYWORDS.any { body.contains(it) }
        if (!mentionsTamper) return DetectionResult(false)

        return DetectionResult(
            detected = true,
            reason = "Anti-Tamper blocked modification of ARKITAK protection in $packageName"
        )
    }

    fun enforceAntiTamper(
        context: Context,
        reason: String,
        performBack: () -> Unit,
        performHome: () -> Unit,
        nowMs: Long = System.currentTimeMillis()
    ) {
        if (nowMs - lastMitigationAtMs < 600L) return
        lastMitigationAtMs = nowMs

        runCatching { performBack() }
        runCatching { performHome() }

        com.arkitak.guardian.blocker.AppBlocker.launchBlockScreen(
            context = context,
            targetName = "System Settings",
            packageName = context.packageName,
            source = "ANTI_TAMPER",
            reason = reason,
            strictLocked = true
        )

        GuardianAuditLogger.logBlockingAsync(
            context = context,
            domainType = "SECURITY",
            target = context.packageName,
            action = "ANTI_TAMPER_TRIGGERED",
            source = "ACCESSIBILITY",
            details = reason
        )

        postAlert(context, reason)
    }

    private fun collectNodeTextBounded(
        node: AccessibilityNodeInfo,
        out: StringBuilder,
        depth: Int,
        maxDepth: Int,
        maxChars: Int
    ) {
        if (depth > maxDepth || out.length >= maxChars) return
        node.text?.let {
            if (it.isNotBlank()) out.append(it).append(' ')
        }
        node.contentDescription?.let {
            if (it.isNotBlank()) out.append(it).append(' ')
        }
        val count = node.childCount.coerceAtMost(24)
        for (i in 0 until count) {
            if (out.length >= maxChars) break
            val child = try { node.getChild(i) } catch (_: Throwable) { null } ?: continue
            collectNodeTextBounded(child, out, depth + 1, maxDepth, maxChars)
        }
    }

    private fun postAlert(context: Context, reason: String) {
        val app = context.applicationContext
        runCatching {
            val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        GuardianConstants.NOTIFICATION_CHANNEL_GUARDIAN,
                        "Arkitak Guardian Alerts",
                        NotificationManager.IMPORTANCE_HIGH
                    )
                )
            }
            val n = NotificationCompat.Builder(app, GuardianConstants.NOTIFICATION_CHANNEL_GUARDIAN)
                .setSmallIcon(com.jarvis.assistant.R.drawable.ic_stat_arkitak)
                .setContentTitle("Arkitak Guardian Anti-Tamper Active")
                .setContentText(reason)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .build()
            NotificationManagerCompat.from(app).notify(GuardianConstants.NOTIF_ID_ANTI_TAMPER, n)
        }
    }
}
