package com.jarvis.assistant.shizuku.adb

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import com.jarvis.assistant.R
import com.jarvis.assistant.shizuku.ShizukuCoordinator
import com.jarvis.assistant.ui.permission.AdvancedAccessActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Foreground notification service handling inline Wireless ADB pairing from the Android
 * notification shade (via mDNS `_adb-tls-pairing._tcp` discovery + `RemoteInput` 6-digit code),
 * mirroring Shizuku's notification pairing flow inside ARKITAK.
 */
class AdbPairingService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var pairingMdns: AdbMdns? = null
    private var connectMdns: AdbMdns? = null

    @Volatile
    private var discoveredEndpoint: AdbMdnsEndpoint? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIFICATION_ID, buildNotification("Searching for Wireless Debugging pairing service…", ready = false))
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_REPLY -> {
                val results = RemoteInput.getResultsFromIntent(intent)
                val code = results?.getCharSequence(KEY_PAIRING_CODE)?.toString()?.trim().orEmpty()
                val host = intent.getStringExtra(EXTRA_HOST)?.takeIf { it.isNotBlank() }
                    ?: discoveredEndpoint?.host
                    ?: "127.0.0.1"
                val port = intent.getIntExtra(EXTRA_PORT, -1).takeIf { it > 0 }
                    ?: discoveredEndpoint?.port
                    ?: -1
                if (code.length < 6 || port <= 0) {
                    notifyResult("Enter the 6-digit pairing code after Wireless Debugging shows a pairing port.")
                } else {
                    scope.launch {
                        val res = ShizukuCoordinator.pairDevice(applicationContext, host, port, code)
                        notifyResult(res.message)
                        if (res.success) {
                            ShizukuCoordinator.startServer(applicationContext)
                            stopSelf()
                        }
                    }
                }
            }
            else -> startDiscovery()
        }
        return START_NOT_STICKY
    }

    private fun startDiscovery() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            notifyResult("Android 11+ is required for Wireless ADB notification pairing.")
            return
        }
        if (pairingMdns == null) {
            pairingMdns = AdbMdns(this, AdbMdns.TLS_PAIRING) { endpoint ->
                discoveredEndpoint = endpoint
                ShizukuCoordinator.onMdnsPairingDiscovered(endpoint)
                if (endpoint != null) {
                    notifyResult("Pairing service found at ${endpoint.host}:${endpoint.port}. Tap Enter Code.", ready = true, endpoint = endpoint)
                } else {
                    notifyResult("Waiting for Wireless Debugging 'Pair device with pairing code'…", ready = false)
                }
            }.apply { start() }
        }
        if (connectMdns == null) {
            connectMdns = AdbMdns(this, AdbMdns.TLS_CONNECT) { endpoint ->
                ShizukuCoordinator.onMdnsConnectDiscovered(applicationContext, endpoint)
            }.apply { start() }
        }
        scope.launch {
            val prefs = getSharedPreferences("arkitak_shizuku_adb", Context.MODE_PRIVATE)
            runCatching { AdbKey.getOrCreate(PreferenceAdbKeyStore(prefs), "ARKITAK").sslContext }
        }
    }

    private fun notifyResult(message: String, ready: Boolean = discoveredEndpoint != null, endpoint: AdbMdnsEndpoint? = discoveredEndpoint) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(NOTIFICATION_ID, buildNotification(message, ready, endpoint))
    }

    private fun buildNotification(text: String, ready: Boolean, endpoint: AdbMdnsEndpoint? = null): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, AdvancedAccessActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, AdbPairingService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_arkitak)
            .setContentTitle("ARKITAK Advanced Access Pairing")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(0, "Stop", stopIntent)

        if (ready && endpoint != null) {
            val replyIntent = PendingIntent.getService(
                this,
                2,
                Intent(this, AdbPairingService::class.java).apply {
                    action = ACTION_REPLY
                    putExtra(EXTRA_HOST, endpoint.host)
                    putExtra(EXTRA_PORT, endpoint.port)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            )
            val remoteInput = RemoteInput.Builder(KEY_PAIRING_CODE)
                .setLabel("6-digit Wi-Fi pairing code")
                .build()
            val pairAction = NotificationCompat.Action.Builder(
                R.drawable.ic_settings_plug,
                "Enter Code",
                replyIntent
            ).addRemoteInput(remoteInput).build()
            builder.addAction(pairAction)
        }
        return builder.build()
    }

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "Advanced Access Pairing",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Inline Wireless ADB pairing code prompt for ARKITAK Advanced Access"
                }
            )
        }
    }

    override fun onDestroy() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { pairingMdns?.stop() }
            runCatching { connectMdns?.stop() }
        }
        pairingMdns = null
        connectMdns = null
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "AdbPairingService"
        private const val CHANNEL_ID = "arkitak_adb_pairing"
        private const val NOTIFICATION_ID = 4721
        const val ACTION_START = "com.jarvis.assistant.shizuku.PAIRING_START"
        const val ACTION_REPLY = "com.jarvis.assistant.shizuku.PAIRING_REPLY"
        const val ACTION_STOP = "com.jarvis.assistant.shizuku.PAIRING_STOP"
        const val KEY_PAIRING_CODE = "paring_code"
        const val EXTRA_HOST = "host"
        const val EXTRA_PORT = "port"

        fun start(context: Context) {
            try {
                val intent = Intent(context, AdbPairingService::class.java).setAction(ACTION_START)
                context.startForegroundService(intent)
            } catch (t: Throwable) {
                Log.w(TAG, "Unable to start AdbPairingService: ${t.message}")
            }
        }

        fun stop(context: Context) {
            runCatching {
                context.stopService(Intent(context, AdbPairingService::class.java))
            }
        }
    }
}
