package com.jarvis.assistant.shizuku

import android.annotation.SuppressLint
import android.content.Context
import android.database.ContentObserver
import android.os.Build
import android.util.Log
import com.jarvis.assistant.shizuku.adb.AdbInvalidPairingCodeException
import com.jarvis.assistant.shizuku.adb.AdbKey
import com.jarvis.assistant.shizuku.adb.AdbMdns
import com.jarvis.assistant.shizuku.adb.AdbMdnsEndpoint
import com.jarvis.assistant.shizuku.adb.AdbPairingClient
import com.jarvis.assistant.shizuku.adb.PreferenceAdbKeyStore
import com.jarvis.assistant.shizuku.adb.WirelessDebuggingMonitor
import com.jarvis.assistant.shizuku.server.ServerLaunchResult
import com.jarvis.assistant.shizuku.server.ShizukuStarter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import java.net.Inet4Address
import java.net.NetworkInterface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class OperationOutcome(
    val success: Boolean,
    val state: ShizukuConnectionState,
    val message: String
)

/**
 * Coordinates Wireless ADB Pairing, mDNS Discovery, Server Initialization & Lifecycle,
 * Binder Connectivity Monitoring, and State Machine enforcement for ARKITAK Advanced Access.
 */
object ShizukuCoordinator {
    private const val TAG = "ShizukuCoordinator"
    private const val PREFS_NAME = "arkitak_shizuku_adb"
    private const val KEY_HAS_PAIRED = "has_paired"
    private const val KEY_LAST_HOST = "last_host"
    private const val KEY_LAST_CONNECT_PORT = "last_connect_port"
    private const val MAX_LOG_LINES = 60

    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _snapshot = MutableStateFlow(ShizukuStatusSnapshot())
    val snapshot: StateFlow<ShizukuStatusSnapshot> = _snapshot.asStateFlow()

    private val _logs = MutableStateFlow<List<String>>(emptyList())
    val logs: StateFlow<List<String>> = _logs.asStateFlow()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var initialized = false

    @Volatile
    private var pairingMdns: AdbMdns? = null

    @Volatile
    private var connectMdns: AdbMdns? = null

    @Volatile
    private var wirelessObserver: ContentObserver? = null

    private val lock = Any()

    fun init(context: Context) {
        val app = context.applicationContext
        appContext = app
        if (!initialized) {
            initialized = true
            try {
                Shizuku.addBinderReceivedListenerSticky {
                    appendLog("Binder received from Shizuku server.")
                    refreshState(app)
                    bgScope.launch { ShizukuGrant.autoOnReady(app) }
                }
                Shizuku.addBinderDeadListener {
                    onBinderDead(app)
                }
                Shizuku.addRequestPermissionResultListener { _, _ ->
                    refreshState(app)
                    bgScope.launch { ShizukuGrant.autoOnReady(app) }
                }
            } catch (t: Throwable) {
                appendLog("Binder listener setup note: ${t.message}")
            }
        }
        refreshState(app)
    }

    fun startDiscoveryAndMonitor(context: Context) {
        val app = context.applicationContext
        init(app)
        if (wirelessObserver == null) {
            wirelessObserver = WirelessDebuggingMonitor.registerObserver(app) { status ->
                updateSnapshot { it.copy(wirelessDebugging = status) }
                appendLog("Wireless Debugging changed: ${status.summary()}")
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (pairingMdns == null) {
                pairingMdns = AdbMdns(app, AdbMdns.TLS_PAIRING) { ep ->
                    onMdnsPairingDiscovered(ep)
                }.also { it.start() }
            }
            if (connectMdns == null) {
                connectMdns = AdbMdns(app, AdbMdns.TLS_CONNECT) { ep ->
                    onMdnsConnectDiscovered(app, ep)
                }.also { it.start() }
            }
        }
        // Pre-warm ADB RSA key & Conscrypt SSLContext off the main thread so pair/start is instant.
        Thread {
            runCatching { AdbKey.getOrCreate(PreferenceAdbKeyStore(prefs(app)), "ARKITAK").sslContext }
        }.apply { isDaemon = true }.start()
        refreshState(app)
    }

    fun stopDiscoveryAndMonitor(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { pairingMdns?.stop() }
            runCatching { connectMdns?.stop() }
        }
        pairingMdns = null
        connectMdns = null
        WirelessDebuggingMonitor.unregisterObserver(context.applicationContext, wirelessObserver)
        wirelessObserver = null
    }

    fun onMdnsPairingDiscovered(endpoint: AdbMdnsEndpoint?) {
        updateSnapshot { it.copy(pairingEndpoint = endpoint) }
        if (endpoint != null) {
            appendLog("mDNS pairing endpoint discovered: ${endpoint.host}:${endpoint.port}")
        }
    }

    fun onMdnsConnectDiscovered(context: Context, endpoint: AdbMdnsEndpoint?) {
        updateSnapshot { it.copy(connectEndpoint = endpoint) }
        if (endpoint != null) {
            prefs(context).edit()
                .putString(KEY_LAST_HOST, endpoint.host)
                .putInt(KEY_LAST_CONNECT_PORT, endpoint.port)
                .apply()
            appendLog("mDNS ADB connect port discovered: ${endpoint.host}:${endpoint.port}")
        }
    }

    fun refreshState(context: Context) {
        val app = context.applicationContext
        val wireless = WirelessDebuggingMonitor.status(app)
        val binderAlive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        val uid = if (binderAlive) runCatching { Shizuku.getUid() }.getOrDefault(-1) else -1
        val ver = if (binderAlive) runCatching { Shizuku.getVersion() }.getOrDefault(-1) else -1
        val selfPerm = binderAlive && runCatching {
            !Shizuku.isPreV11() && Shizuku.checkSelfPermission() == android.content.pm.PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        val hasPaired = prefs(app).getBoolean(KEY_HAS_PAIRED, false)
        val mode = when {
            !binderAlive -> "none"
            uid == 0 -> "root"
            else -> "adb (shell)"
        }

        val current = _snapshot.value.state
        val nextState = when {
            binderAlive && (selfPerm || uid >= 0) -> ShizukuConnectionState.CONNECTED
            current == ShizukuConnectionState.PAIRING || current == ShizukuConnectionState.STARTING_SERVER -> current
            current == ShizukuConnectionState.CONNECTION_LOST -> ShizukuConnectionState.CONNECTION_LOST
            current == ShizukuConnectionState.ERROR -> ShizukuConnectionState.ERROR
            hasPaired -> ShizukuConnectionState.PAIRED
            else -> ShizukuConnectionState.NOT_CONNECTED
        }

        val detail = when (nextState) {
            ShizukuConnectionState.CONNECTED -> "Connected to Shizuku ($mode, UID $uid, API v$ver)."
            ShizukuConnectionState.PAIRED -> "Wireless ADB is paired. Server is not running yet — tap Start / Initialize Server."
            ShizukuConnectionState.PAIRING -> "Exchanging TLS & SPAKE2 pairing keys…"
            ShizukuConnectionState.STARTING_SERVER -> "Launching Shizuku server process & waiting for Binder…"
            ShizukuConnectionState.CONNECTION_LOST -> "Shizuku server Binder disconnected. Tap Reconnect or Start Server."
            ShizukuConnectionState.ERROR -> _snapshot.value.lastError ?: "Error during Shizuku setup."
            ShizukuConnectionState.NOT_CONNECTED -> "Not connected. Pair device via Wireless Debugging or start via Root."
        }

        updateSnapshot {
            it.copy(
                state = nextState,
                statusDetail = detail,
                wirelessDebugging = wireless,
                serverUid = uid,
                serverVersion = ver,
                serverMode = mode,
                binderAlive = binderAlive,
                selfPermissionGranted = selfPerm,
                hasPairedBefore = hasPaired
            )
        }

        if (binderAlive) {
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                bgScope.launch { ShizukuPermissionManager.syncFromLiveBinder(app) }
            } else {
                ShizukuPermissionManager.syncFromLiveBinder(app)
            }
        }
    }

    private fun onBinderDead(context: Context) {
        ShizukuGrant.resetAutoCooldown()
        val wasConnected = _snapshot.value.state == ShizukuConnectionState.CONNECTED
        appendLog("Shizuku server Binder died.")
        updateSnapshot {
            it.copy(
                state = if (wasConnected) ShizukuConnectionState.CONNECTION_LOST else it.state,
                statusDetail = if (wasConnected) {
                    "Shizuku server connection was lost. Tap Reconnect to restart server."
                } else it.statusDetail,
                binderAlive = false,
                serverUid = -1,
                serverVersion = -1,
                serverMode = "none"
            )
        }
        refreshState(context)
    }

    /**
     * Performs Wireless ADB Pairing (`PAIRING` -> `PAIRED` on success, `ERROR` on failure).
     * NEVER sets state to `CONNECTED` upon pairing alone.
     */
    suspend fun pairDevice(
        context: Context,
        hostInput: String,
        port: Int,
        pairingCode: String
    ): OperationOutcome = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val cleanCode = pairingCode.trim().filter { it.isDigit() }
        val cleanHost = hostInput.trim().ifEmpty { detectLocalDeviceIp() ?: "127.0.0.1" }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            val msg = "Wireless ADB pairing requires Android 11+ (API 30). Current API=${Build.VERSION.SDK_INT}."
            transitionError(msg)
            return@withContext OperationOutcome(false, ShizukuConnectionState.ERROR, msg)
        }
        if (port !in 1..65535) {
            val msg = "Invalid pairing port ($port). Enter the 5-digit port shown in 'Pair device with pairing code'."
            transitionError(msg)
            return@withContext OperationOutcome(false, ShizukuConnectionState.ERROR, msg)
        }
        if (cleanCode.length != 6) {
            val msg = "Invalid pairing code. Enter the exact 6-digit Wi-Fi pairing code."
            transitionError(msg)
            return@withContext OperationOutcome(false, ShizukuConnectionState.ERROR, msg)
        }

        updateSnapshot {
            it.copy(
                state = ShizukuConnectionState.PAIRING,
                statusDetail = "Pairing with $cleanHost:$port…",
                lastError = null
            )
        }
        appendLog("Starting Wireless ADB pairing to $cleanHost:$port…")

        return@withContext try {
            val key = AdbKey.getOrCreate(PreferenceAdbKeyStore(prefs(app)), "ARKITAK")
            val ok = AdbPairingClient(cleanHost, port, cleanCode, key).use { client ->
                client.start()
            }
            if (ok) {
                prefs(app).edit()
                    .putBoolean(KEY_HAS_PAIRED, true)
                    .putString(KEY_LAST_HOST, cleanHost)
                    .apply()
                appendLog("Pairing succeeded! Device is PAIRED (server not started yet).")
                updateSnapshot {
                    it.copy(
                        state = ShizukuConnectionState.PAIRED,
                        statusDetail = "Paired successfully! Tap 'Start / Initialize Server' to launch Shizuku and verify Binder.",
                        lastError = null,
                        hasPairedBefore = true
                    )
                }
                OperationOutcome(
                    success = true,
                    state = ShizukuConnectionState.PAIRED,
                    message = "Pairing succeeded. Device is Paired — now start the Shizuku server to connect."
                )
            } else {
                val msg = "Pairing handshake did not complete. Check IP, port, and 6-digit code."
                transitionError(msg)
                OperationOutcome(false, ShizukuConnectionState.ERROR, msg)
            }
        } catch (_: AdbInvalidPairingCodeException) {
            val msg = "Incorrect 6-digit pairing code or peer verification failed."
            transitionError(msg)
            OperationOutcome(false, ShizukuConnectionState.ERROR, msg)
        } catch (t: Throwable) {
            val msg = "Pairing failed: ${t.message ?: t.javaClass.simpleName}"
            transitionError(msg)
            OperationOutcome(false, ShizukuConnectionState.ERROR, msg)
        }
    }

    /**
     * Starts or re-initializes the Shizuku server (`STARTING_SERVER` -> `CONNECTED` only after Binder verified).
     */
    suspend fun startServer(
        context: Context,
        adbHost: String? = null,
        adbPort: Int? = null
    ): OperationOutcome = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        if (runCatching { Shizuku.pingBinder() }.getOrDefault(false)) {
            refreshState(app)
            return@withContext OperationOutcome(true, ShizukuConnectionState.CONNECTED, _snapshot.value.statusDetail)
        }

        updateSnapshot {
            it.copy(
                state = ShizukuConnectionState.STARTING_SERVER,
                statusDetail = "Initializing Shizuku server and verifying Binder…",
                lastError = null
            )
        }
        appendLog("Starting Shizuku server…")

        val cachedPort = prefs(app).getInt(KEY_LAST_CONNECT_PORT, -1).takeIf { it in 1..65535 }
        val snap = _snapshot.value
        var resolvedEndpoint = snap.connectEndpoint
        if (adbPort == null && resolvedEndpoint == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val probeTimeout = if (cachedPort != null) 1_000L else 1_500L
            resolvedEndpoint = discoverConnectEndpointOnce(app, timeoutMs = probeTimeout)
            if (resolvedEndpoint != null) {
                onMdnsConnectDiscovered(app, resolvedEndpoint)
            }
        }

        val host = adbHost?.takeIf { it.isNotBlank() }
            ?: resolvedEndpoint?.host
            ?: prefs(app).getString(KEY_LAST_HOST, null)
            ?: detectLocalDeviceIp()
            ?: "127.0.0.1"
        val port = adbPort?.takeIf { it in 1..65535 }
            ?: resolvedEndpoint?.port
            ?: cachedPort

        var result: ServerLaunchResult = when {
            port != null -> {
                appendLog("Launching server via Wireless ADB ($host:$port)…")
                ShizukuStarter.startViaAdb(app, host, port)
            }
            ShizukuStarter.isRootAvailable() -> {
                appendLog("Launching server via Root (su)…")
                ShizukuStarter.startViaRoot(app)
            }
            else -> {
                appendLog("No ADB connect port discovered; probing ADB TCP 5555 fallback…")
                ShizukuStarter.startViaAdb(app, "127.0.0.1", 5555)
            }
        }

        // If launch failed on a cached/stale connect port (e.g. Wireless Debugging toggled/restarted),
        // probe live mDNS once and retry if a newer endpoint is advertised. Only drop connectEndpoint
        // when the port was genuinely unreachable/refused.
        if (!result.launched && adbPort == null && port != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val fresh = discoverConnectEndpointOnce(app, timeoutMs = 1_500L)
            if (fresh != null && (fresh.port != port || fresh.host != host)) {
                onMdnsConnectDiscovered(app, fresh)
                appendLog("Retrying server launch on fresh mDNS endpoint ${fresh.host}:${fresh.port}…")
                result = ShizukuStarter.startViaAdb(app, fresh.host, fresh.port)
            } else if (result.message.contains("Unable to connect to ADB", ignoreCase = true)) {
                prefs(app).edit().remove(KEY_LAST_CONNECT_PORT).apply()
                updateSnapshot { it.copy(connectEndpoint = null) }
            }
        }

        if (result.launched && result.binderVerified) {
            appendLog("Server verified live! Binder ping OK (UID ${result.uid}).")
            refreshState(app)
            bgScope.launch { ShizukuGrant.autoOnReady(app) }
            OperationOutcome(true, ShizukuConnectionState.CONNECTED, result.message)
        } else {
            val pairedBefore = prefs(app).getBoolean(KEY_HAS_PAIRED, false)
            val wirelessOn = WirelessDebuggingMonitor.status(app).wirelessDebuggingEnabled
            val msg = when {
                result.launched -> result.message
                !wirelessOn && !ShizukuStarter.isRootAvailable() ->
                    "Wireless Debugging is OFF. Turn on 'Wireless debugging' in Developer options, then tap Start / Initialize Server."
                !pairedBefore && !ShizukuStarter.isRootAvailable() ->
                    "${result.message} Pair this device via Wireless ADB Pairing (6-digit code) first, then retry."
                else -> result.message
            }
            appendLog("Server start did not reach Connected: $msg")
            updateSnapshot {
                it.copy(
                    state = ShizukuConnectionState.ERROR,
                    statusDetail = msg,
                    lastError = msg,
                    binderAlive = false
                )
            }
            OperationOutcome(false, ShizukuConnectionState.ERROR, msg)
        }
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.R)
    private fun discoverConnectEndpointOnce(context: Context, timeoutMs: Long): AdbMdnsEndpoint? {
        val latch = java.util.concurrent.CountDownLatch(1)
        var found: AdbMdnsEndpoint? = null
        val probe = AdbMdns(context, AdbMdns.TLS_CONNECT) { ep ->
            if (ep != null && found == null) {
                found = ep
                latch.countDown()
            }
        }
        return try {
            probe.start()
            latch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            found
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { probe.stop() }
        }
    }

    @SuppressLint("RestrictedApi")
    fun disconnect(context: Context) {
        ShizukuGrant.resetAutoCooldown()
        val app = context.applicationContext
        if (runCatching { Shizuku.pingBinder() }.getOrDefault(false)) {
            runCatching { Shizuku.exit() }
                .onFailure { appendLog("External Shizuku exit restricted or server stopped: ${it.message}") }
        }
        appendLog("Disconnected Shizuku server session.")
        updateSnapshot {
            it.copy(
                state = if (prefs(app).getBoolean(KEY_HAS_PAIRED, false)) {
                    ShizukuConnectionState.PAIRED
                } else {
                    ShizukuConnectionState.NOT_CONNECTED
                },
                statusDetail = "Server disconnected.",
                binderAlive = false,
                serverUid = -1,
                serverVersion = -1,
                serverMode = "none"
            )
        }
    }

    fun buildDiagnosticsReport(context: Context): String {
        val snap = _snapshot.value
        val pendingCount = ShizukuPermissionManager.getPendingRequests(context).size
        val grantedCount = ShizukuPermissionManager.getGrantedApps(context).size
        return buildString {
            appendLine("Connection State: ${snap.state.label}")
            appendLine("Status Detail: ${snap.statusDetail}")
            appendLine("Wireless Debugging: ${snap.wirelessDebugging.summary()}")
            appendLine("ADB Enabled: ${snap.wirelessDebugging.adbEnabled}")
            appendLine("Binder Alive: ${snap.binderAlive}")
            appendLine("Server UID: ${snap.serverUid} (${snap.serverMode})")
            appendLine("Server Version: ${snap.serverVersion}")
            appendLine("ARKITAK Self Permission: ${snap.selfPermissionGranted}")
            appendLine("Paired Before: ${snap.hasPairedBefore}")
            appendLine("mDNS Pairing Endpoint: ${snap.pairingEndpoint?.let { "${it.host}:${it.port}" } ?: "none"}")
            appendLine("mDNS Connect Endpoint: ${snap.connectEndpoint?.let { "${it.host}:${it.port}" } ?: "none"}")
            appendLine("Pending App Requests: $pendingCount | Authorized Apps: $grantedCount")
            snap.lastError?.let { appendLine("Last Error: $it") }
        }.trim()
    }

    fun resetForTest(context: Context? = null) {
        context?.let {
            prefs(it).edit().clear().apply()
        }
        _logs.value = emptyList()
        _snapshot.value = ShizukuStatusSnapshot()
    }

    internal fun transitionForTest(
        state: ShizukuConnectionState,
        detail: String,
        error: String? = null,
        hasPairedBefore: Boolean = state.isPairedOrHigher(),
        binderAlive: Boolean = state == ShizukuConnectionState.CONNECTED
    ) {
        updateSnapshot {
            it.copy(
                state = state,
                statusDetail = detail,
                lastError = error,
                hasPairedBefore = hasPairedBefore,
                binderAlive = binderAlive
            )
        }
    }

    private fun transitionError(message: String) {
        appendLog("ERROR: $message")
        updateSnapshot {
            it.copy(
                state = ShizukuConnectionState.ERROR,
                statusDetail = message,
                lastError = message
            )
        }
    }

    private fun updateSnapshot(transform: (ShizukuStatusSnapshot) -> ShizukuStatusSnapshot) {
        synchronized(lock) {
            _snapshot.value = transform(_snapshot.value)
        }
    }

    private fun appendLog(line: String) {
        Log.i(TAG, line)
        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        synchronized(lock) {
            val next = (_logs.value + "[$ts] $line").takeLast(MAX_LOG_LINES)
            _logs.value = next
        }
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun detectLocalDeviceIp(): String? {
        return try {
            NetworkInterface.getNetworkInterfaces()?.toList()?.forEach { iface ->
                if (!iface.isUp || iface.isLoopback) return@forEach
                iface.inetAddresses?.toList()?.forEach { addr ->
                    if (!addr.isLoopbackAddress && addr is Inet4Address) {
                        return addr.hostAddress
                    }
                }
            }
            null
        } catch (_: Throwable) {
            null
        }
    }
}
