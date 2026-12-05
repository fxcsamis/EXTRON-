package com.jarvis.assistant.network

import android.util.Base64
import android.util.Log
import com.jarvis.assistant.data.model.*
import kotlinx.coroutines.*
import okhttp3.*
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class GeminiLiveWebSocket(
    private val apiKey: String,
    private val model: String,
    private val voiceName: String,
    private val systemPrompt: String,
    private val listener: Listener,
    private val customEndpoint: String = ""
) {
    interface Listener {
        fun onConnectionStateChanged(status: String)
        fun onAudioDataReceived(pcmData: ByteArray)
        fun onAssistantTextReceived(textChunk: String)
        fun onUserTextReceived(textChunk: String)
        fun onInterrupted()
        fun onTurnCompleted()
        fun onError(message: String, isFatal: Boolean = false, errorCode: String? = null)
        fun onToolCall(callId: String, name: String, args: JSONObject)
        fun onToolCallBatch(calls: List<com.jarvis.assistant.automation.tools.ToolBatchExecutor.BatchToolCall>) {
            calls.forEach { onToolCall(it.callId, it.name, it.args) }
        }
    }

    internal enum class SetupProfile {
        FULL,
        COMPAT,
        MINIMAL
    }

    private data class DiscoveredCache(
        val models: List<String>,
        val fetchedAtMs: Long
    )

    companion object {
        private const val TAG = "GeminiLiveWebSocket"
        private const val SETUP_TIMEOUT_MS = 10_000L
        private const val MODELS_DISCOVERY_TTL_MS = 5 * 60_000L
        private const val MAX_QUEUED_TEXT_MESSAGES = 16

        // Shared OkHttpClient across all sessions — reuses connection pool, DNS cache, and TLS sessions
        private val sharedClient = OkHttpClient.Builder()
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .connectTimeout(8, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .pingInterval(45, TimeUnit.SECONDS)
            .build()

        private val discoveryHttpClient = OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.SECONDS)
            .build()

        private val discoveredBidiModelsByKey = ConcurrentHashMap<Int, DiscoveredCache>()
        private val workingModelByKey = ConcurrentHashMap<Int, String>()

        internal fun normalizeRequestedModel(rawModel: String): String {
            val trimmed = rawModel.trim()
            if (trimmed.isBlank() || GeminiConstants.isLegacyVirtualModel(trimmed)) {
                return GeminiConstants.DEFAULT_MODEL
            }
            return GeminiConstants.normalizeModelName(trimmed)
        }

        internal fun buildWebSocketUrl(apiKey: String, customEndpoint: String = ""): String {
            val base = customEndpoint.trim().ifBlank { GeminiConstants.WS_BASE_URL }.let { raw ->
                when {
                    raw.startsWith("https://", ignoreCase = true) -> "wss://" + raw.removePrefix("https://")
                    raw.startsWith("http://", ignoreCase = true) -> "ws://" + raw.removePrefix("http://")
                    else -> raw
                }
            }.trimEnd('/')
            return if (base.contains("key=", ignoreCase = true)) {
                base
            } else {
                val sep = if (base.contains("?")) "&" else "?"
                "$base${sep}key=$apiKey"
            }
        }

        internal fun parseBidiModelsFromListJson(jsonBody: String): List<String> {
            val arr = JSONObject(jsonBody).optJSONArray("models") ?: return emptyList()
            val found = ArrayList<String>()
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val name = item.optString("name", "").trim()
                if (name.isBlank()) continue
                val methods = item.optJSONArray("supportedGenerationMethods") ?: continue
                var supportsBidi = false
                for (j in 0 until methods.length()) {
                    if (methods.optString(j).equals("bidiGenerateContent", ignoreCase = true)) {
                        supportsBidi = true
                        break
                    }
                }
                if (supportsBidi) {
                    found += GeminiConstants.normalizeModelName(name)
                }
            }
            // Prioritize proven native-audio / 2.5 live models first, then other bidi models
            return found.distinct().sortedBy { modelName ->
                val lower = modelName.lowercase()
                when {
                    lower.contains("2.5") && lower.contains("native-audio") && lower.contains("preview") -> 0
                    lower.contains("2.5") && lower.contains("native-audio") -> 1
                    lower.contains("2.5") && lower.contains("live") -> 2
                    lower.contains("2.0") && lower.contains("live") -> 3
                    lower.contains("3.1") && lower.contains("live") -> 4
                    else -> 5
                }
            }
        }

        internal fun buildSetupPayloadJson(
            modelName: String,
            voiceName: String,
            systemPrompt: String,
            resumeHandle: String?,
            profile: SetupProfile,
            toolsArray: JSONArray = com.jarvis.assistant.automation.tools.ArkitakToolCatalog.allFunctionDeclarationsArray()
        ): JSONObject {
            val setupBody = JSONObject().apply {
                put("model", modelName)
                if (profile == SetupProfile.FULL) {
                    put("realtime_input_config", JSONObject().apply {
                        put("automatic_activity_detection", JSONObject().apply {
                            put("start_of_speech_sensitivity", "START_SENSITIVITY_HIGH")
                            put("end_of_speech_sensitivity", "END_SENSITIVITY_HIGH")
                            put("prefix_padding_ms", 250)
                            put("silence_duration_ms", 700)
                        })
                    })
                }
                if (profile != SetupProfile.MINIMAL) {
                    put("input_audio_transcription", JSONObject())
                    put("output_audio_transcription", JSONObject())
                }
                if (profile == SetupProfile.FULL) {
                    put("context_window_compression", JSONObject().apply { put("sliding_window", JSONObject()) })
                    put("session_resumption", JSONObject().apply {
                        if (!resumeHandle.isNullOrBlank()) put("handle", resumeHandle)
                    })
                }
                put("system_instruction", JSONObject().apply {
                    put("parts", JSONArray().put(JSONObject().put("text", systemPrompt)))
                })
                put("generation_config", JSONObject().apply {
                    put("response_modalities", JSONArray().put("AUDIO"))
                    if (voiceName.isNotBlank()) {
                        put("speech_config", JSONObject().apply {
                            put("voice_config", JSONObject().apply {
                                put("prebuilt_voice_config", JSONObject().apply {
                                    put("voice_name", voiceName)
                                })
                            })
                        })
                    }
                    put("temperature", 0.75)
                    if (profile == SetupProfile.FULL && modelName.contains("2.5")) {
                        put("thinking_config", JSONObject().apply {
                            put("thinking_budget", 512)
                        })
                    }
                })
                if (toolsArray.length() > 0) {
                    put("tools", JSONArray().put(JSONObject().apply {
                        put("functionDeclarations", toolsArray)
                    }))
                }
            }
            return JSONObject().put("setup", setupBody)
        }
    }

    private val client = sharedClient
    private val keyHash = apiKey.hashCode()

    private val candidateModels = mutableListOf<String>()
    private var modelIndex = 0
    private var activeProfile = SetupProfile.FULL
    private var activeModel: String = resolveInitialModel()

    private var webSocket: WebSocket? = null
    private val isConnected = AtomicBoolean(false)
    private val isSetupComplete = AtomicBoolean(false)
    private val isManuallyStopped = AtomicBoolean(false)
    private var coroutineScope: CoroutineScope? = null

    private var sessionRenewalJob: Job? = null
    private var reconnectJob: Job? = null
    private var setupWatchdogJob: Job? = null
    private val reconnectAttempts = AtomicInteger(0)
    private val pendingClientContentQueue = ConcurrentLinkedQueue<String>()
    @Volatile private var lastErrorWasQuota = false
    @Volatile private var discoveryAttempted = false
    @Volatile private var resumeHandle: String? = null
    @Volatile private var turnDoneSent = false
    private var turnDoneFallbackJob: Job? = null
    var promptProvider: (() -> String)? = null

    init {
        rebuildCandidateModels(emptyList())
    }

    private fun resolveInitialModel(): String {
        workingModelByKey[keyHash]?.let { cached ->
            if (cached.isNotBlank()) return cached
        }
        return normalizeRequestedModel(model)
    }

    private fun rebuildCandidateModels(discovered: List<String>) {
        val requested = normalizeRequestedModel(model)
        val merged = LinkedHashSet<String>()
        workingModelByKey[keyHash]?.takeIf { it.isNotBlank() }?.let { merged.add(it) }
        if (discovered.isNotEmpty()) {
            if (requested in discovered) merged.add(requested)
            merged.addAll(discovered)
        } else {
            merged.add(requested)
        }
        merged.addAll(GeminiConstants.LIVE_FALLBACK_MODELS)
        synchronized(candidateModels) {
            candidateModels.clear()
            candidateModels.addAll(merged)
            val currentIdx = candidateModels.indexOf(activeModel)
            modelIndex = if (currentIdx >= 0) currentIdx else 0
            if (candidateModels.isNotEmpty()) {
                activeModel = candidateModels[modelIndex]
            }
        }
    }

    internal fun currentModelName(): String = activeModel

    internal fun pendingTextCount(): Int = pendingClientContentQueue.size

    fun isSessionReady(): Boolean = isConnected.get() && isSetupComplete.get()

    fun connect(scope: CoroutineScope) {
        coroutineScope = scope
        isManuallyStopped.set(false)
        reconnectAttempts.set(0)
        lastErrorWasQuota = false
        discoveryAttempted = false
        activeProfile = SetupProfile.FULL
        initiateConnection()
    }

    private fun initiateConnection() {
        if (apiKey.isBlank()) {
            Log.e(TAG, "Gemini API Key is empty. Aborting connection.")
            listener.onError("Gemini API Key is missing. Please configure it in Settings.", isFatal = true, errorCode = "API_KEY_MISSING")
            listener.onConnectionStateChanged("OFFLINE")
            return
        }

        listener.onConnectionStateChanged("CONNECTING...")

        try {
            val url = buildWebSocketUrl(apiKey, customEndpoint)
            val request = Request.Builder()
                .url(url)
                .build()

            val socketRef = client.newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    Log.d(TAG, "WebSocket connected to Gemini Live (model=$activeModel, profile=$activeProfile). Sending BidiSetup...")
                    isConnected.set(true)
                    isSetupComplete.set(false)
                    listener.onConnectionStateChanged("CONFIGURING...")
                    armSetupWatchdog(webSocket)
                    sendSetupMessage(webSocket)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    handleIncomingMessage(text)
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    handleIncomingMessage(bytes.utf8())
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    Log.d(TAG, "WebSocket closing: $code / $reason")
                    webSocket.close(1000, null)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    Log.d(TAG, "WebSocket closed: $code / $reason (setupComplete=${isSetupComplete.get()}, model=$activeModel, profile=$activeProfile)")
                    val hadCompletedSetup = isSetupComplete.get()
                    if (!hadCompletedSetup && resumeHandle != null) resumeHandle = null
                    isConnected.set(false)
                    isSetupComplete.set(false)
                    stopTimers()

                    val isApiKeyError = reason.contains("API_KEY_INVALID", ignoreCase = true) ||
                        reason.contains("API key not valid", ignoreCase = true) ||
                        reason.contains("API key", ignoreCase = true) ||
                        reason.contains("key invalid", ignoreCase = true)
                    if (isApiKeyError) {
                        Log.e(TAG, "Gemini rejected session due to invalid API key (code=$code, reason=$reason)")
                        listener.onError("Invalid API Key: Google rejected the key. Please verify your Gemini API key in Settings.", isFatal = true, errorCode = "API_KEY_INVALID")
                        listener.onConnectionStateChanged("ERROR • INVALID KEY")
                        return
                    }

                    val isQuotaError = reason.contains("RESOURCE_EXHAUSTED", ignoreCase = true) ||
                        reason.contains("quota", ignoreCase = true)
                    if (isQuotaError) {
                        lastErrorWasQuota = true
                        Log.w(TAG, "Gemini rate-limited or connection collision (code=$code, reason=$reason). Retrying in cooldown...")
                        listener.onConnectionStateChanged("COOLDOWN • RETRYING")
                        scheduleReconnect()
                        return
                    }
                    lastErrorWasQuota = false

                    if (code == 1008 || !hadCompletedSetup) {
                        handlePreSetupOrPolicyFailure(code, reason)
                    } else if (!isManuallyStopped.get()) {
                        listener.onConnectionStateChanged("RECONNECTING...")
                        scheduleReconnect()
                    } else {
                        listener.onConnectionStateChanged("OFFLINE")
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    val code = response?.code ?: 0
                    val responseBody = try { response?.body?.string() } catch (_: Exception) { null }
                    val errorMsg = t.message ?: "WebSocket connection failure"
                    Log.e(TAG, "WebSocket failure: code=$code, errorMsg=$errorMsg, body=$responseBody", t)
                    if (!isSetupComplete.get() && resumeHandle != null) resumeHandle = null
                    isConnected.set(false)
                    isSetupComplete.set(false)
                    stopTimers()

                    val isApiKeyError = code == 400 || code == 401 || code == 403 ||
                        errorMsg.contains("401") || errorMsg.contains("403") ||
                        errorMsg.contains("API_KEY_INVALID", ignoreCase = true) ||
                        errorMsg.contains("API key not valid", ignoreCase = true) ||
                        (responseBody?.contains("API_KEY_INVALID", ignoreCase = true) == true) ||
                        (responseBody?.contains("API key not valid", ignoreCase = true) == true)

                    val isQuotaError = code == 429 ||
                        errorMsg.contains("429") ||
                        errorMsg.contains("RESOURCE_EXHAUSTED", ignoreCase = true) ||
                        errorMsg.contains("quota", ignoreCase = true) ||
                        (responseBody?.contains("RESOURCE_EXHAUSTED", ignoreCase = true) == true)

                    if (isApiKeyError) {
                        Log.e(TAG, "Fatal failure: Invalid API Key (HTTP $code: $errorMsg)")
                        listener.onError("Invalid API Key: Google rejected the key. Please verify your Gemini API key in Settings.", isFatal = true, errorCode = "API_KEY_INVALID")
                        listener.onConnectionStateChanged("ERROR • INVALID KEY")
                        return
                    }

                    if (isQuotaError) {
                        lastErrorWasQuota = true
                        Log.w(TAG, "Quota / rate limit hit (HTTP $code: $errorMsg). Retrying in cooldown...")
                        listener.onConnectionStateChanged("COOLDOWN • RETRYING")
                        scheduleReconnect()
                        return
                    }
                    lastErrorWasQuota = false

                    if (!isManuallyStopped.get()) {
                        listener.onError("Connection lost: $errorMsg. Retrying...", isFatal = false, errorCode = "CONNECTION_ERROR")
                        listener.onConnectionStateChanged("RECONNECTING...")
                        scheduleReconnect()
                    } else {
                        listener.onConnectionStateChanged("OFFLINE")
                    }
                }
            })
            webSocket = socketRef
        } catch (e: Exception) {
            Log.e(TAG, "Error initiating WebSocket connection: ${e.message}", e)
            listener.onError("Connection failed: ${e.message}", isFatal = true, errorCode = "CONNECTION_FAILED")
            listener.onConnectionStateChanged("OFFLINE")
        }
    }

    private fun armSetupWatchdog(socket: WebSocket) {
        setupWatchdogJob?.cancel()
        setupWatchdogJob = coroutineScope?.launch(Dispatchers.IO) {
            delay(SETUP_TIMEOUT_MS)
            if (isActive && webSocket === socket && isConnected.get() && !isSetupComplete.get() && !isManuallyStopped.get()) {
                Log.w(TAG, "BidiSetup timed out after ${SETUP_TIMEOUT_MS}ms on $activeModel ($activeProfile)")
                socket.close(1008, "BidiSetup timeout")
            }
        }
    }

    private fun handlePreSetupOrPolicyFailure(code: Int, reason: String) {
        if (isManuallyStopped.get()) {
            listener.onConnectionStateChanged("OFFLINE")
            return
        }
        val lower = reason.lowercase()
        val isModelError = lower.contains("bidigeneratecontent") ||
            lower.contains("not found") ||
            lower.contains("not supported") ||
            lower.contains("is not supported") ||
            lower.contains("unknown model")

        val isSchemaOrFieldError = lower.contains("invalid json") ||
            lower.contains("unknown name") ||
            lower.contains("invalid argument") ||
            lower.contains("cannot find field") ||
            lower.contains("thinking") ||
            lower.contains("session_resumption") ||
            lower.contains("context_window_compression") ||
            lower.contains("realtime_input_config") ||
            lower.contains("items")

        if (isSchemaOrFieldError && activeProfile != SetupProfile.MINIMAL) {
            activeProfile = if (activeProfile == SetupProfile.FULL) SetupProfile.COMPAT else SetupProfile.MINIMAL
            Log.w(TAG, "Setup field rejected on $activeModel ($reason). Retrying with profile=$activeProfile")
            listener.onConnectionStateChanged("RECONNECTING...")
            scheduleImmediateFallbackReconnect()
            return
        }

        // First discover real bidiGenerateContent models from the user's API key if we haven't yet.
        val scope = coroutineScope
        if (!discoveryAttempted && scope != null) {
            discoveryAttempted = true
            listener.onConnectionStateChanged("RECONNECTING...")
            reconnectJob?.cancel()
            reconnectJob = scope.launch(Dispatchers.IO) {
                val discovered = discoverBidiModelsFromApi()
                if (discovered.isNotEmpty()) {
                    rebuildCandidateModels(discovered)
                }
                if (advanceToNextModel(preferFirstDiscovered = isModelError && discovered.isNotEmpty())) {
                    if (!isManuallyStopped.get()) initiateConnection()
                } else {
                    reportFatalSetupFailure(code, reason)
                }
            }
            return
        }

        if (advanceToNextModel(preferFirstDiscovered = false)) {
            Log.w(TAG, "Switching Gemini Live model/profile -> model=$activeModel profile=$activeProfile after $code ($reason)")
            listener.onConnectionStateChanged("RECONNECTING...")
            scheduleImmediateFallbackReconnect()
        } else if (code == 1008) {
            reportFatalSetupFailure(code, reason)
        } else {
            listener.onConnectionStateChanged("RECONNECTING...")
            scheduleReconnect()
        }
    }

    private fun advanceToNextModel(preferFirstDiscovered: Boolean): Boolean {
        if (activeProfile != SetupProfile.MINIMAL && !preferFirstDiscovered) {
            // Try stepping down profile once per model if setup wasn't explicitly model-not-found
            activeProfile = if (activeProfile == SetupProfile.FULL) SetupProfile.COMPAT else SetupProfile.MINIMAL
            return true
        }
        synchronized(candidateModels) {
            val nextIdx = modelIndex + 1
            if (nextIdx < candidateModels.size) {
                modelIndex = nextIdx
                activeModel = candidateModels[modelIndex]
                activeProfile = SetupProfile.FULL
                return true
            }
        }
        return false
    }

    private fun reportFatalSetupFailure(code: Int, reason: String) {
        val cleanReason = reason.ifBlank { "WebSocket close $code during BidiSetup" }
        Log.e(TAG, "All Gemini Live fallback models failed ($cleanReason)")
        listener.onError(
            "Gemini Live setup rejected ($cleanReason). Open Settings -> API & Connection and tap Test Connection.",
            isFatal = true,
            errorCode = "SETUP_REJECTED"
        )
        listener.onConnectionStateChanged("OFFLINE")
    }

    private fun scheduleImmediateFallbackReconnect() {
        reconnectJob?.cancel()
        reconnectJob = coroutineScope?.launch(Dispatchers.IO) {
            delay(350L)
            if (!isManuallyStopped.get()) {
                initiateConnection()
            }
        }
    }

    private fun discoverBidiModelsFromApi(): List<String> {
        val cached = discoveredBidiModelsByKey[keyHash]
        val now = System.currentTimeMillis()
        if (cached != null && now - cached.fetchedAtMs < MODELS_DISCOVERY_TTL_MS) {
            return cached.models
        }
        return try {
            val req = Request.Builder()
                .url("https://generativelanguage.googleapis.com/v1beta/models?pageSize=200")
                .header("x-goog-api-key", apiKey)
                .build()
            discoveryHttpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                val body = resp.body?.string().orEmpty()
                val models = parseBidiModelsFromListJson(body)
                if (models.isNotEmpty()) {
                    discoveredBidiModelsByKey[keyHash] = DiscoveredCache(models, now)
                    Log.i(TAG, "Discovered ${models.size} bidiGenerateContent models: ${models.joinToString()}")
                }
                models
            }
        } catch (e: Exception) {
            Log.w(TAG, "Bidi model discovery failed: ${e.message}")
            emptyList()
        }
    }

    private fun sendSetupMessage(ws: WebSocket) {
        val effectivePrompt = promptProvider?.invoke()?.takeIf { it.isNotBlank() } ?: systemPrompt
        val setup = buildSetupPayloadJson(
            modelName = activeModel,
            voiceName = voiceName,
            systemPrompt = effectivePrompt,
            resumeHandle = resumeHandle,
            profile = activeProfile
        )
        val json = setup.toString()
        Log.d(TAG, "Sending BidiSetup payload (model=$activeModel, profile=$activeProfile, bytes=${json.length})")
        ws.send(json)
    }

    private fun handleIncomingMessage(jsonText: String) {
        try {
            val json = JSONObject(jsonText)

            // Check if server returned an error payload
            if (json.has("error")) {
                val errObj = json.optJSONObject("error")
                val errMsg = errObj?.optString("message", "") ?: json.optString("error", "Unknown error")
                val errCode = errObj?.optInt("code", 0) ?: 0
                Log.e(TAG, "Server returned error: code=$errCode, message=$errMsg")
                val isApiKey = errMsg.contains("API_KEY_INVALID", ignoreCase = true) ||
                    errMsg.contains("API key not valid", ignoreCase = true) ||
                    errCode == 401 || errCode == 403
                val isQuota = errMsg.contains("RESOURCE_EXHAUSTED", ignoreCase = true) ||
                    errMsg.contains("quota", ignoreCase = true) ||
                    errCode == 429
                if (isApiKey) {
                    listener.onError("Invalid API Key: $errMsg", isFatal = true, errorCode = "API_KEY_INVALID")
                    listener.onConnectionStateChanged("ERROR • INVALID KEY")
                } else if (isQuota) {
                    listener.onError("API Quota Exceeded: $errMsg", isFatal = true, errorCode = "QUOTA_EXCEEDED")
                    listener.onConnectionStateChanged("ERROR • QUOTA EXCEEDED")
                } else {
                    listener.onError("Gemini Error ($errCode): $errMsg", isFatal = false)
                }
                return
            }

            // 0. Server setupComplete handshake acknowledgment
            if (json.has("setupComplete")) {
                onSessionBecameLive()
                return
            }

            // Ensure session is marked ready if server sends content before explicit setupComplete
            if (!isSetupComplete.get() && (json.has("serverContent") || json.has("toolCall"))) {
                onSessionBecameLive()
            }

            // Session resumption handle (lets a reconnect continue the same conversation)
            json.optJSONObject("sessionResumptionUpdate")?.let { u ->
                val h = u.optString("newHandle", "")
                if (u.optBoolean("resumable", false) && h.isNotBlank()) resumeHandle = h
                return
            }
            // The server will close this session soon: reconnect now (with the handle) instead of dropping mid-answer
            if (json.has("goAway")) {
                Log.w(TAG, "Server sent goAway: renewing the session")
                if (!isManuallyStopped.get()) webSocket?.close(1000, "Session renewal")
                return
            }

            // 1. Top-level toolCall
            val topToolCall = json.optJSONObject("toolCall")
            if (topToolCall != null) {
                dispatchFunctionCallsArray(topToolCall.optJSONArray("functionCalls"), source = "topLevel")
                return
            }

            // 2. serverContent
            val serverContent = json.optJSONObject("serverContent")
            if (serverContent != null) {
                val scToolCall = serverContent.optJSONObject("toolCall")
                if (scToolCall != null) {
                    dispatchFunctionCallsArray(scToolCall.optJSONArray("functionCalls"), source = "serverContent")
                }

                val inputTrans = serverContent.optJSONObject("inputTranscription")
                if (inputTrans != null) {
                    var userText = inputTrans.optString("text", "").trim()
                    if (userText.isEmpty()) {
                        val parts = inputTrans.optJSONArray("parts")
                        if (parts != null) {
                            val sb = StringBuilder()
                            for (p in 0 until parts.length()) {
                                val pObj = parts.optJSONObject(p)
                                sb.append(pObj?.optString("text", "") ?: "")
                            }
                            userText = sb.toString().trim()
                        }
                    }
                    if (userText.isNotBlank()) {
                        listener.onUserTextReceived(userText)
                    }
                }

                var hasOutputTranscriptionText = false
                val outputTrans = serverContent.optJSONObject("outputTranscription")
                if (outputTrans != null) {
                    var outText = outputTrans.optString("text", "")
                    if (outText.isEmpty()) {
                        val parts = outputTrans.optJSONArray("parts")
                        if (parts != null) {
                            val sb = StringBuilder()
                            for (p in 0 until parts.length()) {
                                val pObj = parts.optJSONObject(p)
                                sb.append(pObj?.optString("text", "") ?: "")
                            }
                            outText = sb.toString()
                        }
                    }
                    if (outText.isNotEmpty()) {
                        hasOutputTranscriptionText = true
                        listener.onAssistantTextReceived(outText)
                    }
                }

                if (serverContent.optBoolean("interrupted", false)) {
                    Log.d(TAG, "Server signaled turn interrupted")
                    turnDoneFallbackJob?.cancel()
                    turnDoneSent = false
                    listener.onInterrupted()
                }

                val modelTurn = serverContent.optJSONObject("modelTurn")
                if (modelTurn != null) {
                    val parts = modelTurn.optJSONArray("parts")
                    if (parts != null) {
                        for (i in 0 until parts.length()) {
                            val part = parts.getJSONObject(i)
                            val isThought = part.optBoolean("thought", false)
                            if (isThought) {
                                Log.d(TAG, "Suppressed model thought part: ${part.optString("text").take(40)}")
                                continue
                            }
                            val text = part.optString("text", "")
                            val isThinkingLeak = text.startsWith("**") && (
                                text.contains("thinking", ignoreCase = true) ||
                                    text.contains("crafting", ignoreCase = true) ||
                                    text.contains("formulating", ignoreCase = true) ||
                                    text.contains("acknowledge", ignoreCase = true) ||
                                    text.contains("inquire", ignoreCase = true) ||
                                    text.contains("greeting", ignoreCase = true)
                                )
                            if (text.isNotEmpty() && !isThinkingLeak && !hasOutputTranscriptionText) {
                                listener.onAssistantTextReceived(text)
                            }

                            val inlineData = part.optJSONObject("inlineData")
                            if (inlineData != null) {
                                val base64Data = inlineData.optString("data", "")
                                if (base64Data.length > 8) {
                                    val pcmBytes = Base64.decode(base64Data, Base64.DEFAULT)
                                    if (pcmBytes.size >= 16) {
                                        val validLen = pcmBytes.size and 1.inv()
                                        val aligned = if (validLen == pcmBytes.size) pcmBytes else pcmBytes.copyOf(validLen)
                                        listener.onAudioDataReceived(aligned)
                                    }
                                }
                            }
                        }
                    }
                }

                if (modelTurn != null || inputTrans != null || outputTrans != null) {
                    if (!serverContent.optBoolean("turnComplete", false)) turnDoneSent = false
                }
                val isTurnDone = serverContent.optBoolean("turnComplete", false) || serverContent.optBoolean("endOfTurn", false)
                if (isTurnDone) {
                    turnDoneFallbackJob?.cancel()
                    if (!turnDoneSent) {
                        turnDoneSent = true
                        Log.d(TAG, "Server signaled turnComplete")
                        listener.onTurnCompleted()
                    }
                } else if (serverContent.optBoolean("generationComplete", false)) {
                    turnDoneFallbackJob?.cancel()
                    turnDoneFallbackJob = coroutineScope?.launch(Dispatchers.IO) {
                        delay(2_500L)
                        if (!turnDoneSent) {
                            turnDoneSent = true
                            listener.onTurnCompleted()
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error parsing incoming server JSON: ${e.message}", e)
        }
    }

    private fun onSessionBecameLive() {
        setupWatchdogJob?.cancel()
        setupWatchdogJob = null
        reconnectAttempts.set(0)
        lastErrorWasQuota = false
        workingModelByKey[keyHash] = activeModel
        val firstReady = !isSetupComplete.getAndSet(true)
        if (firstReady) {
            Log.i(TAG, "Server acknowledged setup: setupComplete received. Session is now LIVE (model=$activeModel, profile=$activeProfile)")
            listener.onConnectionStateChanged("LIVE")
            startSessionRenewal()
            flushPendingClientContent()
        }
    }

    private fun flushPendingClientContent() {
        while (isSessionReady()) {
            val queuedText = pendingClientContentQueue.poll() ?: break
            sendClientContentNow(queuedText)
        }
    }

    private fun dispatchFunctionCallsArray(functionCalls: JSONArray?, source: String) {
        if (functionCalls == null || functionCalls.length() == 0) return
        val collected = ArrayList<com.jarvis.assistant.automation.tools.ToolBatchExecutor.BatchToolCall>(functionCalls.length())
        for (i in 0 until functionCalls.length()) {
            val call = functionCalls.optJSONObject(i) ?: continue
            val name = call.optString("name", "").trim()
            val id = call.optString("id", "")
            val args = call.optJSONObject("args") ?: JSONObject()
            if (name.isNotEmpty()) {
                Log.i(TAG, "Gemini invoked toolCall ($source): $name (id=$id)")
                collected += com.jarvis.assistant.automation.tools.ToolBatchExecutor.BatchToolCall(
                    callId = id,
                    name = name,
                    args = args
                )
            }
        }
        when {
            collected.size == 1 -> {
                val single = collected.first()
                listener.onToolCall(single.callId, single.name, single.args)
            }
            collected.size > 1 -> {
                Log.i(TAG, "Dispatching ordered multi-tool batch of ${collected.size} calls ($source)")
                listener.onToolCallBatch(collected)
            }
        }
    }

    fun sendToolResponse(callId: String, functionName: String, result: JSONObject) {
        sendToolResponses(listOf(Triple(callId, functionName, result)))
    }

    fun sendToolResponses(responses: List<Triple<String, String, JSONObject>>) {
        if (responses.isEmpty()) return
        try {
            val arr = JSONArray()
            responses.forEach { (callId, functionName, result) ->
                arr.put(JSONObject().apply {
                    put("id", callId)
                    put("name", functionName)
                    put("response", result)
                })
            }
            val msg = JSONObject().apply {
                put("tool_response", JSONObject().apply {
                    put("function_responses", arr)
                })
            }
            webSocket?.send(msg.toString())
            Log.d(TAG, "Sent tool_response for ${responses.joinToString { it.second }}")
        } catch (e: Exception) {
            Log.e(TAG, "sendToolResponses failed: ${e.message}", e)
        }
    }

    fun sendAudioChunk(pcm16k: ByteArray) {
        if (!isConnected.get() || !isSetupComplete.get() || pcm16k.isEmpty()) return

        try {
            val base64Audio = Base64.encodeToString(pcm16k, Base64.NO_WRAP)
            val json = "{\"realtimeInput\":{\"audio\":{\"mimeType\":\"audio/pcm;rate=16000\",\"data\":\"$base64Audio\"}}}"
            webSocket?.send(json)
        } catch (e: Exception) {
            Log.e(TAG, "Error sending audio chunk: ${e.message}")
        }
    }

    /** Explicitly signals end-of-speech to Gemini Live so server VAD never stalls after local pause detection. */
    fun sendAudioStreamEnd(): Boolean {
        if (!isConnected.get() || !isSetupComplete.get()) return false
        return try {
            val sent = webSocket?.send("{\"realtimeInput\":{\"audioStreamEnd\":true}}") == true
            Log.d(TAG, "Sent realtimeInput.audioStreamEnd (sent=$sent)")
            sent
        } catch (e: Exception) {
            Log.e(TAG, "Error sending audioStreamEnd: ${e.message}")
            false
        }
    }

    private var mediaChunksSent = 0
    private val lastVideoFrameSentAt = AtomicLong(0L)

    /**
     * Streams real-time screen frames to Gemini Live (BidiGenerateContent).
     */
    fun sendMediaChunk(jpegBytes: ByteArray) {
        if (!isConnected.get() || !isSetupComplete.get() || jpegBytes.isEmpty()) return
        val now = android.os.SystemClock.elapsedRealtime()
        while (true) {
            val previous = lastVideoFrameSentAt.get()
            if (now - previous < 1000L) return
            if (lastVideoFrameSentAt.compareAndSet(previous, now)) break
        }
        try {
            val base64Image = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
            val json = "{\"realtimeInput\":{\"video\":{\"mimeType\":\"image/jpeg\",\"data\":\"$base64Image\"}}}"
            val sent = webSocket?.send(json) ?: false
            mediaChunksSent++
            if (mediaChunksSent % 10 == 1) {
                Log.i(TAG, "Sent video frame #$mediaChunksSent to Gemini Live (sent=$sent, size=${jpegBytes.size / 1024} KB)")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error sending media chunk: ${e.message}")
        }
    }

    /**
     * Sends a text prompt to Gemini Live using the client_content turn protocol.
     * If the socket is still connecting/reconnecting, queues it to flush right on setupComplete.
     */
    fun sendClientContent(text: String) {
        enqueueOrSendClientContent(text)
    }

    /**
     * Sends immediately if Live setup is complete, otherwise queues until LIVE.
     * Returns true if transmitted immediately, false if queued/blank.
     */
    fun enqueueOrSendClientContent(text: String): Boolean {
        val clean = text.trim()
        if (clean.isEmpty()) return false
        if (!isSessionReady()) {
            while (pendingClientContentQueue.size >= MAX_QUEUED_TEXT_MESSAGES) {
                pendingClientContentQueue.poll()
            }
            pendingClientContentQueue.offer(clean)
            Log.d(TAG, "Queued client_content (${pendingClientContentQueue.size}) while WebSocket connects/reconfigures")
            return false
        }
        return sendClientContentNow(clean)
    }

    fun removeQueuedClientContent(text: String): Boolean {
        val clean = text.trim()
        if (clean.isEmpty()) return false
        return pendingClientContentQueue.remove(clean)
    }

    private fun sendClientContentNow(text: String): Boolean {
        return try {
            val msg = JSONObject().apply {
                put("client_content", JSONObject().apply {
                    put("turns", JSONArray().put(JSONObject().apply {
                        put("role", "user")
                        put("parts", JSONArray().put(JSONObject().apply {
                            put("text", text)
                        }))
                    }))
                    put("turn_complete", true)
                })
            }
            val sent = webSocket?.send(msg.toString()) == true
            Log.d(TAG, "Sent client_content (sent=$sent): ${text.take(120)}")
            sent
        } catch (e: Exception) {
            Log.e(TAG, "sendClientContent failed: ${e.message}", e)
            false
        }
    }

    /** Test hook: simulate server setup completion in unit tests. */
    internal fun simulateServerMessageForTest(jsonText: String) {
        isConnected.set(true)
        handleIncomingMessage(jsonText)
    }

    /** Test hook: simulate server close before setupComplete in unit tests. */
    internal fun simulatePreSetupCloseForTest(code: Int, reason: String) {
        isConnected.set(false)
        isSetupComplete.set(false)
        handlePreSetupOrPolicyFailure(code, reason)
    }

    private fun startSessionRenewal() {
        sessionRenewalJob?.cancel()
        sessionRenewalJob = coroutineScope?.launch(Dispatchers.IO) {
            delay(GeminiConstants.SESSION_RENEWAL_MS)
            if (isActive && !isManuallyStopped.get()) {
                Log.d(TAG, "9-minute session threshold reached. Seamlessly renewing session...")
                webSocket?.close(1000, "Session renewal")
            }
        }
    }

    private fun scheduleReconnect() {
        reconnectJob?.cancel()
        val attempt = reconnectAttempts.getAndIncrement()
        val expDelayMs = minOf(30_000L, 1_000L shl attempt.coerceAtMost(5))
        val delayMs = if (lastErrorWasQuota) maxOf(expDelayMs, 5_000L) else expDelayMs
        reconnectJob = coroutineScope?.launch(Dispatchers.IO) {
            Log.d(TAG, "Scheduling reconnect attempt #${attempt + 1} in ${delayMs}ms (quota=$lastErrorWasQuota)")
            delay(delayMs)
            if (!isManuallyStopped.get()) {
                Log.d(TAG, "Attempting auto-reconnect (#${attempt + 1})...")
                initiateConnection()
            }
        }
    }

    private fun stopTimers() {
        sessionRenewalJob?.cancel()
        sessionRenewalJob = null
        setupWatchdogJob?.cancel()
        setupWatchdogJob = null
        turnDoneFallbackJob?.cancel()
        turnDoneFallbackJob = null
    }

    fun disconnect() {
        isManuallyStopped.set(true)
        stopTimers()
        reconnectJob?.cancel()
        reconnectJob = null
        isConnected.set(false)
        isSetupComplete.set(false)
        pendingClientContentQueue.clear()

        try {
            webSocket?.close(1000, "Client stopped session")
        } catch (e: Exception) {
            Log.e(TAG, "Error closing webSocket: ${e.message}")
        } finally {
            webSocket = null
        }
        listener.onConnectionStateChanged("OFFLINE")
    }
}
