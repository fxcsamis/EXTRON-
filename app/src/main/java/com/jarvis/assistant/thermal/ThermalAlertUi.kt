package com.jarvis.assistant.thermal

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat

/**
 * The overheating alert: a popup over any app (needs "Display over other apps", which ARKITAK already
 * uses) plus a heads-up notification with the same three buttons as a backup that also works when the
 * overlay permission is missing.
 */
object ThermalAlertUi {

    private const val TAG = "ThermalAlertUi"
    private const val CHANNEL_ID = "arkitak_thermal"
    private const val NOTIF_ALERT = 4108
    private const val NOTIF_STATUS = 4109

    const val ACTION_DECISION = "com.jarvis.assistant.THERMAL_DECISION"
    const val EXTRA_DECISION = "decision"

    private val main = Handler(Looper.getMainLooper())
    private var overlayView: View? = null
    private var overlayManager: WindowManager? = null
    private var ticker: Runnable? = null

    fun show(context: Context, title: String, body: String, deadlineAtMs: Long) {
        val app = context.applicationContext
        showNotification(app, title, body)
        val secs = ((deadlineAtMs - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L)
        val lines = body.lines().filter { it.isNotBlank() } + "$secs সেকেন্ডে উত্তর না দিলে ARKITAK নিজেই ঠান্ডা করবে"
        com.jarvis.assistant.ui.popup.SystemPopupOverlay.showCritical(
            app, title.removePrefix("⚠ "), lines,
            id = "ARKITAK // THERMAL", onAck = { }
        )
    }

    fun dismiss(context: Context) {
        val app = context.applicationContext
        try { NotificationManagerCompat.from(app).cancel(NOTIF_ALERT) } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("ThermalAlertUi", e) }
        com.jarvis.assistant.ui.popup.SystemPopupOverlay.close()
        main.post { removeOverlay() }
    }

    fun notifyStatus(context: Context, title: String, text: String) {
        val app = context.applicationContext
        try {
            ensureChannel(app)
            val n = NotificationCompat.Builder(app, CHANNEL_ID)
                .setSmallIcon(com.jarvis.assistant.R.drawable.ic_stat_arkitak)
                .setContentTitle(title)
                .setContentText(text.take(100))
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setAutoCancel(true)
                .build()
            NotificationManagerCompat.from(app).notify(NOTIF_STATUS, n)
        } catch (e: Exception) {
            Log.w(TAG, "status notification failed: ${e.message}")
        }
    }

    // ------------------------------------------------------------------ notification

    private fun ensureChannel(app: Context) {
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "ARKITAK overheating alerts", NotificationManager.IMPORTANCE_HIGH)
        )

    }

    private fun actionIntent(app: Context, code: Int, decision: String): PendingIntent =
        PendingIntent.getBroadcast(
            app, code,
            Intent(app, ThermalActionReceiver::class.java).setAction(ACTION_DECISION).putExtra(EXTRA_DECISION, decision),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun showNotification(app: Context, title: String, body: String) {
        try {
            ensureChannel(app)
            val n = NotificationCompat.Builder(app, CHANNEL_ID)
                .setSmallIcon(com.jarvis.assistant.R.drawable.ic_stat_arkitak)
                .setContentTitle(title)
                .setContentText(body.lineSequence().firstOrNull().orEmpty())
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setAutoCancel(false)
                .addAction(0, "ঠান্ডা করো", actionIntent(app, 1, "cooling_mode"))
                .addAction(0, "অপেক্ষা", actionIntent(app, 2, "wait"))
                .addAction(0, "বাকি সব বন্ধ", actionIntent(app, 3, "clean_others"))
                .build()
            NotificationManagerCompat.from(app).notify(NOTIF_ALERT, n)
        } catch (e: Exception) {
            Log.w(TAG, "alert notification failed: ${e.message}")
        }
    }

    // ------------------------------------------------------------------ overlay popup

    private fun removeOverlay() {
        ticker?.let { main.removeCallbacks(it) }
        ticker = null
        val v = overlayView ?: return
        try { overlayManager?.removeView(v) } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("ThermalAlertUi", e) }
        overlayView = null
        overlayManager = null
    }
}
