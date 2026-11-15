package com.jarvis.assistant.offline

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Telephony
import android.telephony.SmsManager
import android.util.Log
import com.jarvis.assistant.automation.notifications.ArkitakNotificationListenerService
import com.jarvis.assistant.panic.PanicController
import com.jarvis.assistant.panic.PanicPinStore
import com.jarvis.assistant.panic.PanicPolicy
import com.jarvis.assistant.powerguard.PowerGuard
import com.jarvis.assistant.util.DeviceLocation
import com.jarvis.assistant.util.PermissionHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Offline SMS receiver:
 * 1. Separate SMS Panic Password (`PanicPinStore.verifySmsPassword`):
 *    - Works from ANY originating phone number even without mobile data/Wi-Fi or owner-number allowlist.
 *    - Enforces a 60s rate limit (`PanicPolicy.SMS_TRIGGER_COOLDOWN_MS`), arms Panic Mode locally,
 *      sweeps non-self notifications (cannot delete carrier SMS inbox entries unless default SMS app),
 *      captures GPS/last-known coordinates, and replies with a compact multipart SMS.
 * 2. Classic `ARK <password> <command>` offline commands gated by `OfflineMode`.
 */
class SmsCommandReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent == null || intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val msgs = Telephony.Sms.Intents.getMessagesFromIntent(intent)
        if (msgs == null || msgs.isEmpty()) return
        val sender = msgs[0].originatingAddress ?: return
        val body = msgs.joinToString("") { it.messageBody ?: "" }.trim()
        val app = context.applicationContext

        // PART D: Separate offline SMS Panic Password (any sender, checked before OfflineMode gates).
        if (PanicPinStore.hasSmsPassword(app) && PanicPinStore.verifySmsPassword(app, body)) {
            handleOfflineSmsPanic(app, sender)
            return
        }

        if (!OfflineMode.smsEnabled(context)) return
        if (!OfflineMode.senderAllowed(context, sender)) return // not the owner's number: ignore silently
        val m = Regex("^ark\\s+(\\S+)\\s*(.*)$", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)).find(body) ?: return

        when (OfflineMode.tryPin(context, m.groupValues[1], sender)) {
            OfflineMode.PinResult.OK -> {
                val cmd = m.groupValues[2].trim()
                val reply = try {
                    OfflineCommands.handle(context, cmd, null, viaSms = true)
                        ?: "বুঝিনি। পাঠান: ARK <password> help"
                } catch (e: Exception) {
                    "Error: ${e.message}"
                }
                sendSms(context, sender, reply)
            }
            else -> Log.w(TAG, "SMS command rejected (wrong PIN or locked)")
        }
    }

    private fun handleOfflineSmsPanic(app: Context, sender: String) {
        val now = System.currentTimeMillis()
        val lastAt = PanicPinStore.lastSmsTriggerAtMs(app)
        if (PanicPolicy.isSmsTriggerRateLimited(lastAt, now)) {
            Log.w(TAG, "Offline SMS panic trigger ignored (60s rate limit active)")
            return
        }
        PanicPinStore.setLastSmsTriggerAtMs(app, now)
        PanicController.armFromOfflineSms(app)
        ArkitakNotificationListenerService.cancelAllNonSelfOnPanic(app)

        val pr = try { goAsync() } catch (_: Throwable) { null }
        smsScope.launch {
            try {
                // Brief pause helps cancel newly posted carrier SMS notifications if Notification Access is granted.
                ArkitakNotificationListenerService.cancelAllNonSelfOnPanic(app)
                val fix = if (PermissionHelper.hasLocationPermission(app)) {
                    try {
                        DeviceLocation.getFix(app, preferGps = true, budgetMs = 10_000L, allowStale = true)
                    } catch (_: Throwable) {
                        null
                    }
                } else {
                    null
                }
                val batt = try { PowerGuard.battery(app).level } catch (_: Throwable) { -1 }
                val ts = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())
                val reply = PanicPolicy.formatOfflineSmsLocationReply(
                    lat = fix?.latitude,
                    lon = fix?.longitude,
                    accuracyMeters = fix?.accuracyMeters,
                    batteryPct = batt,
                    timestampText = ts
                )
                sendSms(app, sender, reply)
            } catch (t: Throwable) {
                Log.w(TAG, "Offline SMS panic reply failed: ${t.message}")
            } finally {
                try { pr?.finish() } catch (_: Throwable) {}
            }
        }
    }

    private fun sendSms(context: Context, to: String, text: String) {
        try {
            if (context.checkSelfPermission(Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) {
                Log.w(TAG, "SEND_SMS permission missing")
                return
            }
            val sm: SmsManager = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                context.getSystemService(SmsManager::class.java)
            } else {
                @Suppress("DEPRECATION") SmsManager.getDefault()
            }
            val parts = sm.divideMessage(text)
            if (parts.size <= 1) {
                sm.sendTextMessage(to, null, text, null, null)
            } else {
                sm.sendMultipartTextMessage(to, null, parts, null, null)
            }
        } catch (e: Exception) {
            Log.w(TAG, "SMS reply failed: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "SmsCommandReceiver"
        private val smsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
