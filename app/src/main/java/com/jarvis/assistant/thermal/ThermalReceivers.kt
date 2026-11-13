package com.jarvis.assistant.thermal

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Fires about once a minute (even when ARKITAK itself is not running) and checks the phone temperature. */
class ThermalReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val pending = goAsync()
        ThermalGuard.check(context) {
            try { pending.finish() } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("ThermalReceivers", e) }
        }
        ThermalGuard.scheduleNext(context, ThermalGuard.nextDelayMs(context))
    }
}

/** Handles the three buttons of the overheating notification. */
class ThermalActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val decision = intent?.getStringExtra(ThermalAlertUi.EXTRA_DECISION) ?: return
        val pending = goAsync()
        ThermalGuard.onDecision(context, decision, null) {
            try { pending.finish() } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("ThermalReceivers", e) }
        }
    }
}
