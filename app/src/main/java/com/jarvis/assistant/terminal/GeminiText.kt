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

    private const val TAG = "GeminiText"
    private const val BASE = "https://generativelanguage.googleapis.com/v1beta"
    private const val FALLBACK_MODEL = "gemini-flash-latest"
    private val FALLBACK_MODELS = listOf("gemini-flash-latest", "gemini-2.5-flash")
    private const val PREFS = "terminal"
    private const val K_MODEL = "agent_model"

    private val http by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .callTimeout(75, TimeUnit.SECONDS)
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
        return chosen
    }

    private fun buildBody(system: String, turns: List<Pair<String, String>>, json: Boolean): JSONObject {
        val contents = JSONArray()
        for ((role, text) in turns) {
            contents.put(
                JSONObject()
                    .put("role", role)
                    .put("parts", JSONArray().put(JSONObject().put("text", text)))
            )
        }
        val gen = JSONObject().put("temperature", 0.2)
        if (json) gen.put("responseMimeType", "application/json")
        return JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
            .put("contents", contents)
            .put("generationConfig", gen)
    }

    private fun extractText(body: String): String? {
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
            var attempt = 0
            var lastError = "no answer"
            while (attempt < 7 && mi < list.size) {
                attempt++
                val model = list[mi]
                onProgress("asking $model (try $attempt)")
                val body = buildBody(system, turns, useJson).toString().toRequestBody("application/json".toMediaType())
                val req = Request.Builder()
                    .url("$BASE/models/$model:generateContent")
                    .header("x-goog-api-key", apiKey)
                    .post(body)
                    .build()
                try {
                    http.newCall(req).execute().use { resp ->
                        val text = resp.body?.string().orEmpty()
                        val msg = apiMessage(text)
                        when {
                            resp.isSuccessful -> {
                                val t = try { extractText(text) } catch (_: Exception) { null }
                                if (t != null) return@withContext Reply(t, null)
                                lastError = "$model returned no text"
                                onProgress("$model returned an empty answer; retrying")
                                useJson = false
                                delay(1_000L)
                            }
                            resp.code == 401 || resp.code == 403 || (resp.code == 400 && msg.contains("API key", ignoreCase = true)) ->
                                return@withContext Reply(null, "The Gemini API key was rejected (HTTP ${resp.code}): $msg")
                            resp.code == 400 && useJson -> {
                                lastError = "HTTP 400: $msg"
                                onProgress("HTTP 400 ($msg); retrying without JSON mode")
                                useJson = false
                            }
                            resp.code == 404 -> {
                                lastError = "model $model not found"
                                cachedModel = null
                                onProgress("model $model not found; trying the next one")
                                mi++
                            }
                            resp.code == 429 || resp.code >= 500 -> {
                                lastError = "HTTP ${resp.code}: $msg"
                                val wait = 2L * attempt
                                onProgress("HTTP ${resp.code} from $model ($msg); waiting ${wait}s")
                                delay(wait * 1_000L)
                                if (resp.code == 429 && attempt % 2 == 0) mi++
                            }
                            else -> return@withContext Reply(null, "Gemini error HTTP ${resp.code}: $msg")
                        }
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
        val body = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
            .put(
                "contents",
                JSONArray().put(
                    JSONObject().put("role", "user")
                        .put("parts", JSONArray().put(image).put(JSONObject().put("text", question)))
                )
            )
            .put("generationConfig", JSONObject().put("temperature", 0.2))
            .toString().toRequestBody("application/json".toMediaType())
        // for pictures the fast, stable models go first (the newest preview model can take a minute to answer)
        val models = LinkedHashSet<String>()
        models.addAll(FALLBACK_MODELS)
        models.add(model(ctx, apiKey, onProgress))
        val quick = http.newBuilder().callTimeout(30, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
        var lastError = "no answer"
        for ((n, m) in models.toList().withIndex()) {
            if (n >= 3) break
            onProgress("looking at the picture with $m")
            val req = Request.Builder().url("$BASE/models/$m:generateContent").header("x-goog-api-key", apiKey).post(body).build()
            try {
                quick.newCall(req).execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    if (resp.isSuccessful) {
                        val t = try { extractText(text) } catch (_: Exception) { null }
                        if (!t.isNullOrBlank()) return@withContext Reply(t.trim(), null)
                        lastError = "$m returned no text"
                    } else if (resp.code == 401 || resp.code == 403) {
                        return@withContext Reply(null, "The Gemini API key was rejected (HTTP ${resp.code}): ${apiMessage(text)}")
                    } else {
                        lastError = "HTTP ${resp.code}: ${apiMessage(text)}"
                    }
                }
            } catch (e: IOException) {
                lastError = "network problem: ${e.message ?: e.javaClass.simpleName}"
            }
            delay(800L)
        }
        Reply(null, "Could not look at the screen. $lastError")
    }
}
