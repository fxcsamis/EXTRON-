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

/**
 * Offline SMS control (no LLM, no internet). Format:   ARK <password> <command>      e.g.  ARK akt705645 status
 * The password is letters + digits (6+ characters), not case sensitive. Messages without the right password are ignored
 * silently (no reply). 5 wrong tries lock only that sender for 10 minutes. If an owner number is set
 * ("sms owner <number>"), SMS from any other number is ignored.
 */
class SmsCommandReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent == null || intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        if (!OfflineMode.smsEnabled(context)) return
        val msgs = Telephony.Sms.Intents.getMessagesFromIntent(intent)
        if (msgs == null || msgs.isEmpty()) return
        val sender = msgs[0].originatingAddress ?: return
        if (!OfflineMode.senderAllowed(context, sender)) return // not the owner's number: ignore silently
        val body = msgs.joinToString("") { it.messageBody ?: "" }.trim()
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
            sm.sendMultipartTextMessage(to, null, parts, null, null)
        } catch (e: Exception) {
            Log.w(TAG, "SMS reply failed: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "SmsCommandReceiver"
    }
}
