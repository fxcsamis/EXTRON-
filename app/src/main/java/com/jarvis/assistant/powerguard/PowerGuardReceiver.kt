package com.jarvis.assistant.powerguard

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Direct-boot aware: runs right after the phone starts, even before the PIN is typed (BOOT_LOCKED), when it shuts down,
 * and for the retry alarm. Uses only device-protected storage.
 */
class PowerGuardReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val pr = goAsync()
        val done = { try { pr.finish() } catch (_: Throwable) { /* PendingResult finish cleanup */ } }
        try {
            when (intent?.action) {
                Intent.ACTION_LOCKED_BOOT_COMPLETED -> {
                    com.jarvis.assistant.panic.PanicController.restoreOnBoot(context, lockedBoot = true)
                    PowerGuard.onBoot(context, locked = true, done = done)
                }
                Intent.ACTION_BOOT_COMPLETED, "android.intent.action.QUICKBOOT_POWERON", "com.htc.intent.action.QUICKBOOT_POWERON" -> {
                    // the full app starts first (BootReceiver / JarvisApp), then the unlocked report
                    PowerGuard.syncCredentials(context)
                    com.jarvis.assistant.panic.PanicController.restoreOnBoot(context, lockedBoot = false)
                    PowerGuard.onBoot(context, locked = false, done = done)
                }
                Intent.ACTION_SHUTDOWN -> Thread { try { PowerGuard.onShutdown(context) } finally { done() } }.start()
                PowerGuard.ACTION_RETRY -> PowerGuard.onRetry(context, done)
                else -> done()
            }
        } catch (t: Throwable) {
            done()
        }
    }
}
