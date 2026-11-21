package com.jarvis.assistant.chat

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * The SECOND brain of ARKITAK: a plain text model that only TALKS in the background (WhatsApp, Messenger, Instagram,
 * Telegram, SMS, phone calls). The main brain (Gemini Live) stays free for phone tasks.
 *
 * KEY-ONLY SETUP: the owner pastes just an API key. The provider, base URL and model are chosen automatically:
 *   AIza...   -> Gemini            gsk_...  -> Groq          sk-or-... -> OpenRouter
 *   xai-...   -> xAI               csk-...  -> Cerebras      sk-proj-... -> OpenAI      sk-<32 hex> -> DeepSeek
 * Model / base URL are optional "advanced" overrides. Chat LLM MUST have its own key and NEVER falls back to Main LLM.
 */
object ChatLlm {

    enum class Provider { GEMINI, OPENAI }

    data class Config(val provider: Provider, val apiKey: String, val model: String, val baseUrl: String, val separate: Boolean)
    data class Reply(val text: String?, val error: String?)
    data class TelegramChatOutcome(val text: String?, val delegatedTask: String?, val error: String?)

    const val TOOL_DELEGATE_TO_ARKITAK = "delegate_to_arkitak"
    const val UNCONFIGURED_MESSAGE =
        "Chat LLM is not configured. Please set up your Chat LLM first. I cannot handle Chat LLM responsibilities using my Main LLM."
    private const val TAG = "ChatLlm"
    private const val FILE = "arkitak_chat_llm"
    private const val K_PROVIDER = "provider"      // "auto" (default) | "gemini" | "openai"
    private const val K_KEY = "api_key"
    private const val K_MODEL = "model"
    private const val K_BASE = "base_url"
    private const val K_LAST_OK = "last_ok"
    private const val K_LAST_MODEL = "last_good_model"
    private const val GEMINI_BASE = "https://generativelanguage.googleapis.com/v1beta"
    private val GEMINI_MODELS = listOf("gemini-2.5-flash-lite", "gemini-2.5-flash", "gemini-flash-lite-latest", "gemini-flash-latest", "gemini-2.0-flash")

    private class Preset(val name: String, val baseUrl: String, val models: List<String>)
    private val GROQ = Preset("Groq", "https://api.groq.com/openai/v1", listOf("llama-3.3-70b-versatile", "llama-3.1-8b-instant"))
    private val OPENROUTER = Preset("OpenRouter", "https://openrouter.ai/api/v1", listOf("openrouter/auto"))
    private val DEEPSEEK = Preset("DeepSeek", "https://api.deepseek.com/v1", listOf("deepseek-chat"))
    private val OPENAI = Preset("OpenAI", "https://api.openai.com/v1", listOf("gpt-4o-mini", "gpt-4.1-mini"))
    private val XAI = Preset("xAI", "https://api.x.ai/v1", listOf("grok-3-mini", "grok-2-latest"))
    private val CEREBRAS = Preset("Cerebras", "https://api.cerebras.ai/v1", listOf("llama-3.3-70b", "llama3.1-8b"))

    /** One way of reaching a model: a provider + key + the list of models to try in order. */
    private class Plan(val kind: Provider, val label: String, val key: String, val baseUrl: String, val models: List<String>, val own: Boolean)

    private enum class Kind { OK, AUTH, QUOTA, OTHER }
    private class Outcome(val reply: Reply, val kind: Kind)

    // models that returned "quota 0" / not found, remembered for a while: "<last 6 of key>|<model>" -> until (ms)
    private val coolUntil = ConcurrentHashMap<String, Long>()
    private val lastGood = ConcurrentHashMap<String, String>()

    @Volatile private var cachedPrefs: SharedPreferences? = null

    private fun prefs(ctx: Context): SharedPreferences = cachedPrefs ?: synchronized(this) {
        cachedPrefs ?: build(ctx).also { cachedPrefs = it }
    }

    private fun build(ctx: Context): SharedPreferences {
        val app = ctx.applicationContext
        return try {
            val key = MasterKey.Builder(app).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
            EncryptedSharedPreferences.create(
                app, FILE, key,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (e: Exception) {
            app.getSharedPreferences(FILE + "_fallback", Context.MODE_PRIVATE)
        }
    }

    private val http by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(25, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    // ------------------------------------------------------------------ auto detection

    private fun isHex32(s: String) = s.length == 32 && s.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

    /** Which provider(s) a key belongs to, most likely first. Empty = not recognised. */
    private fun detect(key: String): List<Any> {
        val k = key.trim()
        return when {
            k.startsWith("AIza") -> listOf(Provider.GEMINI)
            k.startsWith("gsk_") -> listOf(GROQ)
            k.startsWith("sk-or-") -> listOf(OPENROUTER)
            k.startsWith("xai-") -> listOf(XAI)
            k.startsWith("csk-") -> listOf(CEREBRAS)
            k.startsWith("sk-proj-") || k.startsWith("sk-svcacct-") -> listOf(OPENAI)
            k.startsWith("sk-") && isHex32(k.removePrefix("sk-")) -> listOf(DEEPSEEK, OPENAI)
            k.startsWith("sk-") -> listOf(OPENAI, DEEPSEEK)
            else -> emptyList()
        }
    }

    private fun geminiModels(userModel: String): List<String> {
        val l = LinkedHashSet<String>()
        if (userModel.isNotBlank()) l.add(userModel)
        l.addAll(GEMINI_MODELS)
        return l.toList()
    }

    private fun plans(ctx: Context): List<Plan> {
        val p = prefs(ctx)
        val mode = p.getString(K_PROVIDER, "auto").orEmpty()
        val own = p.getString(K_KEY, "").orEmpty().trim()
        if (own.isEmpty()) return emptyList()
        val model = p.getString(K_MODEL, "").orEmpty().trim()
        val base = p.getString(K_BASE, "").orEmpty().trim().trimEnd('/')
        val out = ArrayList<Plan>()
        fun gemini(key: String) = Plan(Provider.GEMINI, "Gemini", key, GEMINI_BASE, geminiModels(model), true)
        fun openAi(pr: Preset?, key: String): Plan {
            val b = base.ifEmpty { pr?.baseUrl.orEmpty() }
            val models = LinkedHashSet<String>()
            if (model.isNotBlank()) models.add(model)
            if (pr != null && base.isEmpty()) models.addAll(pr.models)
            return Plan(Provider.OPENAI, pr?.name ?: "OpenAI-compatible", key, b, models.toList(), true)
        }
        when (mode) {
            "gemini" -> out.add(gemini(own))
            "openai" -> {
                val pr = detect(own).filterIsInstance<Preset>().firstOrNull()
                out.add(openAi(pr, own))
            }
            else -> { // auto
                val d = detect(own)
                if (d.isEmpty()) {
                    if (base.isNotEmpty()) out.add(openAi(null, own)) else out.add(gemini(own))
                } else {
                    for (x in d) {
                        if (x == Provider.GEMINI) out.add(gemini(own)) else if (x is Preset) out.add(openAi(x, own))
                    }
                }
            }
        }
        return out
    }

    // ------------------------------------------------------------------ settings

    fun isConfigured(ctx: Context): Boolean = savedKey(ctx).isNotBlank() && plans(ctx).any { it.key.isNotBlank() }

    fun config(ctx: Context): Config {
        val pl = plans(ctx).firstOrNull() ?: return Config(Provider.GEMINI, "", "", "", false)
        return Config(pl.kind, pl.key, pl.models.firstOrNull().orEmpty(), if (pl.kind == Provider.OPENAI) pl.baseUrl else "", pl.own)
    }

    /** Old entry point kept for compatibility: provider is saved as an explicit choice. */
    fun save(ctx: Context, provider: Provider, apiKey: String, model: String, baseUrl: String) =
        saveMode(ctx, if (provider == Provider.OPENAI) "openai" else "gemini", apiKey, model, baseUrl)

    /** [mode] = "auto" (recommended: only the key is needed), "gemini" or "openai". */
    fun saveMode(ctx: Context, mode: String, apiKey: String, model: String, baseUrl: String) {
        val m = if (mode == "gemini" || mode == "openai") mode else "auto"
        prefs(ctx).edit()
            .putString(K_PROVIDER, m)
            .putString(K_KEY, apiKey.trim())
            .putString(K_MODEL, model.trim())
            .putString(K_BASE, baseUrl.trim())
            .remove(K_LAST_OK)
            .apply()
        coolUntil.clear(); lastGood.clear()
    }

    fun savedKey(ctx: Context): String = prefs(ctx).getString(K_KEY, "").orEmpty()
    fun savedModel(ctx: Context): String = prefs(ctx).getString(K_MODEL, "").orEmpty()
    fun savedBaseUrl(ctx: Context): String = prefs(ctx).getString(K_BASE, "").orEmpty()
    fun savedMode(ctx: Context): String = prefs(ctx).getString(K_PROVIDER, "auto").orEmpty().ifBlank { "auto" }

    /** What a typed key will be treated as (for the settings screen). The key itself is never shown. */
    fun previewKey(key: String): String {
        val k = key.trim()
        if (k.isEmpty()) return "No API key set. Chat LLM requires its own dedicated API key (no Main LLM fallback)."
        val d = detect(k)
        if (d.isEmpty()) return "Key type not recognised: open Advanced and add the base URL and model (or it is tried as Gemini)."
        val first = d.first()
        return if (first == Provider.GEMINI) "Detected: Google Gemini. Models are picked automatically."
        else { val pr = first as Preset; "Detected: ${pr.name}. Base URL and model are set automatically (${pr.models.first()})." }
    }

    fun describe(ctx: Context): String {
        val pl = plans(ctx).firstOrNull()
        if (pl == null || pl.key.isBlank()) return UNCONFIGURED_MESSAGE
        val where = if (pl.kind == Provider.OPENAI) "${pl.label} (${pl.baseUrl.ifBlank { "no base URL!" }})" else "Gemini"
        val last = prefs(ctx).getString(K_LAST_OK, "").orEmpty()
        return "Chat LLM (LLM #2): $where, model ${pl.models.firstOrNull() ?: "(auto)"}, using its own dedicated key." + if (last.isNotEmpty()) " Last worked: $last." else ""
    }

    // ------------------------------------------------------------------ chat

    /** [turns] are (role, text) with role "user" or "model". Never throws; failures come back in [Reply.error]. */
    suspend fun chat(ctx: Context, system: String, turns: List<Pair<String, String>>, json: Boolean = false): Reply =
        withContext(Dispatchers.IO) {
            val list = plans(ctx)
            if (list.isEmpty() || list.all { it.key.isBlank() }) return@withContext Reply(null, UNCONFIGURED_MESSAGE)
            try {
                runPlans(ctx, list) { pl ->
                    when (pl.kind) {
                        Provider.GEMINI -> gemini(pl, system, turns, json, null)
                        Provider.OPENAI -> openAi(pl, system, turns, json)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "chat failed: ${e.message}")
                Reply(null, "Chat LLM error: ${e.message?.take(120) ?: e.javaClass.simpleName}")
            }
        }

    /**
     * Telegram Chat LLM entry point with native `delegate_to_arkitak(task_description)` tool support.
     * Normal conversation stays here in [ChatLlm]; device/screen tasks return [TelegramChatOutcome.delegatedTask].
     */
    suspend fun chatForTelegram(ctx: Context, system: String, turns: List<Pair<String, String>>): TelegramChatOutcome =
        withContext(Dispatchers.IO) {
            val list = plans(ctx)
            if (list.isEmpty() || list.all { it.key.isBlank() }) {
                return@withContext TelegramChatOutcome(null, null, UNCONFIGURED_MESSAGE)
            }
            try {
                var firstFail: TelegramChatOutcome? = null
                for (pl in list) {
                    if (pl.key.isBlank()) continue
                    val suffix = pl.key.takeLast(6)
                    if (lastGood[suffix] == null) {
                        val persisted = try { prefs(ctx).getString("${K_LAST_MODEL}_$suffix", null) } catch (_: Exception) { null }
                        if (!persisted.isNullOrBlank()) lastGood[suffix] = persisted
                    }
                    val (outcome, kind, usedModel) = when (pl.kind) {
                        Provider.GEMINI -> geminiTelegram(pl, system, turns)
                        Provider.OPENAI -> openAiTelegram(pl, system, turns)
                    }
                    if (kind == Kind.OK) {
                        val tag = "${pl.label}/${usedModel.orEmpty()}".removeSuffix("/")
                        try {
                            val ed = prefs(ctx).edit().putString(K_LAST_OK, tag)
                            if (!usedModel.isNullOrBlank()) ed.putString("${K_LAST_MODEL}_$suffix", usedModel)
                            ed.apply()
                        } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("ChatLlm", e) }
                        return@withContext outcome
                    }
                    if (firstFail == null) firstFail = outcome
                    if (kind == Kind.OTHER) break
                }
                firstFail ?: TelegramChatOutcome(null, null, "The chat LLM could not be reached.")
            } catch (e: Exception) {
                Log.w(TAG, "chatForTelegram failed: ${e.message}")
                TelegramChatOutcome(null, null, "Chat LLM error: ${e.message?.take(120) ?: e.javaClass.simpleName}")
            }
        }

    /**
     * Like [chat], but the last user turn is SPEECH (16 kHz mono PCM): one request gives the transcript and the answer
     * (phone-call assistant). Uses Chat LLM's Gemini key strictly (never falls back to Main LLM).
     */
    suspend fun chatAudio(ctx: Context, system: String, turns: List<Pair<String, String>>, pcm: ByteArray, json: Boolean = true): Reply =
        withContext(Dispatchers.IO) {
            val all = plans(ctx)
            if (all.isEmpty() || all.all { it.key.isBlank() }) return@withContext Reply(null, UNCONFIGURED_MESSAGE)
            val geminiPlans = ArrayList(all.filter { it.kind == Provider.GEMINI && it.key.isNotBlank() })
            if (geminiPlans.isEmpty()) return@withContext Reply(null, "Phone calls need a Gemini key configured in Chat LLM (speech understanding requires Chat LLM's Gemini key; Main LLM cannot be used).")
            try {
                val wav = com.jarvis.assistant.call.CallAudio.pcmToWav(pcm)
                val b64 = android.util.Base64.encodeToString(wav, android.util.Base64.NO_WRAP)
                runPlans(ctx, geminiPlans) { pl -> gemini(pl, system, turns, json, b64) }
            } catch (e: Exception) {
                Reply(null, "Chat LLM error: ${e.message?.take(120) ?: e.javaClass.simpleName}")
            }
        }

    /** True when Chat LLM itself has a Gemini key configured (no Main LLM fallback). */
    fun hasGeminiKey(ctx: Context): Boolean = plans(ctx).any { it.kind == Provider.GEMINI && it.key.isNotBlank() }

    private val ttsHttp by lazy { http.newBuilder().callTimeout(14, TimeUnit.SECONDS).readTimeout(13, TimeUnit.SECONDS).build() }
    private val TTS_MODELS = listOf("gemini-2.5-flash-preview-tts")

    /**
     * Natural speech (24 kHz mono 16-bit PCM) from Gemini text-to-speech using Chat LLM's Gemini key strictly.
     * Returns null when not available; the caller then falls back to the phone's own TTS voice.
     */
    suspend fun speechPcm(ctx: Context, text: String, voice: String = "Kore"): ByteArray? = withContext(Dispatchers.IO) {
        val keys = LinkedHashSet<String>()
        plans(ctx).filter { it.kind == Provider.GEMINI && it.key.isNotBlank() }.forEach { keys.add(it.key) }
        for (key in keys) {
            for (model in TTS_MODELS) {
                if (isCool(key, "tts:$model")) continue
                try {
                    val body = JSONObject()
                        .put("contents", JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject()
                            .put("text", "Say this clearly and calmly, at a natural phone-call pace, in the same language as the text: $text")))))
                        .put("generationConfig", JSONObject()
                            .put("responseModalities", JSONArray().put("AUDIO"))
                            .put("speechConfig", JSONObject().put("voiceConfig", JSONObject()
                                .put("prebuiltVoiceConfig", JSONObject().put("voiceName", voice)))))
                    val req = Request.Builder().url("$GEMINI_BASE/models/$model:generateContent").header("x-goog-api-key", key)
                        .post(body.toString().toRequestBody("application/json".toMediaType())).build()
                    ttsHttp.newCall(req).execute().use { r ->
                        val raw = r.body?.string().orEmpty()
                        if (r.isSuccessful) {
                            val parts = JSONObject(raw).optJSONArray("candidates")?.optJSONObject(0)?.optJSONObject("content")?.optJSONArray("parts")
                            val data = parts?.optJSONObject(0)?.optJSONObject("inlineData")?.optString("data").orEmpty()
                            if (data.length > 100) return@withContext android.util.Base64.decode(data, android.util.Base64.DEFAULT)
                        } else if (r.code == 429 || r.code == 404 || r.code == 400) {
                            cool(key, "tts:$model", 5 * 60_000L)
                        }
                    }
                } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("ChatLlm", e) }
            }
        }
        null
    }

    /** Real test used by the settings screen: asks the model for one word and reports what really came back. */
    suspend fun test(ctx: Context): String {
        val r = chat(ctx, "Reply with exactly one short word.", listOf("user" to "Say: ready"))
        return if (r.text != null) "OK. ${describe(ctx)} It answered: ${r.text.trim().take(60)}" else "FAILED: ${r.error}"
    }

    /** Tries the plans in order. A rejected key or an empty quota moves on to the next plan. */
    private suspend fun runPlans(ctx: Context, list: List<Plan>, call: suspend (Plan) -> Outcome): Reply {
        var firstFail: Reply? = null
        for (pl in list) {
            if (pl.key.isBlank()) continue
            val suffix = pl.key.takeLast(6)
            if (lastGood[suffix] == null) {
                val persisted = try { prefs(ctx).getString("${K_LAST_MODEL}_$suffix", null) } catch (_: Exception) { null }
                if (!persisted.isNullOrBlank()) lastGood[suffix] = persisted
            }
            val o = call(pl)
            if (o.kind == Kind.OK) {
                val modelName = o.reply.error.orEmpty()
                val tag = "${pl.label}/$modelName"
                try {
                    val ed = prefs(ctx).edit().putString(K_LAST_OK, tag.removeSuffix("/"))
                    if (modelName.isNotBlank()) ed.putString("${K_LAST_MODEL}_$suffix", modelName)
                    ed.apply()
                } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("ChatLlm", e) }
                return Reply(o.reply.text, null)
            }
            if (firstFail == null) firstFail = o.reply
            if (o.kind == Kind.OTHER) break
        }
        return firstFail ?: Reply(null, "The chat LLM could not be reached.")
    }

    // ------------------------------------------------------------------ Gemini

    private fun coolKey(key: String, model: String) = key.takeLast(6) + "|" + model
    private fun isCool(key: String, model: String): Boolean = (coolUntil[coolKey(key, model)] ?: 0L) > System.currentTimeMillis()
    private fun cool(key: String, model: String, ms: Long) { coolUntil[coolKey(key, model)] = System.currentTimeMillis() + ms }

    /** "Please retry in 12.5s" / "retryDelay":"12s" -> milliseconds, or 0. */
    internal fun retryDelayMs(body: String): Long {
        val m = Regex("retry(?:Delay\"?:\\s*\"|\\s+in\\s+)(\\d+(?:\\.\\d+)?)s", RegexOption.IGNORE_CASE).find(body) ?: return 0L
        return ((m.groupValues[1].toDoubleOrNull() ?: 0.0) * 1000).toLong()
    }

    private suspend fun gemini(pl: Plan, system: String, turns: List<Pair<String, String>>, json: Boolean, audioB64: String?): Outcome {
        var chain = pl.models.toMutableList()
        lastGood[pl.key.takeLast(6)]?.let { g -> if (g in chain) { chain.remove(g); chain.add(0, g) } }
        var useJson = json
        var lastError = "no answer"
        var quota = false
        var only404 = true
        var discovered = false
        var round = 0
        while (round < 2) {
            round++
            var waitMs = 0L
            val live = chain.filter { !isCool(pl.key, it) }.ifEmpty { if (round == 1) chain else emptyList() }
            for (model in live) {
                var retriedJson = false
                var retriedThinking = false
                var disableThinking = (audioB64 == null)
                while (true) {
                    val body = geminiBody(system, turns, useJson, audioB64, disableThinking).toString().toRequestBody("application/json".toMediaType())
                    val req = Request.Builder().url("$GEMINI_BASE/models/$model:generateContent")
                        .header("x-goog-api-key", pl.key).post(body).build()
                    try {
                        val resp = http.newCall(req).execute()
                        val code = resp.code
                        val raw = resp.use { it.body?.string().orEmpty() }
                        val msg = apiMessage(raw)
                        when {
                            code in 200..299 -> {
                                val t = try { parseGemini(raw) } catch (_: Exception) { null }
                                if (t != null) { lastGood[pl.key.takeLast(6)] = model; return Outcome(Reply(t, model), Kind.OK) }
                                lastError = "$model returned no text"; only404 = false; useJson = false
                                break
                            }
                            code == 401 || code == 403 || (code == 400 && msg.contains("API key", true)) ->
                                return Outcome(Reply(null, "The chat LLM key was rejected (HTTP $code): $msg"), Kind.AUTH)
                            code == 400 && disableThinking && !retriedThinking && msg.contains("thinking", true) -> {
                                retriedThinking = true; disableThinking = false; only404 = false; lastError = "HTTP 400: $msg"; continue
                            }
                            code == 400 && useJson && !retriedJson -> { retriedJson = true; useJson = false; only404 = false; lastError = "HTTP 400: $msg"; continue }
                            code == 400 && disableThinking && !retriedThinking -> {
                                retriedThinking = true; disableThinking = false; only404 = false; lastError = "HTTP 400: $msg"; continue
                            }
                            code == 404 -> { lastError = "model $model not found"; cool(pl.key, model, 6 * 3_600_000L); break }
                            code == 429 -> {
                                only404 = false; quota = true; lastError = "HTTP 429: $msg"
                                val d = retryDelayMs(raw)
                                val empty = raw.contains("limit: 0") || raw.contains("PerDay", true) || d > 60_000L
                                cool(pl.key, model, if (empty) 10 * 60_000L else maxOf(d, 20_000L))
                                if (d in 1..8_000L) waitMs = maxOf(waitMs, d)
                                break // another model has its own quota: try it right now
                            }
                            code >= 500 -> { only404 = false; lastError = "HTTP $code: $msg"; waitMs = maxOf(waitMs, 1_500L); break }
                            else -> return Outcome(Reply(null, "Chat LLM error HTTP $code: $msg"), Kind.OTHER)
                        }
                    } catch (e: IOException) {
                        only404 = false
                        lastError = "network problem: ${e.message ?: e.javaClass.simpleName}"
                        waitMs = maxOf(waitMs, 1_500L)
                        break
                    }
                }
            }
            if (only404 && !discovered) { // every model name was unknown: ask Google which ones this key can use
                discovered = true
                val found = discoverGeminiModels(pl.key)
                if (found.isNotEmpty()) { chain = found.toMutableList(); round--; continue }
            }
            if (round == 1 && waitMs > 0L) delay(waitMs.coerceAtMost(8_000L)) else if (round == 1 && quota) delay(2_000L) else break
        }
        val err = if (quota) "All Gemini models say the quota is used up for this key ($lastError). The Live voice model has its own quota, " +
            "so the main brain can still work. Fix: wait a minute, turn on billing in Google AI Studio, or paste a free Groq key (gsk_...) here - everything else is automatic."
        else "The chat LLM did not answer. Last problem: $lastError"
        return Outcome(Reply(null, err), if (quota) Kind.QUOTA else Kind.OTHER)
    }

    private fun discoverGeminiModels(key: String): List<String> = try {
        val req = Request.Builder().url("$GEMINI_BASE/models?pageSize=100").header("x-goog-api-key", key).get().build()
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) return emptyList()
            val arr = JSONObject(r.body?.string().orEmpty()).optJSONArray("models") ?: return emptyList()
            val out = ArrayList<String>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val name = o.optString("name").removePrefix("models/")
                val methods = o.optJSONArray("supportedGenerationMethods")?.toString().orEmpty()
                if (name.contains("flash") && methods.contains("generateContent") &&
                    listOf("tts", "live", "image", "embed", "audio", "robotics", "computer").none { name.contains(it) }) out.add(name)
            }
            out.sortedBy { if (it.contains("lite")) 1 else 0 }.take(4)
        }
    } catch (_: Exception) { emptyList() }

    // ------------------------------------------------------------------ OpenAI-compatible

    private suspend fun openAi(pl: Plan, system: String, turns: List<Pair<String, String>>, json: Boolean): Outcome {
        if (pl.models.isEmpty()) return Outcome(Reply(null, "No model name is set for the chat LLM (open Advanced and enter one)."), Kind.OTHER)
        val base = pl.baseUrl.trim().trimEnd('/')
        if (!base.startsWith("https://")) return Outcome(Reply(null, "The chat LLM base URL must start with https:// (plain http is blocked on this phone)."), Kind.OTHER)
        var useJson = json
        var lastError = "no answer"
        var quota = false
        for (model in pl.models) {
            var attempt = 0
            while (attempt < 3) {
                attempt++
                val body = openAiBody(model, system, turns, useJson).toString().toRequestBody("application/json".toMediaType())
                val req = Request.Builder().url("$base/chat/completions").header("Authorization", "Bearer ${pl.key}").post(body).build()
                try {
                    val resp = http.newCall(req).execute()
                    val code = resp.code
                    val raw = resp.use { it.body?.string().orEmpty() }
                    val msg = apiMessage(raw)
                    when {
                        code in 200..299 -> {
                            val t = try { parseOpenAi(raw) } catch (_: Exception) { null }
                            if (t != null) return Outcome(Reply(t, model), Kind.OK)
                            lastError = "$model gave an empty answer"; useJson = false
                        }
                        code == 401 || code == 403 -> return Outcome(Reply(null, "The chat LLM key was rejected by ${pl.label} (HTTP $code): $msg"), Kind.AUTH)
                        code == 400 && useJson -> { lastError = "HTTP 400: $msg"; useJson = false }
                        code == 400 || code == 404 -> { lastError = "model $model refused: $msg"; attempt = 3 }
                        code == 429 -> { quota = true; lastError = "HTTP 429: $msg"; attempt = 3 }
                        code >= 500 -> { lastError = "HTTP $code: $msg"; delay(1_500L * attempt) }
                        else -> return Outcome(Reply(null, "Chat LLM error HTTP $code: $msg"), Kind.OTHER)
                    }
                } catch (e: IOException) {
                    lastError = "network problem: ${e.message ?: e.javaClass.simpleName}"
                    delay(1_500L * attempt)
                }
            }
        }
        return Outcome(Reply(null, "The chat LLM (${pl.label}) did not answer. Last problem: $lastError"), if (quota) Kind.QUOTA else Kind.OTHER)
    }

    // ------------------------------------------------------------------ request / response shapes

    private fun geminiBody(
        system: String,
        turns: List<Pair<String, String>>,
        json: Boolean,
        audioB64: String?,
        disableThinking: Boolean = (audioB64 == null)
    ): JSONObject {
        val contents = JSONArray()
        for ((role, text) in turns) {
            contents.put(JSONObject().put("role", if (role == "model") "model" else "user")
                .put("parts", JSONArray().put(JSONObject().put("text", text))))
        }
        if (audioB64 != null) {
            contents.put(JSONObject().put("role", "user").put("parts", JSONArray()
                .put(JSONObject().put("inline_data", JSONObject().put("mime_type", "audio/wav").put("data", audioB64)))
                .put(JSONObject().put("text", "(This audio is what the person on the phone just said.)"))))
        }
        val gen = JSONObject()
            .put("temperature", if (audioB64 != null) 0.4 else 0.5)
            .put("maxOutputTokens", if (json) 1536 else 768)
        if (disableThinking) {
            gen.put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
        }
        if (json) gen.put("responseMimeType", "application/json")
        return JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
            .put("contents", contents)
            .put("generationConfig", gen)
    }

    private fun openAiBody(model: String, system: String, turns: List<Pair<String, String>>, json: Boolean): JSONObject {
        val msgs = JSONArray().put(JSONObject().put("role", "system").put("content", system))
        for ((role, text) in turns) msgs.put(JSONObject().put("role", openAiRole(role)).put("content", text))
        val o = JSONObject()
            .put("model", model)
            .put("messages", msgs)
            .put("temperature", 0.6)
            .put("max_tokens", if (json) 1536 else 768)
        if (json) o.put("response_format", JSONObject().put("type", "json_object"))
        return o
    }

    internal fun openAiRole(role: String): String = if (role == "model" || role == "assistant") "assistant" else "user"

    internal fun parseGemini(body: String): String? {
        val parts = JSONObject(body).optJSONArray("candidates")?.optJSONObject(0)
            ?.optJSONObject("content")?.optJSONArray("parts") ?: return null
        val sb = StringBuilder()
        for (i in 0 until parts.length()) {
            val p = parts.optJSONObject(i) ?: continue
            if (p.optBoolean("thought", false)) continue
            sb.append(p.optString("text"))
        }
        return sb.toString().takeIf { it.isNotBlank() }
    }

    internal fun parseOpenAi(body: String): String? =
        JSONObject(body).optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
            ?.optString("content")?.takeIf { it.isNotBlank() }

    // ------------------------------------------------------------------ Telegram tool-calling helpers

    internal fun delegateToArkitakGeminiDeclaration(): JSONObject = JSONObject().apply {
        put("name", TOOL_DELEGATE_TO_ARKITAK)
        put(
            "description",
            "Delegate ANY phone, app, screen, lock/unlock, settings, call, SMS, file, camera, or live web-search task (such as today's weather or live news) to the ARKITAK device agent. " +
                "You MUST invoke this function immediately whenever the user requests an action or live lookup — NEVER describe delegating in plain text without calling this tool. " +
                "Never call this for casual conversation, greetings, or general knowledge you can answer directly."
        )
        put("parameters", JSONObject().apply {
            put("type", "OBJECT")
            put("properties", JSONObject().apply {
                put("task_description", JSONObject().apply {
                    put("type", "STRING")
                    put("description", "Clear, self-contained description of what ARKITAK should do on the phone.")
                })
            })
            put("required", JSONArray().put("task_description"))
        })
    }

    internal fun delegateToArkitakOpenAiTool(): JSONObject = JSONObject().apply {
        put("type", "function")
        put("function", JSONObject().apply {
            put("name", TOOL_DELEGATE_TO_ARKITAK)
            put(
                "description",
                "Delegate ANY phone, app, screen, lock/unlock, settings, call, SMS, file, camera, or live web-search task (such as today's weather or live news) to the ARKITAK device agent. " +
                    "You MUST invoke this function immediately whenever an action or live lookup is requested — NEVER describe delegating in plain text without calling this tool. " +
                    "Never call this for casual chat or general knowledge questions."
            )
            put("parameters", JSONObject().apply {
                put("type", "object")
                put("properties", JSONObject().apply {
                    put("task_description", JSONObject().apply {
                        put("type", "string")
                        put("description", "Clear description of the phone task for ARKITAK to execute.")
                    })
                })
                put("required", JSONArray().put("task_description"))
            })
        })
    }

    private fun geminiTelegramBody(
        system: String,
        turns: List<Pair<String, String>>,
        withTools: Boolean,
        disableThinking: Boolean = true
    ): JSONObject {
        val body = geminiBody(system, turns, json = false, audioB64 = null, disableThinking = disableThinking)
        if (withTools) {
            body.put("tools", JSONArray().put(JSONObject().put("functionDeclarations", JSONArray().put(delegateToArkitakGeminiDeclaration()))))
        }
        return body
    }

    private fun openAiTelegramBody(model: String, system: String, turns: List<Pair<String, String>>, withTools: Boolean): JSONObject {
        val body = openAiBody(model, system, turns, json = false)
        if (withTools) {
            body.put("tools", JSONArray().put(delegateToArkitakOpenAiTool()))
            body.put("tool_choice", "auto")
        }
        return body
    }

    private suspend fun geminiTelegram(pl: Plan, system: String, turns: List<Pair<String, String>>): Triple<TelegramChatOutcome, Kind, String?> {
        var chain = pl.models.toMutableList()
        lastGood[pl.key.takeLast(6)]?.let { g -> if (g in chain) { chain.remove(g); chain.add(0, g) } }
        var lastError = "no answer"
        var quota = false
        var only404 = true
        var discovered = false
        var round = 0
        while (round < 2) {
            round++
            var waitMs = 0L
            val live = chain.filter { !isCool(pl.key, it) }.ifEmpty { if (round == 1) chain else emptyList() }
            for (model in live) {
                var withTools = true
                var retriedPlain = false
                var disableThinking = true
                var retriedThinking = false
                while (true) {
                    val body = geminiTelegramBody(system, turns, withTools, disableThinking).toString().toRequestBody("application/json".toMediaType())
                    val req = Request.Builder().url("$GEMINI_BASE/models/$model:generateContent")
                        .header("x-goog-api-key", pl.key).post(body).build()
                    try {
                        val resp = http.newCall(req).execute()
                        val code = resp.code
                        val raw = resp.use { it.body?.string().orEmpty() }
                        val msg = apiMessage(raw)
                        when {
                            code in 200..299 -> {
                                val parsed = try { parseGeminiTelegram(raw) } catch (_: Exception) { null }
                                if (parsed != null && (parsed.text != null || parsed.delegatedTask != null)) {
                                    lastGood[pl.key.takeLast(6)] = model
                                    return Triple(parsed, Kind.OK, model)
                                }
                                lastError = "$model returned no usable content"; only404 = false
                                break
                            }
                            code == 401 || code == 403 || (code == 400 && msg.contains("API key", true)) ->
                                return Triple(TelegramChatOutcome(null, null, "The chat LLM key was rejected (HTTP $code): $msg"), Kind.AUTH, null)
                            code == 400 && disableThinking && !retriedThinking && msg.contains("thinking", true) -> {
                                retriedThinking = true; disableThinking = false; only404 = false; lastError = "HTTP 400: $msg"; continue
                            }
                            code == 400 && withTools && !retriedPlain -> {
                                retriedPlain = true; withTools = false; only404 = false; lastError = "HTTP 400: $msg"; continue
                            }
                            code == 400 && disableThinking && !retriedThinking -> {
                                retriedThinking = true; disableThinking = false; only404 = false; lastError = "HTTP 400: $msg"; continue
                            }
                            code == 404 -> { lastError = "model $model not found"; cool(pl.key, model, 6 * 3_600_000L); break }
                            code == 429 -> {
                                only404 = false; quota = true; lastError = "HTTP 429: $msg"
                                val d = retryDelayMs(raw)
                                val empty = raw.contains("limit: 0") || raw.contains("PerDay", true) || d > 60_000L
                                cool(pl.key, model, if (empty) 10 * 60_000L else maxOf(d, 20_000L))
                                if (d in 1..8_000L) waitMs = maxOf(waitMs, d)
                                break
                            }
                            code >= 500 -> { only404 = false; lastError = "HTTP $code: $msg"; waitMs = maxOf(waitMs, 1_500L); break }
                            else -> return Triple(TelegramChatOutcome(null, null, "Chat LLM error HTTP $code: $msg"), Kind.OTHER, null)
                        }
                    } catch (e: IOException) {
                        only404 = false
                        lastError = "network problem: ${e.message ?: e.javaClass.simpleName}"
                        waitMs = maxOf(waitMs, 1_500L)
                        break
                    }
                }
            }
            if (only404 && !discovered) {
                discovered = true
                val found = discoverGeminiModels(pl.key)
                if (found.isNotEmpty()) { chain = found.toMutableList(); round--; continue }
            }
            if (round == 1 && waitMs > 0L) delay(waitMs.coerceAtMost(8_000L)) else if (round == 1 && quota) delay(2_000L) else break
        }
        val err = if (quota) "All Gemini models say the quota is used up ($lastError)." else "The chat LLM did not answer. Last problem: $lastError"
        return Triple(TelegramChatOutcome(null, null, err), if (quota) Kind.QUOTA else Kind.OTHER, null)
    }

    private suspend fun openAiTelegram(pl: Plan, system: String, turns: List<Pair<String, String>>): Triple<TelegramChatOutcome, Kind, String?> {
        if (pl.models.isEmpty()) return Triple(TelegramChatOutcome(null, null, "No model name is set for the chat LLM."), Kind.OTHER, null)
        val base = pl.baseUrl.trim().trimEnd('/')
        if (!base.startsWith("https://")) return Triple(TelegramChatOutcome(null, null, "The chat LLM base URL must start with https://."), Kind.OTHER, null)
        val chain = pl.models.toMutableList()
        lastGood[pl.key.takeLast(6)]?.let { g -> if (g in chain) { chain.remove(g); chain.add(0, g) } }
        val live = chain.filter { !isCool(pl.key, it) }.ifEmpty { chain }
        var withTools = true
        var lastError = "no answer"
        var quota = false
        for (model in live) {
            var attempt = 0
            while (attempt < 2) {
                attempt++
                val body = openAiTelegramBody(model, system, turns, withTools).toString().toRequestBody("application/json".toMediaType())
                val req = Request.Builder().url("$base/chat/completions").header("Authorization", "Bearer ${pl.key}").post(body).build()
                try {
                    val resp = http.newCall(req).execute()
                    val code = resp.code
                    val raw = resp.use { it.body?.string().orEmpty() }
                    val msg = apiMessage(raw)
                    when {
                        code in 200..299 -> {
                            val parsed = try { parseOpenAiTelegram(raw) } catch (_: Exception) { null }
                            if (parsed != null && (parsed.text != null || parsed.delegatedTask != null)) {
                                lastGood[pl.key.takeLast(6)] = model
                                return Triple(parsed, Kind.OK, model)
                            }
                            lastError = "$model gave an empty answer"
                        }
                        code == 401 || code == 403 -> return Triple(TelegramChatOutcome(null, null, "The chat LLM key was rejected by ${pl.label} (HTTP $code): $msg"), Kind.AUTH, null)
                        code == 400 && withTools -> { lastError = "HTTP 400: $msg"; withTools = false }
                        code == 400 || code == 404 -> { lastError = "model $model refused: $msg"; cool(pl.key, model, 60 * 60_000L); attempt = 2 }
                        code == 429 -> { quota = true; lastError = "HTTP 429: $msg"; cool(pl.key, model, 60_000L); attempt = 2 }
                        code >= 500 -> { lastError = "HTTP $code: $msg"; delay(800L * attempt) }
                        else -> return Triple(TelegramChatOutcome(null, null, "Chat LLM error HTTP $code: $msg"), Kind.OTHER, null)
                    }
                } catch (e: IOException) {
                    lastError = "network problem: ${e.message ?: e.javaClass.simpleName}"
                    delay(800L * attempt)
                }
            }
        }
        return Triple(TelegramChatOutcome(null, null, "The chat LLM (${pl.label}) did not answer. Last problem: $lastError"), if (quota) Kind.QUOTA else Kind.OTHER, null)
    }

    internal fun parseGeminiTelegram(body: String): TelegramChatOutcome? {
        val parts = JSONObject(body).optJSONArray("candidates")?.optJSONObject(0)
            ?.optJSONObject("content")?.optJSONArray("parts") ?: return null
        val sb = StringBuilder()
        var delegated: String? = null
        for (i in 0 until parts.length()) {
            val p = parts.optJSONObject(i) ?: continue
            if (p.optBoolean("thought", false)) continue
            val fc = p.optJSONObject("functionCall")
            if (fc != null && fc.optString("name") == TOOL_DELEGATE_TO_ARKITAK) {
                val task = fc.optJSONObject("args")?.optString("task_description").orEmpty().trim()
                if (task.isNotEmpty()) delegated = task
            }
            val t = p.optString("text")
            if (t.isNotBlank()) sb.append(t)
        }
        val text = sb.toString().trim().takeIf { it.isNotEmpty() }
        if (delegated != null) return TelegramChatOutcome(text = text, delegatedTask = delegated, error = null)
        val fallback = extractFallbackDelegation(text)
        return if (fallback != null) {
            TelegramChatOutcome(text = null, delegatedTask = fallback, error = null)
        } else {
            text?.let { TelegramChatOutcome(text = it, delegatedTask = null, error = null) }
        }
    }

    internal fun parseOpenAiTelegram(body: String): TelegramChatOutcome? {
        val msg = JSONObject(body).optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message") ?: return null
        val toolCalls = msg.optJSONArray("tool_calls")
        if (toolCalls != null) {
            for (i in 0 until toolCalls.length()) {
                val tc = toolCalls.optJSONObject(i) ?: continue
                val fn = tc.optJSONObject("function") ?: continue
                if (fn.optString("name") == TOOL_DELEGATE_TO_ARKITAK) {
                    val rawArgs = fn.optString("arguments").orEmpty()
                    val task = try { JSONObject(rawArgs).optString("task_description").trim() } catch (_: Exception) { "" }
                    if (task.isNotEmpty()) return TelegramChatOutcome(text = null, delegatedTask = task, error = null)
                }
            }
        }
        val text = msg.optString("content").trim().takeIf { it.isNotEmpty() }
        val fallback = extractFallbackDelegation(text)
        return if (fallback != null) {
            TelegramChatOutcome(text = null, delegatedTask = fallback, error = null)
        } else {
            text?.let { TelegramChatOutcome(text = it, delegatedTask = null, error = null) }
        }
    }

    private val FALLBACK_DELEGATE_REGEX = Regex("\\[DELEGATE_TO_ARKITAK:\\s*(.+?)\\]", RegexOption.DOT_MATCHES_ALL)
    private val HALLUCINATED_DELEGATION_MARKER_REGEX = Regex(
        "(?is)[*_~`]*\\(?\\s*(?:delegating(?:\\s+this)?(?:\\s+task)?\\s+to\\s+arkitak(?:\\s*\\.\\.\\.|…)?)\\s*\\)?[*_~`]*"
    )
    private val HALLUCINATED_DELEGATION_PHRASE_REGEX = Regex(
        "(?is)(?:delegating(?:\\s+this)?(?:\\s+task)?\\s+to\\s+arkitak|handing\\s+(?:this|it)\\s+over\\s+to\\s+arkitak|arkitak(?:-|\\s+)কে\\s*দায়িত্ব\\s*দিচ্ছি|arkitak(?:-|\\s+)কে\\s*টাস্ক\\s*দিচ্ছি|arkitak\\s*কে\\s*পাঠাচ্ছি)"
    )

    internal fun extractFallbackDelegation(text: String?): String? {
        if (text.isNullOrBlank()) return null
        val m = FALLBACK_DELEGATE_REGEX.find(text) ?: return null
        return m.groupValues[1].trim().takeIf { it.isNotEmpty() }
    }

    internal fun looksLikeHallucinatedDelegation(text: String?): Boolean {
        if (text.isNullOrBlank()) return false
        return HALLUCINATED_DELEGATION_MARKER_REGEX.containsMatchIn(text) ||
            HALLUCINATED_DELEGATION_PHRASE_REGEX.containsMatchIn(text)
    }

    internal fun sanitizeTelegramModelText(text: String?): String {
        if (text.isNullOrBlank()) return ""
        return HALLUCINATED_DELEGATION_MARKER_REGEX.replace(text, "")
            .replace(FALLBACK_DELEGATE_REGEX, "")
            .lines()
            .filter { it.isNotBlank() }
            .joinToString("\n")
            .trim()
    }

    private fun apiMessage(body: String): String = try {
        val e = JSONObject(body).opt("error")
        val m = when (e) {
            is JSONObject -> e.optString("message")
            is String -> e
            else -> ""
        }
        m.ifBlank { body }.replace('\n', ' ').take(180)
    } catch (_: Exception) {
        body.replace('\n', ' ').take(180)
    }
}
