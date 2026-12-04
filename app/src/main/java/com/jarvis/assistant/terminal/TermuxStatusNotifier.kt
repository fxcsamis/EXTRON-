package com.jarvis.assistant.terminal

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat

/**
 * The "ARKITAK connected to Termux" notification. Shown (ongoing) while the Termux connection works,
 * replaced by a "not connected" notice with the fix when it does not. Updated after every Termux call.
 */
object TermuxStatusNotifier {

    private const val TAG = "TermuxStatusNotifier"
    private const val CHANNEL = "arkitak_termux_status"
    private const val ID = 4120
    private const val PREFS = "terminal"
    private const val K_ONCE = "bridge_verified_once"

    @Volatile private var last = ""

    fun update(ctx: Context) {
        val app = ctx.applicationContext
        try {
            if (!TermuxBridge.isInstalled(app) || !TermuxBridge.hasPermission(app)) {
                if (last.isNotEmpty()) cancel(app)
                return
            }
            val run = TerminalHub.running.value
            val key = when {
                TermuxBridge.verified -> "ok|" + (run?.command ?: "")
                TermuxBridge.lastIssue != TermuxBridge.Issue.NONE -> "bad|" + TermuxBridge.lastIssue.name
                else -> return
            }
            if (key == last) return
            last = key
            if (TermuxBridge.verified) {
                app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(K_ONCE, true).apply()
                post(
                    app,
                    "ARKITAK connected to Termux",
                    if (run == null) "Success. ARKITAK can run commands in Termux." else "Connected. Running: ${run.command}",
                    ongoing = true
                )
            } else {
                val fix = TermuxBridge.guidance(TermuxBridge.lastIssue).substringBefore(". ").ifBlank { "Open the terminal and type: bridge" }
                post(app, "ARKITAK is not connected to Termux", fix, ongoing = false)
            }
        } catch (e: Exception) {
            Log.w(TAG, "update failed: ${e.message}")
        }
    }

    fun cancel(ctx: Context) {
        last = ""
        try { NotificationManagerCompat.from(ctx.applicationContext).cancel(ID) } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("TermuxStatusNotifier", e) }
    }

    private fun post(app: Context, title: String, text: String, ongoing: Boolean) {
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "ARKITAK and Termux connection", NotificationManager.IMPORTANCE_LOW))

        val open = PendingIntent.getActivity(
            app, 4120,
            Intent(app, TerminalActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val n = NotificationCompat.Builder(app, CHANNEL)
            .setSmallIcon(com.jarvis.assistant.R.drawable.ic_stat_arkitak)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(ongoing)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(open)
            .build()
        NotificationManagerCompat.from(app).notify(ID, n)
    }
}
