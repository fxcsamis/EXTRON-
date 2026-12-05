package com.jarvis.assistant.terminal

import android.content.Context
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * A small text client for the Gemini API (generateContent) used by the terminal agent for planning.
 * It uses the same API key as the voice assistant. The model is picked from the account's own model list
 * (newest plain "flash" model that supports generateContent) so no model name is hard-coded.
 */
object GeminiText {

    data class Reply(val text: String?, val error: String?)

    data class ToolCallRecord(
        val name: String,
        val args: JSONObject,
        val result: JSONObject
    )

    data class ToolChatReply(
        val text: String?,
        val error: String?,
        val toolCalls: List<ToolCallRecord> = emptyList()
    )

    internal data class HttpPostResponse(
        val code: Int,
        val body: String
    )

    private const val TAG = "GeminiText"
    private const val BASE = "https://generativelanguage.googleapis.com/v1beta"
    private const val FALLBACK_MODEL = "gemini-flash-latest"
    private val FALLBACK_MODELS = listOf("gemini-flash-latest", "gemini-2.5-flash")
    private const val PREFS = "terminal"
    private const val K_MODEL = "agent_model"
    private const val K_CACHED_AUTO_MODEL = "cached_auto_model"
    private const val K_CACHED_AUTO_KEY_HASH = "cached_auto_key_hash"
    private const val K_CACHED_AUTO_AT = "cached_auto_at"
    private const val AUTO_MODEL_TTL_MS = 24 * 3_600_000L

    @Volatile
    internal var postOverrideForTest: (suspend (url: String, apiKey: String, payload: JSONObject) -> HttpPostResponse)? = null

    private val http by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .callTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    @Volatile private var cachedModel: String? = null

    fun modelOverride(ctx: Context): String? =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(K_MODEL, null)?.takeIf { it.isNotBlank() }

    fun setModelOverride(ctx: Context, name: String?) {
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().apply {
            if (name.isNullOrBlank()) remove(K_MODEL) else putString(K_MODEL, name.trim())
        }.apply()
        cachedModel = null
    }

    private fun clearCachedAutoModel(ctx: Context) {
        cachedModel = null
        try {
            ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .remove(K_CACHED_AUTO_MODEL)
                .remove(K_CACHED_AUTO_AT)
                .apply()
        } catch (_: Exception) {}
    }

    private fun compareVersions(a: List<Int>, b: List<Int>): Int {
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x.compareTo(y)
        }
        return 0
    }

    /** Newest plain "gemini-<version>-flash"; otherwise any flash model that is not a special variant. */
    internal fun chooseModel(names: List<String>): String? {
        val plain = Regex("""^gemini-(\d+(?:\.\d+)*)-flash$""")
        val versioned = names.mapNotNull { n ->
            val m = plain.matchEntire(n) ?: return@mapNotNull null
            n to m.groupValues[1].split('.').map { it.toIntOrNull() ?: 0 }
        }
        val best = versioned.maxWithOrNull(Comparator { a, b -> compareVersions(a.second, b.second) })
        if (best != null) return best.first
        val special = listOf("lite", "image", "tts", "live", "audio", "embedding", "vision", "exp")
        return names.firstOrNull { n -> n.contains("flash") && special.none { n.contains(it) } }
    }

    private suspend fun model(ctx: Context, apiKey: String, onProgress: (String) -> Unit): String {
        modelOverride(ctx)?.let { return it }
        cachedModel?.let { return it }
        if (postOverrideForTest != null) return FALLBACK_MODELS.last()

        val keyHash = apiKey.hashCode()
        val sp = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val persisted = sp.getString(K_CACHED_AUTO_MODEL, null)?.takeIf { it.isNotBlank() }
        val persistedKey = sp.getInt(K_CACHED_AUTO_KEY_HASH, 0)
        val persistedAt = sp.getLong(K_CACHED_AUTO_AT, 0L)
        if (persisted != null && persistedKey == keyHash && (System.currentTimeMillis() - persistedAt) < AUTO_MODEL_TTL_MS) {
            cachedModel = persisted
            return persisted
        }

        onProgress("looking up the newest Gemini model for this key")
        val picked = withContext(Dispatchers.IO) {
            try {
                val req = Request.Builder().url("$BASE/models?pageSize=200").header("x-goog-api-key", apiKey).build()
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        onProgress("model list answered HTTP ${resp.code}; using $FALLBACK_MODEL")
                        return@use null
                    }
                    val arr = JSONObject(resp.body?.string().orEmpty()).optJSONArray("models") ?: JSONArray()
                    val names = ArrayList<String>()
                    for (i in 0 until arr.length()) {
                        val m = arr.optJSONObject(i) ?: continue
                        val methods = m.optJSONArray("supportedGenerationMethods") ?: continue
                        var ok = false
                        for (j in 0 until methods.length()) if (methods.optString(j) == "generateContent") ok = true
                        if (ok) names.add(m.optString("name").removePrefix("models/"))
                    }
                    chooseModel(names)
                }
            } catch (e: Exception) {
                Log.w(TAG, "model list failed: ${e.message}")
                onProgress("model list failed (${e.message?.take(80)}); using $FALLBACK_MODEL")
                null
            }
        }
        val chosen = picked ?: FALLBACK_MODEL
        cachedModel = chosen
        if (picked != null) {
            sp.edit()
                .putString(K_CACHED_AUTO_MODEL, chosen)
                .putInt(K_CACHED_AUTO_KEY_HASH, keyHash)
                .putLong(K_CACHED_AUTO_AT, System.currentTimeMillis())
                .apply()
        }
        return chosen
    }

    private suspend fun executePost(url: String, apiKey: String, payload: JSONObject, client: OkHttpClient = http): HttpPostResponse {
        postOverrideForTest?.let { return it(url, apiKey, JSONObject(payload.toString())) }
        val body = payload.toString().toRequestBody("application/json".toMediaType())
        val req = Request.Builder()
            .url(url)
            .header("x-goog-api-key", apiKey)
            .post(body)
            .build()
        client.newCall(req).execute().use { resp ->
            return HttpPostResponse(resp.code, resp.body?.string().orEmpty())
        }
    }

    private fun buildBody(
        system: String,
        turns: List<Pair<String, String>>,
        json: Boolean,
        disableThinking: Boolean = true
    ): JSONObject {
        val contents = JSONArray()
        for ((role, text) in turns) {
            contents.put(
                JSONObject()
                    .put("role", role)
                    .put("parts", JSONArray().put(JSONObject().put("text", text)))
            )
        }
        val gen = JSONObject().put("temperature", 0.45)
        if (disableThinking) {
            gen.put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
        }
        if (json) gen.put("responseMimeType", "application/json")
        return JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
            .put("contents", contents)
            .put("generationConfig", gen)
    }

    private fun buildToolsBody(
        system: String,
        contents: JSONArray,
        tools: JSONArray,
        temperature: Float,
        disableThinking: Boolean = true
    ): JSONObject {
        val gen = JSONObject().put("temperature", temperature.toDouble())
        if (disableThinking) {
            gen.put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
        }
        val root = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
            .put("contents", contents)
            .put("generationConfig", gen)
        if (tools.length() > 0) {
            root.put("tools", JSONArray().put(JSONObject().put("functionDeclarations", tools)))
            root.put(
                "toolConfig",
                JSONObject().put(
                    "functionCallingConfig",
                    JSONObject().put("mode", "AUTO")
                )
            )
        }
        return root
    }

    private fun extractCandidateParts(body: String): JSONArray? =
        JSONObject(body).optJSONArray("candidates")?.optJSONObject(0)
            ?.optJSONObject("content")?.optJSONArray("parts")

    private fun extractText(body: String): String? {
        val parts = extractCandidateParts(body) ?: return null
        val sb = StringBuilder()
        for (i in 0 until parts.length()) {
            val p = parts.optJSONObject(i) ?: continue
            if (p.optBoolean("thought", false)) continue
            val t = p.optString("text")
            if (t.isNotEmpty()) sb.append(t)
        }
        return sb.toString().takeIf { it.isNotBlank() }
    }

    private fun extractFunctionCalls(parts: JSONArray): List<Pair<String, JSONObject>> {
        val out = ArrayList<Pair<String, JSONObject>>()
        for (i in 0 until parts.length()) {
            val part = parts.optJSONObject(i) ?: continue
            val fc = part.optJSONObject("functionCall") ?: continue
            val name = fc.optString("name", "").trim()
            if (name.isEmpty()) continue
            val argsObj = when (val rawArgs = fc.opt("args")) {
                is JSONObject -> rawArgs
                is String -> runCatching { JSONObject(rawArgs) }.getOrDefault(JSONObject())
                else -> JSONObject()
            }
            out += name to argsObj
        }
        return out
    }

    /** The error text Gemini sent back (its own "message" field), cut short. */
    private fun apiMessage(body: String): String = try {
        JSONObject(body).optJSONObject("error")?.optString("message").orEmpty().ifBlank { body }.replace('\n', ' ').take(180)
    } catch (_: Exception) {
        body.replace('\n', ' ').take(180)
    }

    /**
     * [turns] are (role, text) with role "user" or "model", starting with "user".
     * [onProgress] is called with a short, real status line for everything that happens (which model, each retry, the
     * HTTP error and why), so the caller can show it instead of sitting silent while the request is retried.
     */
    suspend fun chat(
        ctx: Context, apiKey: String, system: String, turns: List<Pair<String, String>>,
        json: Boolean = true,
        onProgress: (String) -> Unit = {}
    ): Reply =
        withContext(Dispatchers.IO) {
            val models = LinkedHashSet<String>()
            models.add(model(ctx, apiKey, onProgress))
            models.addAll(FALLBACK_MODELS)
            val list = models.toList()
            var mi = 0
            var useJson = json
            var disableThinking = true
            var attempt = 0
            var lastError = "no answer"
            while (attempt < 7 && mi < list.size) {
                attempt++
                val m = list[mi]
                onProgress("asking $m (try $attempt)")
                val payload = buildBody(system, turns, useJson, disableThinking)
                try {
                    val resp = executePost("$BASE/models/$m:generateContent", apiKey, payload)
                    val text = resp.body
                    val msg = apiMessage(text)
                    when {
                        resp.code in 200..299 -> {
                            val t = try { extractText(text) } catch (_: Exception) { null }
                            if (t != null) return@withContext Reply(t, null)
                            lastError = "$m returned no text"
                            onProgress("$m returned an empty answer; retrying")
                            useJson = false
                            delay(400L)
                        }
                        resp.code == 401 || resp.code == 403 || (resp.code == 400 && msg.contains("API key", ignoreCase = true)) ->
                            return@withContext Reply(null, "The Gemini API key was rejected (HTTP ${resp.code}): $msg")
                        resp.code == 400 && disableThinking && msg.contains("thinking", ignoreCase = true) -> {
                            lastError = "HTTP 400: $msg"
                            disableThinking = false
                        }
                        resp.code == 400 && useJson -> {
                            lastError = "HTTP 400: $msg"
                            onProgress("HTTP 400 ($msg); retrying without JSON mode")
                            useJson = false
                        }
                        resp.code == 404 -> {
                            lastError = "model $m not found"
                            clearCachedAutoModel(ctx)
                            onProgress("model $m not found; trying the next one")
                            mi++
                        }
                        resp.code == 429 || resp.code >= 500 -> {
                            lastError = "HTTP ${resp.code}: $msg"
                            val wait = 2L * attempt
                            onProgress("HTTP ${resp.code} from $m ($msg); waiting ${wait}s")
                            delay(wait * 1_000L)
                            if (resp.code == 429 && attempt % 2 == 0) mi++
                        }
                        else -> return@withContext Reply(null, "Gemini error HTTP ${resp.code}: $msg")
                    }
                } catch (e: IOException) {
                    Log.w(TAG, "request failed: ${e.message}")
                    lastError = "network problem: ${e.message ?: e.javaClass.simpleName}"
                    val wait = 2L * attempt
                    onProgress("network problem (${e.message?.take(80) ?: e.javaClass.simpleName}); retrying in ${wait}s")
                    delay(wait * 1_000L)
                }
            }
            Reply(null, "The planner did not answer after $attempt tries. Last problem: $lastError")
        }

    /**
     * Multi-step tool-calling REST loop for ARKITAK across typed chat, blocker chat, Text Selection, and agents.
     * Supports arbitrary chaining of [tools] via Gemini `functionCall` + `functionResponse` rounds, preserving raw
     * model parts (including `thought` and `thoughtSignature`) across turns.
     */
    suspend fun chatWithTools(
        ctx: Context,
        apiKey: String,
        system: String,
        turns: List<Pair<String, String>>,
        tools: JSONArray,
        maxToolRounds: Int = 8,
        temperature: Float = 0.45f,
        onToolStep: (toolName: String, round: Int) -> Unit = { _, _ -> },
        toolExecutor: suspend (name: String, args: JSONObject) -> JSONObject
    ): ToolChatReply = withContext(Dispatchers.IO) {
        if (tools.length() == 0) {
            val r = chat(ctx, apiKey, system, turns, json = false)
            return@withContext ToolChatReply(r.text, r.error)
        }

        val models = LinkedHashSet<String>()
        models.add(model(ctx, apiKey) {})
        models.addAll(FALLBACK_MODELS)
        val modelList = models.toList()

        val contents = JSONArray()
        for ((role, text) in turns) {
            contents.put(
                JSONObject()
                    .put("role", role)
                    .put("parts", JSONArray().put(JSONObject().put("text", text)))
            )
        }

        val executedRecords = ArrayList<ToolCallRecord>()
        var mi = 0
        var round = 0
        var retriesThisRound = 0
        var disableThinking = true
        var lastError = "no answer"

        while (round < maxToolRounds && mi < modelList.size) {
            val activeModel = modelList[mi]
            val payload = buildToolsBody(system, contents, tools, temperature, disableThinking)
            try {
                val resp = executePost("$BASE/models/$activeModel:generateContent", apiKey, payload)
                val body = resp.body
                val msg = apiMessage(body)
                when {
                    resp.code in 200..299 -> {
                        val parts = try { extractCandidateParts(body) } catch (_: Exception) { null }
                        if (parts == null || parts.length() == 0) {
                            lastError = "$activeModel returned empty candidate"
                            retriesThisRound++
                            if (retriesThisRound >= 2) break
                            delay(500L)
                            continue
                        }
                        val calls = extractFunctionCalls(parts)
                        if (calls.isEmpty()) {
                            val finalText = extractText(body)
                            if (!finalText.isNullOrBlank()) {
                                return@withContext ToolChatReply(finalText.trim(), null, executedRecords)
                            }
                            lastError = "$activeModel returned no text"
                            retriesThisRound++
                            if (retriesThisRound >= 2) break
                            delay(500L)
                            continue
                        }

                        // Preserve exact model content parts (vital for thought + thoughtSignature on Gemini 2.5+)
                        contents.put(JSONObject().put("role", "model").put("parts", parts))

                        val responseParts = JSONArray()
                        round++
                        retriesThisRound = 0
                        for ((toolName, toolArgs) in calls) {
                            onToolStep(toolName, round)
                            val toolResult = try {
                                toolExecutor(toolName, toolArgs)
                            } catch (t: Throwable) {
                                JSONObject()
                                    .put("success", false)
                                    .put("error", t.message ?: t.javaClass.simpleName)
                            }
                            executedRecords += ToolCallRecord(toolName, toolArgs, toolResult)
                            responseParts.put(
                                JSONObject().put(
                                    "functionResponse",
                                    JSONObject()
                                        .put("name", toolName)
                                        .put("response", toolResult)
                                )
                            )
                        }
                        contents.put(JSONObject().put("role", "user").put("parts", responseParts))
                    }
                    resp.code == 401 || resp.code == 403 || (resp.code == 400 && msg.contains("API key", ignoreCase = true)) ->
                        return@withContext ToolChatReply(null, "The Gemini API key was rejected (HTTP ${resp.code}): $msg", executedRecords)
                    resp.code == 400 && disableThinking && msg.contains("thinking", ignoreCase = true) -> {
                        lastError = "HTTP 400: $msg"
                        disableThinking = false
                    }
                    resp.code == 400 && (msg.contains("tools", ignoreCase = true) || msg.contains("function", ignoreCase = true)) -> {
                        Log.w(TAG, "Endpoint rejected tools declaration ($msg); falling back to plain chat")
                        val fallback = chat(ctx, apiKey, system, turns, json = false)
                        return@withContext ToolChatReply(fallback.text, fallback.error, executedRecords)
                    }
                    resp.code == 404 -> {
                        lastError = "model $activeModel not found"
                        clearCachedAutoModel(ctx)
                        mi++
                        retriesThisRound = 0
                    }
                    resp.code == 429 || resp.code >= 500 -> {
                        lastError = "HTTP ${resp.code}: $msg"
                        retriesThisRound++
                        if (retriesThisRound >= 3) {
                            mi++
                            retriesThisRound = 0
                        } else {
                            delay(1_500L * retriesThisRound)
                        }
                    }
                    else -> return@withContext ToolChatReply(null, "Gemini error HTTP ${resp.code}: $msg", executedRecords)
                }
            } catch (e: IOException) {
                lastError = "network problem: ${e.message ?: e.javaClass.simpleName}"
                retriesThisRound++
                if (retriesThisRound >= 3) break
                delay(1_500L * retriesThisRound)
            }
        }

        // If tool rounds exhausted after executing real tools, request one final summary without tools
        if (executedRecords.isNotEmpty()) {
            val summaryPrompt = contents.apply {
                put(
                    JSONObject()
                        .put("role", "user")
                        .put("parts", JSONArray().put(JSONObject().put("text", "Summarize cleanly what you just verified and accomplished from those tool outputs in the user's language.")))
                )
            }
            val activeModel = modelList.getOrElse(mi.coerceAtMost(modelList.lastIndex)) { FALLBACK_MODEL }
            val finalResp = runCatching {
                executePost(
                    "$BASE/models/$activeModel:generateContent",
                    apiKey,
                    buildToolsBody(system, summaryPrompt, JSONArray(), temperature, disableThinking)
                )
            }.getOrNull()
            val finalText = finalResp?.takeIf { it.code in 200..299 }?.let { runCatching { extractText(it.body) }.getOrNull() }
            if (!finalText.isNullOrBlank()) {
                return@withContext ToolChatReply(finalText.trim(), null, executedRecords)
            }
        }

        ToolChatReply(null, "Could not complete request cleanly ($lastError).", executedRecords)
    }

    /**
     * Sends one screenshot ([jpeg]) and a [question] to Gemini and returns what it sees. Used by the look_at_screen
     * tool for screens the accessibility tree cannot describe (games, video, images, apps that hide their text).
     */
    suspend fun describeImage(
        ctx: Context, apiKey: String, jpeg: ByteArray, question: String,
        onProgress: (String) -> Unit = {}, systemOverride: String? = null
    ): Reply = withContext(Dispatchers.IO) {
        val system = systemOverride ?: "You are the eyes of a phone assistant. You get one screenshot of the phone screen and a question. " +
            "Answer in the language of the question. Say only what is really visible; if something is unclear or cut off, say so. " +
            "When asked what can be tapped, list the visible buttons and labels with a rough position (top/middle/bottom, left/centre/right). " +
            "Never invent text, names or numbers that are not on the screen."
        val image = JSONObject().put(
            "inlineData",
            JSONObject().put("mimeType", "image/jpeg").put("data", Base64.encodeToString(jpeg, Base64.NO_WRAP))
        )
        val payload = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
            .put(
                "contents",
                JSONArray().put(
                    JSONObject().put("role", "user")
                        .put("parts", JSONArray().put(image).put(JSONObject().put("text", question)))
                )
            )
            .put("generationConfig", JSONObject().put("temperature", 0.2))
        // for pictures the fast, stable models go first (the newest preview model can take a minute to answer)
        val models = LinkedHashSet<String>()
        models.addAll(FALLBACK_MODELS)
        models.add(model(ctx, apiKey, onProgress))
        val quick = http.newBuilder().callTimeout(30, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
        var lastError = "no answer"
        for ((n, m) in models.toList().withIndex()) {
            if (n >= 3) break
            onProgress("looking at the picture with $m")
            try {
                val resp = executePost("$BASE/models/$m:generateContent", apiKey, payload, quick)
                val text = resp.body
                if (resp.code in 200..299) {
                    val t = try { extractText(text) } catch (_: Exception) { null }
                    if (!t.isNullOrBlank()) return@withContext Reply(t.trim(), null)
                    lastError = "$m returned no text"
                } else if (resp.code == 401 || resp.code == 403) {
                    return@withContext Reply(null, "The Gemini API key was rejected (HTTP ${resp.code}): ${apiMessage(text)}")
                } else {
                    lastError = "HTTP ${resp.code}: ${apiMessage(text)}"
                }
            } catch (e: IOException) {
                lastError = "network problem: ${e.message ?: e.javaClass.simpleName}"
            }
            delay(800L)
        }
        Reply(null, "Could not look at the screen. $lastError")
    }

    /**
     * Converts raw 16kHz 16-bit mono PCM audio into a valid RIFF/WAV byte array for Gemini `audio/wav` inlineData.
     */
    internal fun pcm16kToWavBytes(pcm16k: ByteArray, sampleRate: Int = 16000): ByteArray {
        val dataSize = pcm16k.size
        val out = ByteArray(44 + dataSize)
        val byteRate = sampleRate * 2
        val totalDataLen = 36 + dataSize
        out[0] = 'R'.code.toByte(); out[1] = 'I'.code.toByte(); out[2] = 'F'.code.toByte(); out[3] = 'F'.code.toByte()
        out[4] = (totalDataLen and 0xff).toByte(); out[5] = ((totalDataLen shr 8) and 0xff).toByte()
        out[6] = ((totalDataLen shr 16) and 0xff).toByte(); out[7] = ((totalDataLen shr 24) and 0xff).toByte()
        out[8] = 'W'.code.toByte(); out[9] = 'A'.code.toByte(); out[10] = 'V'.code.toByte(); out[11] = 'E'.code.toByte()
        out[12] = 'f'.code.toByte(); out[13] = 'm'.code.toByte(); out[14] = 't'.code.toByte(); out[15] = ' '.code.toByte()
        out[16] = 16; out[17] = 0; out[18] = 0; out[19] = 0
        out[20] = 1; out[21] = 0
        out[22] = 1; out[23] = 0
        out[24] = (sampleRate and 0xff).toByte(); out[25] = ((sampleRate shr 8) and 0xff).toByte()
        out[26] = ((sampleRate shr 16) and 0xff).toByte(); out[27] = ((sampleRate shr 24) and 0xff).toByte()
        out[28] = (byteRate and 0xff).toByte(); out[29] = ((byteRate shr 8) and 0xff).toByte()
        out[30] = ((byteRate shr 16) and 0xff).toByte(); out[31] = ((byteRate shr 24) and 0xff).toByte()
        out[32] = 2; out[33] = 0
        out[34] = 16; out[35] = 0
        out[36] = 'd'.code.toByte(); out[37] = 'a'.code.toByte(); out[38] = 't'.code.toByte(); out[39] = 'a'.code.toByte()
        out[40] = (dataSize and 0xff).toByte(); out[41] = ((dataSize shr 8) and 0xff).toByte()
        out[42] = ((dataSize shr 16) and 0xff).toByte(); out[43] = ((dataSize shr 24) and 0xff).toByte()
        System.arraycopy(pcm16k, 0, out, 44, dataSize)
        return out
    }

    /**
     * Multimodal audio REST fallback for spoken turns that did not receive a Gemini Live answer.
     * Supports tool calling identically to typed chat.
     */
    suspend fun answerAudioUtterance(
        ctx: Context,
        apiKey: String,
        system: String,
        history: List<Pair<String, String>>,
        pcm16k: ByteArray,
        transcriptHint: String = "",
        tools: JSONArray,
        maxToolRounds: Int = 6,
        temperature: Float = 0.45f,
        toolExecutor: suspend (name: String, args: JSONObject) -> JSONObject
    ): ToolChatReply = withContext(Dispatchers.IO) {
        if (transcriptHint.isNotBlank() || pcm16k.size < 3200) {
            val cleanPrompt = transcriptHint.ifBlank { "Hello" }
            return@withContext chatWithTools(
                ctx = ctx,
                apiKey = apiKey,
                system = system,
                turns = history + ("user" to cleanPrompt),
                tools = tools,
                maxToolRounds = maxToolRounds,
                temperature = temperature,
                toolExecutor = toolExecutor
            )
        }

        val wavBytes = pcm16kToWavBytes(pcm16k)
        val audioPart = JSONObject().put(
            "inlineData",
            JSONObject()
                .put("mimeType", "audio/wav")
                .put("data", Base64.encodeToString(wavBytes, Base64.NO_WRAP))
        )
        val contents = JSONArray()
        for ((role, text) in history) {
            contents.put(
                JSONObject()
                    .put("role", role)
                    .put("parts", JSONArray().put(JSONObject().put("text", text)))
            )
        }
        contents.put(
            JSONObject()
                .put("role", "user")
                .put(
                    "parts",
                    JSONArray()
                        .put(audioPart)
                        .put(
                            JSONObject().put(
                                "text",
                                "Listen to this spoken user voice message and respond directly in the same language (or call any required tools first). If the audio is completely unintelligible silence/noise, say briefly that you could not hear clearly."
                            )
                        )
                )
        )

        val models = LinkedHashSet<String>()
        models.add(model(ctx, apiKey) {})
        models.addAll(FALLBACK_MODELS)
        val modelList = models.toList()

        val executedRecords = ArrayList<ToolCallRecord>()
        var mi = 0
        var round = 0
        var retriesThisRound = 0
        var disableThinking = true
        var lastError = "no answer"

        while (round < maxToolRounds && mi < modelList.size) {
            val activeModel = modelList[mi]
            val payload = buildToolsBody(system, contents, tools, temperature, disableThinking)
            try {
                val resp = executePost("$BASE/models/$activeModel:generateContent", apiKey, payload)
                val body = resp.body
                val msg = apiMessage(body)
                when {
                    resp.code in 200..299 -> {
                        val parts = try { extractCandidateParts(body) } catch (_: Exception) { null }
                        if (parts == null || parts.length() == 0) {
                            lastError = "$activeModel returned empty candidate"
                            retriesThisRound++
                            if (retriesThisRound >= 2) break
                            delay(400L)
                            continue
                        }
                        val calls = extractFunctionCalls(parts)
                        if (calls.isEmpty()) {
                            val finalText = extractText(body)
                            if (!finalText.isNullOrBlank()) {
                                return@withContext ToolChatReply(finalText.trim(), null, executedRecords)
                            }
                            lastError = "$activeModel returned no text"
                            retriesThisRound++
                            if (retriesThisRound >= 2) break
                            delay(400L)
                            continue
                        }
                        contents.put(JSONObject().put("role", "model").put("parts", parts))
                        val responseParts = JSONArray()
                        round++
                        retriesThisRound = 0
                        for ((toolName, toolArgs) in calls) {
                            val toolResult = try {
                                toolExecutor(toolName, toolArgs)
                            } catch (t: Throwable) {
                                JSONObject().put("success", false).put("error", t.message ?: t.javaClass.simpleName)
                            }
                            executedRecords += ToolCallRecord(toolName, toolArgs, toolResult)
                            responseParts.put(
                                JSONObject().put(
                                    "functionResponse",
                                    JSONObject().put("name", toolName).put("response", toolResult)
                                )
                            )
                        }
                        contents.put(JSONObject().put("role", "user").put("parts", responseParts))
                    }
                    resp.code == 401 || resp.code == 403 || (resp.code == 400 && msg.contains("API key", ignoreCase = true)) ->
                        return@withContext ToolChatReply(null, "The Gemini API key was rejected (HTTP ${resp.code}): $msg", executedRecords)
                    resp.code == 400 && disableThinking && msg.contains("thinking", ignoreCase = true) -> {
                        disableThinking = false
                    }
                    resp.code == 404 -> {
                        lastError = "model $activeModel not found"
                        clearCachedAutoModel(ctx)
                        mi++
                        retriesThisRound = 0
                    }
                    resp.code == 429 || resp.code >= 500 -> {
                        lastError = "HTTP ${resp.code}: $msg"
                        retriesThisRound++
                        if (retriesThisRound >= 2) {
                            mi++
                            retriesThisRound = 0
                        } else delay(1_000L * retriesThisRound)
                    }
                    else -> {
                        lastError = "HTTP ${resp.code}: $msg"
                        mi++
                        retriesThisRound = 0
                    }
                }
            } catch (e: IOException) {
                lastError = "network problem: ${e.message ?: e.javaClass.simpleName}"
                retriesThisRound++
                if (retriesThisRound >= 2) break
                delay(1_000L)
            }
        }
        ToolChatReply(null, "Could not answer voice message ($lastError).", executedRecords)
    }
}
