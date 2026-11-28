package com.jarvis.assistant.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.snackbar.Snackbar
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.automation.tools.ArkitakToolCatalog
import com.jarvis.assistant.data.model.GeminiConstants
import com.jarvis.assistant.databinding.ActivityApiConnectionBinding
import com.jarvis.assistant.network.GeminiLiveWebSocket
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class ApiConnectionActivity : AppCompatActivity() {

    private lateinit var binding: ActivityApiConnectionBinding
    private val preferences by lazy { JarvisApp.instance.preferences }
    private val testHttpClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .build()

    private data class ProbeResult(
        val restOk: Boolean,
        val restCode: Int,
        val restMs: Long,
        val wsOk: Boolean,
        val wsMs: Long,
        val testedModel: String,
        val bidiModelsCount: Int,
        val errorDetail: String? = null
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        com.jarvis.assistant.util.ThemeManager.applyTheme(this)
        super.onCreate(savedInstanceState)
        binding = ActivityApiConnectionBinding.inflate(layoutInflater)
        setContentView(binding.root)
        com.jarvis.assistant.util.ThemeManager.applyDynamicBackground(binding.root)

        setupUI()
        loadCurrentPreferences()
        setupListeners()
    }

    private fun setupUI() {
        binding.btnBack.setOnClickListener {
            finish()
        }
    }

    private fun loadCurrentPreferences() {
        binding.etApiKey.setText(preferences.apiKey)
        binding.etCustomEndpoint.setText(preferences.customEndpoint)

        if (!preferences.canStoreApiKeySecurely) {
            binding.tvLiveStatus.text = "SECURE STORAGE UNAVAILABLE • API KEY DISABLED"
            binding.viewStatusDot.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#EF4444"))
        }

        when (GeminiConstants.normalizeModelName(preferences.aiModel)) {
            GeminiConstants.MODEL_2_5_FLASH_NATIVE_AUDIO_LATEST -> binding.rbModelFlash20.isChecked = true
            GeminiConstants.MODEL_3_1_FLASH -> binding.rbModelFlash15.isChecked = true
            else -> binding.rbModelFlashThinking.isChecked = true
        }

        if (!preferences.canStoreApiKeySecurely) {
            // Keep the secure-storage warning set above.
        } else if (preferences.apiKey.isNotBlank()) {
            binding.tvLiveStatus.text = "KEY CONFIGURED • READY"
            binding.viewStatusDot.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#22C55E"))
        } else {
            binding.tvLiveStatus.text = "NO API KEY • ENTER KEY BELOW"
            binding.viewStatusDot.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#EAB308"))
        }

        if (preferences.customEndpoint.isNotBlank()) {
            binding.tvEndpointSummary.text = "Active Endpoint: ${preferences.customEndpoint}"
        }
    }

    private fun setupListeners() {
        binding.btnPasteKey.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val item = clipboard.primaryClip?.getItemAt(0)
            val pasted = item?.text?.toString()?.trim() ?: ""
            if (pasted.isNotBlank()) {
                binding.etApiKey.setText(pasted)
                com.jarvis.assistant.ui.popup.HudPopup.toast(this, "API Key pasted from clipboard")
            } else {
                com.jarvis.assistant.ui.popup.HudPopup.toast(this, "Clipboard is empty")
            }
        }

        binding.btnClearKey.setOnClickListener {
            binding.etApiKey.setText("")
        }

        binding.btnTestConnection.setOnClickListener {
            val enteredKey = binding.etApiKey.text?.toString()?.trim() ?: ""
            if (enteredKey.isBlank()) {
                Snackbar.make(binding.root, "Please enter an API key first", Snackbar.LENGTH_LONG).show()
                return@setOnClickListener
            }
            testConnection(enteredKey)
        }

        binding.btnSaveConnection.setOnClickListener {
            saveAndApply()
        }
    }

    private fun selectedModelFromUi(): String = when (binding.rgModelGroup.checkedRadioButtonId) {
        binding.rbModelFlash20.id -> GeminiConstants.MODEL_2_5_FLASH_NATIVE_AUDIO_LATEST
        binding.rbModelFlash15.id -> GeminiConstants.MODEL_3_1_FLASH
        else -> GeminiConstants.MODEL_2_5_FLASH_NATIVE_AUDIO
    }

    private fun testConnection(apiKey: String) {
        val customEp = binding.etCustomEndpoint.text?.toString()?.trim().orEmpty()
        val uiModel = selectedModelFromUi()
        binding.btnTestConnection.isEnabled = false
        binding.tvPingResult.text = "Testing REST & Live WS..."
        binding.viewStatusDot.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#3B82F6"))

        lifecycleScope.launch {
            val probe = withContext(Dispatchers.IO) {
                runFullProbe(apiKey, uiModel, customEp)
            }

            binding.btnTestConnection.isEnabled = true
            when {
                probe.restOk && probe.wsOk -> {
                    val shortModel = probe.testedModel.removePrefix("models/")
                    binding.tvPingResult.text = "REST: ${probe.restMs}ms • WS: ${probe.wsMs}ms"
                    binding.tvLiveStatus.text = "CONNECTED • LIVE WS + REST OK ($shortModel)"
                    binding.viewStatusDot.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#22C55E"))
                    Snackbar.make(
                        binding.root,
                        "Full Live WebSocket & REST verified! Model: $shortModel (${probe.wsMs}ms)",
                        Snackbar.LENGTH_LONG
                    ).show()
                }
                probe.restOk && !probe.wsOk -> {
                    val shortModel = probe.testedModel.removePrefix("models/")
                    binding.tvPingResult.text = "REST: ${probe.restMs}ms • WS FAILED"
                    binding.tvLiveStatus.text = "REST OK • LIVE WS FAILED ($shortModel)"
                    binding.viewStatusDot.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#F59E0B"))
                    Snackbar.make(
                        binding.root,
                        "Key valid for REST, but Live WebSocket handshake failed: ${probe.errorDetail ?: "rejected"}",
                        Snackbar.LENGTH_LONG
                    ).show()
                }
                else -> {
                    binding.tvPingResult.text = if (probe.restCode == -1) "Network Timeout" else "HTTP ${probe.restCode} Error"
                    binding.tvLiveStatus.text = "FAILED • INVALID KEY OR NETWORK"
                    binding.viewStatusDot.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#EF4444"))
                    Snackbar.make(
                        binding.root,
                        "Connection failed: ${probe.errorDetail ?: "Please verify API key."}",
                        Snackbar.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private suspend fun runFullProbe(apiKey: String, uiModel: String, customEp: String): ProbeResult {
        val restStart = System.currentTimeMillis()
        var restOk = false
        var restCode = -1
        var restMs = -1L
        var restErr: String? = null
        var bidiModels = emptyList<String>()

        try {
            val url = "https://generativelanguage.googleapis.com/v1beta/models?pageSize=200"
            val request = Request.Builder().url(url).header("x-goog-api-key", apiKey).build()
            testHttpClient.newCall(request).execute().use { response ->
                restMs = System.currentTimeMillis() - restStart
                restCode = response.code
                val body = response.body?.string().orEmpty()
                if (response.isSuccessful) {
                    restOk = true
                    bidiModels = GeminiLiveWebSocket.parseBidiModelsFromListJson(body)
                } else {
                    restErr = try {
                        JSONObject(body).optJSONObject("error")?.optString("message").orEmpty().ifBlank { "HTTP $restCode" }
                    } catch (_: Exception) {
                        "HTTP $restCode"
                    }
                }
            }
        } catch (e: Exception) {
            restErr = e.message ?: "Network error"
        }

        if (!restOk && customEp.isBlank()) {
            return ProbeResult(false, restCode, restMs, false, -1L, uiModel, 0, restErr)
        }

        val candidates = LinkedHashSet<String>().apply {
            if (uiModel in bidiModels || bidiModels.isEmpty()) add(uiModel)
            addAll(bidiModels)
            addAll(GeminiConstants.LIVE_FALLBACK_MODELS)
        }.toList().take(3)

        val tools = ArkitakToolCatalog.allFunctionDeclarationsArray()
        var lastWsError: String? = null
        for (candidate in candidates) {
            val (ok, wsMs, err) = probeBidiSetup(apiKey, candidate, customEp, tools)
            if (ok) {
                return ProbeResult(true, restCode.coerceAtLeast(200), restMs.coerceAtLeast(0L), true, wsMs, candidate, bidiModels.size)
            }
            lastWsError = err
        }

        return ProbeResult(
            restOk = restOk,
            restCode = restCode,
            restMs = restMs,
            wsOk = false,
            wsMs = -1L,
            testedModel = candidates.firstOrNull() ?: uiModel,
            bidiModelsCount = bidiModels.size,
            errorDetail = lastWsError ?: restErr
        )
    }

    private suspend fun probeBidiSetup(
        apiKey: String,
        modelName: String,
        customEp: String,
        tools: org.json.JSONArray
    ): Triple<Boolean, Long, String?> {
        val started = System.currentTimeMillis()
        val deferred = CompletableDeferred<Triple<Boolean, Long, String?>>()
        val wsUrl = GeminiLiveWebSocket.buildWebSocketUrl(apiKey, customEp)
        val req = Request.Builder().url(wsUrl).build()
        val ws = testHttpClient.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val payload = GeminiLiveWebSocket.buildSetupPayloadJson(
                    modelName = modelName,
                    voiceName = preferences.voice,
                    systemPrompt = "Connection verification handshake.",
                    resumeHandle = null,
                    profile = GeminiLiveWebSocket.SetupProfile.FULL,
                    toolsArray = tools
                ).toString()
                webSocket.send(payload)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val json = try { JSONObject(text) } catch (_: Exception) { null }
                if (json?.has("setupComplete") == true) {
                    deferred.complete(Triple(true, System.currentTimeMillis() - started, null))
                    webSocket.close(1000, "Probe done")
                } else if (json?.has("error") == true) {
                    val msg = json.optJSONObject("error")?.optString("message").orEmpty().ifBlank { text.take(120) }
                    deferred.complete(Triple(false, -1L, msg))
                    webSocket.close(1000, "Probe error")
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                onMessage(webSocket, bytes.utf8())
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!deferred.isCompleted) {
                    deferred.complete(Triple(false, -1L, "Closed $code: $reason"))
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!deferred.isCompleted) {
                    val code = response?.code
                    val detail = t.message ?: if (code != null) "HTTP $code" else "WebSocket failure"
                    deferred.complete(Triple(false, -1L, detail))
                }
            }
        })

        val res = withTimeoutOrNull(7_000L) { deferred.await() }
            ?: Triple(false, -1L, "BidiSetup timed out after 7s")
        try { ws.close(1000, null) } catch (_: Exception) {}
        return res
    }

    private fun saveAndApply() {
        val key = binding.etApiKey.text?.toString()?.trim() ?: ""
        val customEp = binding.etCustomEndpoint.text?.toString()?.trim() ?: ""
        val selectedModel = selectedModelFromUi()

        try {
            preferences.apiKey = key
        } catch (e: IllegalStateException) {
            Snackbar.make(binding.root, e.message ?: "Secure key storage is unavailable.", Snackbar.LENGTH_LONG).show()
            return
        }
        preferences.aiModel = selectedModel
        preferences.customEndpoint = customEp
        com.jarvis.assistant.background.JarvisConversationService.clearLiveError()
        com.jarvis.assistant.background.JarvisConversationService.restartSession()

        com.jarvis.assistant.ui.popup.HudPopup.toast(this, "API & Connection settings saved!")
        finish()
    }
}
