package com.jarvis.assistant.ui.popup

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat

/**
 * A plain, Kotlin-only error popup -- no WebView, no assets, no network, nothing that can itself fail the
 * way the HTML-based popups could. Whenever anything in ARKITAK fails (a caught error calling ErrorLog, or
 * an uncaught crash), this shows the exact reason on screen so it can be copied and sent back. If the
 * overlay itself cannot be shown (no permission, or some other problem), it falls back to a notification,
 * which is about the most reliable UI Android offers.
 */
object DiagnosticsPopup {

    private const val TAG = "DiagnosticsPopup"
    private const val CHANNEL = "arkitak_diagnostics"
    private const val NOTIF_ID = 4777

    private val main = Handler(Looper.getMainLooper())
    private var wm: WindowManager? = null
    private var root: android.view.View? = null

    fun show(context: Context, title: String, body: String) {
        if (com.jarvis.assistant.background.SilentTaskPolicy.isOverlaySuppressed()) return
        main.post {
            try {
                showInternal(context.applicationContext, title, body)
            } catch (e: Throwable) {
                try {
                    fallbackNotification(context.applicationContext, title, body)
                } catch (e: Throwable) { com.jarvis.assistant.util.Swallow.log("DiagnosticsPopup", e) }
            }
        }
    }

    private fun showInternal(app: Context, title: String, body: String) {
        if (!Settings.canDrawOverlays(app)) {
            fallbackNotification(app, title, body)
            return
        }
        remove()
        val d = app.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()

        val card = LinearLayout(app).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = GradientDrawable().apply {
                setColor(0xFF1A0E0E.toInt())
                cornerRadius = dp(16).toFloat()
                setStroke(dp(2), 0xFFFF5252.toInt())
            }
        }
        card.addView(TextView(app).apply {
            text = "⚠ ARKITAK Error"
            setTextColor(0xFFFF5252.toInt())
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
        })
        card.addView(TextView(app).apply {
            text = title
            setTextColor(0xFFFFC857.toInt())
            textSize = 12.5f
            setPadding(0, dp(6), 0, dp(6))
        })
        val scroll = ScrollView(app).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(260))
        }
        scroll.addView(TextView(app).apply {
            text = body
            setTextColor(0xFFE8EAED.toInt())
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        })
        card.addView(scroll)

        val row = LinearLayout(app).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(10), 0, 0) }
        fun pill(label: String, color: Int, onClick: () -> Unit) = TextView(app).apply {
            text = label
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            textSize = 13f
            setPadding(dp(10), dp(9), dp(10), dp(9))
            background = GradientDrawable().apply { setColor(color); cornerRadius = dp(10).toFloat() }
            setOnClickListener { onClick() }
        }
        row.addView(
            pill("Copy", 0xFF1E88E5.toInt()) {
                try {
                    val cm = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("ARKITAK error", body))
                } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("DiagnosticsPopup", e) }
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { setMargins(0, 0, dp(6), 0) }
        )
        row.addView(
            pill("Close", 0xFF4B5563.toInt()) { remove() },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        card.addView(row)

        val outer = LinearLayout(app).apply {
            gravity = Gravity.CENTER
            setPadding(dp(16), 0, dp(16), 0)
            addView(card, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }

        val manager = app.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.CENTER }
        manager.addView(outer, params)
        wm = manager
        root = outer
    }

    private fun remove() {
        val v = root ?: return
        try { wm?.removeView(v) } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("DiagnosticsPopup", e) }
        root = null
        wm = null
    }

    private fun fallbackNotification(app: Context, title: String, body: String) {
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "ARKITAK error log", NotificationManager.IMPORTANCE_HIGH))

        val n = NotificationCompat.Builder(app, CHANNEL)
            .setSmallIcon(com.jarvis.assistant.R.drawable.ic_stat_arkitak)
            .setContentTitle("ARKITAK error: $title")
            .setContentText(body.lineSequence().firstOrNull().orEmpty())
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .build()
        NotificationManagerCompat.from(app).notify(NOTIF_ID, n)
    }
}
