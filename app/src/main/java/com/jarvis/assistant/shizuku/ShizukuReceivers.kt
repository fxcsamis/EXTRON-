package com.jarvis.assistant.shizuku

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.jarvis.assistant.shizuku.server.ServerConstants

/**
 * Receives Shizuku IPC permission request events and `rikka.shizuku.intent.action.REQUEST_BINDER`
 * from the embedded server or external clients.
 */
class ShizukuReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        when (action) {
            ServerConstants.ARKITAK_PERMISSION_EVENT_ACTION -> {
                val uid = intent.getIntExtra("uid", -1)
                val pid = intent.getIntExtra("pid", 0)
                val requestCode = intent.getIntExtra("requestCode", 0)
                val pkgName = intent.getStringExtra("packageName").orEmpty()
                if (pkgName.isNotBlank()) {
                    ShizukuPermissionManager.onIncomingPermissionRequest(
                        context = context,
                        uid = uid,
                        pid = pid,
                        requestCode = requestCode,
                        packageName = pkgName,
                        source = "server_broadcast"
                    )
                }
            }
            "rikka.shizuku.intent.action.REQUEST_BINDER" -> {
                ShizukuCoordinator.refreshState(context)
            }
        }
    }
}

/**
 * Refreshes Wireless Debugging & Shizuku state after device boot / user unlock.
 */
class ShizukuBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_USER_UNLOCKED) {
            ShizukuCoordinator.init(context)
        }
    }
}
