package com.jarvis.assistant.shizuku

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import com.jarvis.assistant.shizuku.server.ServerConstants
import com.jarvis.assistant.ui.popup.HudDialogBuilder

/**
 * Handles incoming Shizuku permission requests from third-party apps (both via ARKITAK's
 * embedded Shizuku server and `moe.shizuku.privileged.api.intent.action.REQUEST_PERMISSION`),
 * records them into [ShizukuPermissionManager] as PENDING, and prompts the user or lets them
 * manage requests inside Advanced Access.
 */
class ShizukuRequestPermissionActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val uid = intent.getIntExtra("uid", intent.getIntExtra(Intent.EXTRA_UID, -1))
        val pid = intent.getIntExtra("pid", 0)
        val requestCode = intent.getIntExtra("requestCode", 0)
        val pkgName = intent.getStringExtra("packageName")
            ?: callingPackage
            ?: packageManager.getPackagesForUid(uid)?.firstOrNull()
            ?: ""

        if (pkgName.isBlank()) {
            finish()
            return
        }

        val req = ShizukuPermissionManager.onIncomingPermissionRequest(
            context = this,
            uid = uid,
            pid = pid,
            requestCode = requestCode,
            packageName = pkgName,
            source = "permission_dialog"
        )

        if (req.status == ShizukuAccessStatus.GRANTED) {
            ShizukuPermissionManager.grantAccess(this, req.packageName)
            finish()
            return
        }

        HudDialogBuilder(this)
            .setTitle("Shizuku Access Request")
            .setMessage("Allow ${req.appLabel} (${req.packageName}, UID ${req.uid}) to access Shizuku system controls?")
            .setCancelable(false)
            .setPositiveButton("Allow always") { _, _ ->
                ShizukuPermissionManager.grantAccess(this, req.packageName)
                finish()
            }
            .setNegativeButton("Deny") { _, _ ->
                ShizukuPermissionManager.denyAccess(this, req.packageName)
                finish()
            }
            .setNeutralButton("Later") { _, _ ->
                finish()
            }
            .show()
    }
}
