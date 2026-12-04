package com.jarvis.assistant.shizuku

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import com.jarvis.assistant.shizuku.server.ServerConstants
import moe.shizuku.api.BinderContainer
import moe.shizuku.server.IShizukuService
import rikka.shizuku.Shizuku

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
 * Fallback privileged Binder delivery receiver protected by
 * `android.permission.INTERACT_ACROSS_USERS_FULL` (same privilege boundary as `ShizukuProvider`).
 */
class ShizukuBinderReceiver : BroadcastReceiver() {
    @SuppressLint("RestrictedApi")
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ServerConstants.ARKITAK_BINDER_ACTION) return
        if (runCatching { Shizuku.pingBinder() }.getOrDefault(false)) return
        intent.setExtrasClassLoader(BinderContainer::class.java.classLoader)
        @Suppress("DEPRECATION")
        val container = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(ServerConstants.EXTRA_BINDER, BinderContainer::class.java)
        } else {
            intent.getParcelableExtra(ServerConstants.EXTRA_BINDER)
        }
        val binder = container?.binder ?: return
        if (!runCatching { binder.pingBinder() }.getOrDefault(false)) return
        val remoteUid = runCatching { IShizukuService.Stub.asInterface(binder).uid }.getOrDefault(-1)
        if (remoteUid != 0 && remoteUid != 2000) return
        runCatching {
            Shizuku.onBinderReceived(binder, context.packageName)
            ShizukuCoordinator.refreshState(context)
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
