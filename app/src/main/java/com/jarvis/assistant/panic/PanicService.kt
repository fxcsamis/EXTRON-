package com.jarvis.assistant.panic

import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.jarvis.assistant.powerguard.PowerGuard
import com.jarvis.assistant.remote.TelegramBridge
import com.jarvis.assistant.remote.TelegramRemote
import com.jarvis.assistant.remote.TelegramRouter
import com.jarvis.assistant.util.DeviceLocation
import com.jarvis.assistant.util.PermissionHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Foreground service active only while Panic Mode is ARMED:
 * - Posts the initial "PANIC MODE ACTIVATED" report (battery, network, lock state, last known location;
 *   NEVER IMEI/SIM/phone number) to the owner's linked Telegram chat.
 * - Tracks bounded live location (max 3 hours via FusedLocationProviderClient + DeviceLocation fallback).
 * - Maintains the lock-screen overlay/activity unless the OS Emergency Dialer is open.
 * - Cleans up all listeners, wake locks, and live Telegram pins immediately when disarmed.
 */
class PanicService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var wakeLock: PowerManager.WakeLock? = null
    private var fusedClient: FusedLocationProviderClient? = null
    private var locationCallback: LocationCallback? = null
    private var fallbackJob: Job? = null
    private var overlayWatchJob: Job? = null
    private var screenStateReceiver: BroadcastReceiver? = null

    @Volatile
    private var liveMessageId: Long = 0L

    private val http by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP || !PanicController.isArmed(this)) {
            teardownAndStopSelf()
            return START_NOT_STICKY
        }

        startForegroundSafely()
        acquireBoundedWakeLock()
        beginPanicSession()
        return START_STICKY
    }

    private fun startForegroundSafely() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "ARKITAK Panic Mode", NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
            }
        )

        val fullScreenIntent = Intent(this, PanicLockActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val pi = PendingIntent.getActivity(
            this,
            9110,
            fullScreenIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val n: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(com.jarvis.assistant.R.drawable.ic_stat_arkitak)
            .setContentTitle("ARKITAK Panic Mode Active")
            .setContentText("Owner PIN, strict voice, or Telegram disarm required. Emergency calling enabled.")
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setFullScreenIntent(pi, true)
            .setContentIntent(pi)
            .build()

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val fgsType = if (PermissionHelper.hasLocationPermission(this)) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                } else {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                }
                startForeground(NOTIF_ID, n, fgsType)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val fgsType = if (PermissionHelper.hasLocationPermission(this)) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                } else {
                    0
                }
                startForeground(NOTIF_ID, n, fgsType)
            } else {
                startForeground(NOTIF_ID, n)
            }
        } catch (e: Throwable) {
            Log.w(TAG, "startForeground fallback: ${e.message}")
            try { startForeground(NOTIF_ID, n) } catch (_: Throwable) {}
        }
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireBoundedWakeLock() {
        if (wakeLock?.isHeld == true) return
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ARKITAK:PanicServiceLock").apply {
                setReferenceCounted(false)
                acquire(PanicPolicy.MAX_TRACKING_DURATION_MS)
            }
        } catch (e: Throwable) {
            Log.w(TAG, "WakeLock acquire skipped: ${e.message}")
        }
    }

    private fun beginPanicSession() {
        registerScreenStateReceiver()
        if (fallbackJob?.isActive == true) return

        PanicLockActivity.launch(this)
        if (!PanicController.isEmergencyWindowActive()) {
            PanicOverlayWindow.show(this)
        }

        // Send initial report + begin bounded location updates.
        fallbackJob = scope.launch {
            sendInitialActivationReport()
            if (PermissionHelper.hasLocationPermission(this@PanicService)) {
                startFusedLocationUpdates()
            } else {
                sendTelegramText("Location permission is not granted on this phone; live GPS tracking skipped.")
            }

            val deadline = System.currentTimeMillis() + PanicPolicy.MAX_TRACKING_DURATION_MS
            while (isActive && PanicController.isArmed(this@PanicService) && System.currentTimeMillis() < deadline) {
                if (PermissionHelper.hasLocationPermission(this@PanicService) && liveMessageId == 0L) {
                    val fix = try {
                        DeviceLocation.getFix(this@PanicService, preferGps = true, budgetMs = 8_000L, allowStale = true)
                    } catch (_: Throwable) {
                        null
                    }
                    if (fix != null) {
                        publishLiveCoordinate(fix.latitude, fix.longitude, fix.accuracyMeters ?: 0f)
                    }
                }
                delay(20_000L)
            }
            if (isActive && PanicController.isArmed(this@PanicService)) {
                // Tracking duration reached 3h upper bound: stop location updates while remaining locked until disarmed.
                stopLocationUpdatesAndLivePin()
                sendTelegramText("Panic live location reached the 3-hour limit and stopped to preserve battery. Device remains locked until owner disarms.")
            }
        }

        overlayWatchJob = scope.launch {
            while (isActive && PanicController.isArmed(this@PanicService)) {
                val until = PanicPinStore.armedUntilMs(this@PanicService)
                if (PanicPolicy.isTimedPanicExpired(until, System.currentTimeMillis())) {
                    PanicController.disarmOnTimerExpiry(this@PanicService)
                    break
                }
                if (!PanicController.isEmergencyWindowActive()) {
                    try {
                        com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService.instance
                            ?.enforcePanicLockdownPass()
                    } catch (_: Throwable) {}
                    val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
                    val keyguardLocked = km?.isKeyguardLocked == true
                    if (keyguardLocked || !PanicLockActivity.isActivityForeground) {
                        PanicLockActivity.launch(this@PanicService)
                        if (keyguardLocked) {
                            postSilentLockFullScreenIntent()
                        }
                    } else {
                        cancelLockWakeupNotification()
                    }
                    if (!keyguardLocked && !PanicOverlayWindow.isShowing()) {
                        PanicOverlayWindow.show(this@PanicService)
                    }
                    try {
                        com.jarvis.assistant.automation.notifications.ArkitakNotificationListenerService
                            .cancelAllNonSelfOnPanic(this@PanicService)
                    } catch (_: Throwable) {}
                }
                delay(100L)
            }
        }
    }

    private fun registerScreenStateReceiver() {
        if (screenStateReceiver != null) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_CLOSE_SYSTEM_DIALOGS)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (!PanicController.isArmed(this@PanicService) || PanicController.isEmergencyWindowActive()) return
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> {
                        // Stage PanicLockActivity + silent fullScreenIntent immediately on screen off so
                        // standard Android Keyguard never flashes when the screen powers back on.
                        PanicLockActivity.launch(this@PanicService)
                        postSilentLockFullScreenIntent()
                    }
                    Intent.ACTION_SCREEN_ON -> {
                        com.jarvis.assistant.admin.DeviceOwnerManager.setStatusBarDisabledIfDeviceOwner(this@PanicService, true)
                        com.jarvis.assistant.admin.DeviceOwnerManager.setKeyguardDisabledIfDeviceOwner(this@PanicService, true)
                        PanicLockActivity.launch(this@PanicService)
                        val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
                        if (km?.isKeyguardLocked == true) {
                            postSilentLockFullScreenIntent()
                        } else if (!PanicOverlayWindow.isShowing()) {
                            PanicOverlayWindow.show(this@PanicService)
                        }
                    }
                    Intent.ACTION_USER_PRESENT, Intent.ACTION_CLOSE_SYSTEM_DIALOGS -> {
                        cancelLockWakeupNotification()
                        com.jarvis.assistant.admin.DeviceOwnerManager.setStatusBarDisabledIfDeviceOwner(this@PanicService, true)
                        com.jarvis.assistant.admin.DeviceOwnerManager.setKeyguardDisabledIfDeviceOwner(this@PanicService, true)
                        PanicLockActivity.launch(this@PanicService)
                        PanicOverlayWindow.show(this@PanicService)
                    }
                }
            }
        }
        screenStateReceiver = receiver
        try {
            ContextCompat.registerReceiver(this, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        } catch (t: Throwable) {
            Log.w(TAG, "Failed registering screen receiver: ${t.message}")
        }
    }

    private fun unregisterScreenStateReceiver() {
        val r = screenStateReceiver ?: return
        screenStateReceiver = null
        try {
            unregisterReceiver(r)
        } catch (_: Throwable) {}
    }

    private fun postSilentLockFullScreenIntent() {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && !nm.canUseFullScreenIntent()) {
                return
            }
            nm.createNotificationChannel(
                NotificationChannel(LOCK_WAKE_CHANNEL_ID, "ARKITAK Lock Screen Guard", NotificationManager.IMPORTANCE_HIGH).apply {
                    setSound(null, null)
                    enableVibration(false)
                    setShowBadge(false)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                }
            )
            val fullIntent = Intent(this, PanicLockActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                )
            }
            val pi = PendingIntent.getActivity(
                this,
                LOCK_WAKE_NOTIF_ID,
                fullIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val lockNotif = NotificationCompat.Builder(this, LOCK_WAKE_CHANNEL_ID)
                .setSmallIcon(com.jarvis.assistant.R.drawable.ic_stat_arkitak)
                .setContentTitle("Locked by ARKITAK")
                .setContentText("Owner PIN or strict voice required to disarm.")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setSilent(true)
                .setOngoing(true)
                .setFullScreenIntent(pi, true)
                .setContentIntent(pi)
                .build()
            nm.notify(LOCK_WAKE_NOTIF_ID, lockNotif)
        } catch (_: Throwable) {}
    }

    private fun cancelLockWakeupNotification() {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            nm.cancel(LOCK_WAKE_NOTIF_ID)
        } catch (_: Throwable) {}
    }

    private suspend fun sendInitialActivationReport() {
        val batt = PowerGuard.battery(this)
        val net = readNetworkStatus(this)
        val locked = try {
            (getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked
        } catch (_: Throwable) {
            false
        }
        val fix = if (PermissionHelper.hasLocationPermission(this)) {
            try {
                DeviceLocation.getFix(this, preferGps = false, budgetMs = 3_000L, allowStale = true)
            } catch (_: Throwable) {
                null
            }
        } else {
            null
        }
        val locLine = if (fix != null) {
            "Last known location (${fix.ageSeconds}s ago, ±${(fix.accuracyMeters ?: 0f).toInt()}m): https://maps.google.com/?q=${fix.latitude},${fix.longitude}"
        } else {
            "Last known location: unavailable yet"
        }
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        val totalDur = PanicPinStore.armedDurationMs(this)
        val durationLabel = if (totalDur > 0L) PanicPolicy.formatDurationLabel(totalDur) else null
        val report = PanicPolicy.formatPanicStatusText(
            batteryPct = batt.level,
            charging = batt.charging,
            networkStatus = net,
            screenLocked = locked,
            lastLocationLine = locLine,
            timestampText = ts,
            durationLabel = durationLabel
        )
        sendTelegramText(report)
        if (fix != null) {
            publishLiveCoordinate(fix.latitude, fix.longitude, fix.accuracyMeters ?: 0f)
        }
    }

    @SuppressLint("MissingPermission")
    private fun startFusedLocationUpdates() {
        try {
            val client = LocationServices.getFusedLocationProviderClient(this)
            fusedClient = client
            val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 15_000L)
                .setMinUpdateIntervalMillis(10_000L)
                .setDurationMillis(PanicPolicy.MAX_TRACKING_DURATION_MS)
                .build()

            val cb = object : LocationCallback() {
                override fun onLocationResult(result: LocationResult) {
                    if (!PanicController.isArmed(this@PanicService)) return
                    val loc = result.lastLocation ?: return
                    scope.launch {
                        publishLiveCoordinate(loc.latitude, loc.longitude, if (loc.hasAccuracy()) loc.accuracy else 0f)
                    }
                }
            }
            locationCallback = cb
            client.requestLocationUpdates(request, cb, Looper.getMainLooper())
        } catch (e: Throwable) {
            Log.w(TAG, "FusedLocationProviderClient unavailable (${e.message}); using DeviceLocation fallback")
        }
    }

    private fun readNetworkStatus(ctx: Context): String = try {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        when {
            caps == null -> "Offline (no active network)"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Mobile data"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            else -> "Connected"
        }
    } catch (_: Throwable) {
        "Unknown"
    }

    private fun telegramCreds(): Pair<String, String>? {
        val t = TelegramRemote.token(this).trim()
        val c = TelegramRemote.chatId(this).trim()
        if (t.isNotBlank() && c.isNotBlank()) return t to c
        val pg = PowerGuard.store(this)
        val pt = pg.getString("token", "").orEmpty().trim()
        val pc = pg.getString("chat", "").orEmpty().trim()
        return if (pt.isNotBlank() && pc.isNotBlank()) pt to pc else null
    }

    private fun postTelegram(method: String, build: (FormBody.Builder) -> Unit): JSONObject? {
        val (token, chat) = telegramCreds() ?: return null
        return try {
            val fb = FormBody.Builder().add("chat_id", chat)
            build(fb)
            val req = Request.Builder().url("https://api.telegram.org/bot$token/$method").post(fb.build()).build()
            http.newCall(req).execute().use { resp ->
                val j = try { JSONObject(resp.body?.string().orEmpty()) } catch (_: Exception) { JSONObject() }
                if (resp.isSuccessful && j.optBoolean("ok")) j else null
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Telegram $method failed: ${TelegramRouter.redactBotToken(e.message)}")
            null
        }
    }

    private suspend fun sendTelegramText(text: String) {
        val creds = telegramCreds() ?: return
        TelegramBridge.sendMessage(creds.first, creds.second, text)
    }

    private fun publishLiveCoordinate(lat: Double, lon: Double, acc: Float) {
        val mid = liveMessageId
        if (mid == 0L) {
            val liveSecs = (PanicPolicy.MAX_TRACKING_DURATION_MS / 1000L).toInt()
            val j = postTelegram("sendLocation") {
                it.add("latitude", lat.toString())
                    .add("longitude", lon.toString())
                    .add("live_period", liveSecs.toString())
                if (acc > 0f) it.add("horizontal_accuracy", acc.coerceAtMost(1500f).toString())
            }
            liveMessageId = j?.optJSONObject("result")?.optLong("message_id", 0L) ?: 0L
        } else {
            val ok = postTelegram("editMessageLiveLocation") {
                it.add("message_id", mid.toString())
                    .add("latitude", lat.toString())
                    .add("longitude", lon.toString())
                if (acc > 0f) it.add("horizontal_accuracy", acc.coerceAtMost(1500f).toString())
            } != null
            if (!ok) liveMessageId = 0L
        }
    }

    private fun stopLocationUpdatesAndLivePin() {
        try {
            val cb = locationCallback
            if (cb != null) fusedClient?.removeLocationUpdates(cb)
        } catch (_: Throwable) {}
        locationCallback = null
        fusedClient = null

        val mid = liveMessageId
        liveMessageId = 0L
        if (mid > 0L) {
            scope.launch(Dispatchers.IO) {
                postTelegram("stopMessageLiveLocation") { it.add("message_id", mid.toString()) }
            }
        }
    }

    private fun teardownAndStopSelf() {
        unregisterScreenStateReceiver()
        cancelLockWakeupNotification()
        stopLocationUpdatesAndLivePin()
        fallbackJob?.cancel()
        overlayWatchJob?.cancel()
        PanicOverlayWindow.dismiss()
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Throwable) {}
        wakeLock = null
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Throwable) {}
        stopSelf()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (PanicController.isArmed(this) && !PanicController.isEmergencyWindowActive()) {
            start(this)
            PanicController.bringPanicUiToFront(this)
        }
    }

    override fun onDestroy() {
        unregisterScreenStateReceiver()
        cancelLockWakeupNotification()
        stopLocationUpdatesAndLivePin()
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Throwable) {}
        wakeLock = null
        PanicOverlayWindow.dismiss()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "PanicService"
        private const val CHANNEL_ID = "arkitak_panic_mode_service"
        private const val LOCK_WAKE_CHANNEL_ID = "arkitak_panic_lock_wakeup"
        private const val NOTIF_ID = 9111
        private const val LOCK_WAKE_NOTIF_ID = 9112
        private const val ACTION_START = "com.jarvis.assistant.panic.START"
        private const val ACTION_STOP = "com.jarvis.assistant.panic.STOP"

        fun start(ctx: Context) {
            val app = ctx.applicationContext
            try {
                val i = Intent(app, PanicService::class.java).setAction(ACTION_START)
                ContextCompat.startForegroundService(app, i)
            } catch (e: Throwable) {
                Log.w(TAG, "Failed starting PanicService: ${e.message}")
            }
        }

        fun stop(ctx: Context) {
            val app = ctx.applicationContext
            try {
                app.stopService(Intent(app, PanicService::class.java))
            } catch (e: Throwable) {
                Log.w(TAG, "Failed stopping PanicService: ${e.message}")
            }
        }
    }
}
