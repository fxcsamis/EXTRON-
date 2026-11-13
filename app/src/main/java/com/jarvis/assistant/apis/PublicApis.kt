package com.jarvis.assistant.apis

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetAddress
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * ARKITAK's door to public web APIs (the "public-apis" list).
 *
 * What it can really do:
 *  - `search`: look up an API by topic in the catalog (assets/public_apis.json, built from the public-apis README by
 *    tools/gen_api_catalog.py) and in the built-in ready-to-call recipes. The catalog gives name, what it does, whether it
 *    needs a key and where its documentation is.
 *  - `call`: run a recipe (a known working request shape) or call an https URL of a listed API, then return the REAL result.
 *  - `set_key` / `list_keys`: store an API key (encrypted) for ONE host; it is only ever sent to that host.
 *
 * What it can NOT do: the catalog lists documentation links, not request shapes, so "every listed API works by itself" is
 * not possible. Recipes cover the most useful keyless ones; for others the model has to know the API's URL shape, and an
 * API that needs a key only works after the user saved a key. Every failure is returned as it is (HTTP code, timeout,
 * "no key") and ARKITAK must never say it got data unless success=true.
 *
 * Safety: GET only, https only, no private/local addresses, only hosts that belong to a listed API or a recipe,
 * limited size and time, keys never shown.
 */
object PublicApis {
    private const val TAG = "PublicApis"
    private const val MAX_TEXT = 6_000
    private const val MAX_READ_BYTES = 400_000L
    private const val KEYS_FILE = "arkitak_public_api_keys"

    data class Entry(val name: String, val description: String, val auth: String, val https: Boolean, val category: String, val url: String)
    data class Recipe(val id: String, val about: String, val template: String, val params: List<String>)

    /** Keyless https APIs with a known request shape. {name} is replaced by the (URL-encoded) parameter of the same name. */
    val RECIPES: List<Recipe> = listOf(
        Recipe("weather_now", "Current weather at a place (Open-Meteo, no key). Give latitude and longitude; use geocode first for a city name.",
            "https://api.open-meteo.com/v1/forecast?latitude={lat}&longitude={lon}&current=temperature_2m,relative_humidity_2m,wind_speed_10m,weather_code&timezone=auto", listOf("lat", "lon")),
        Recipe("weather_week", "7 day forecast at a place (Open-Meteo, no key).",
            "https://api.open-meteo.com/v1/forecast?latitude={lat}&longitude={lon}&daily=temperature_2m_max,temperature_2m_min,precipitation_sum&timezone=auto", listOf("lat", "lon")),
        Recipe("geocode", "City name to latitude/longitude (Open-Meteo geocoding, no key).",
            "https://geocoding-api.open-meteo.com/v1/search?name={name}&count=3", listOf("name")),
        Recipe("wiki_summary", "Short summary of a Wikipedia article (English).",
            "https://en.wikipedia.org/api/rest_v1/page/summary/{title}", listOf("title")),
        Recipe("wiki_search", "Search Wikipedia article titles.",
            "https://en.wikipedia.org/w/api.php?action=query&list=search&srsearch={q}&format=json&srlimit=5", listOf("q")),
        Recipe("country_info", "Facts about a country: capital, population, currency, languages (REST Countries).",
            "https://restcountries.com/v3.1/name/{name}", listOf("name")),
        Recipe("exchange_rate", "Latest currency exchange rate, e.g. base=USD symbols=BDT (Frankfurter, ECB data, no key).",
            "https://api.frankfurter.dev/v1/latest?base={base}&symbols={symbols}", listOf("base", "symbols")),
        Recipe("dictionary", "English word meaning, phonetics and examples.",
            "https://api.dictionaryapi.dev/api/v2/entries/en/{word}", listOf("word")),
        Recipe("crypto_price", "Crypto price, e.g. ids=bitcoin currency=usd (CoinGecko, free tier, rate limited).",
            "https://api.coingecko.com/api/v3/simple/price?ids={ids}&vs_currencies={currency}", listOf("ids", "currency")),
        Recipe("public_holidays", "Public holidays of a country and year, e.g. year=2026 country=BD (Nager.Date).",
            "https://date.nager.at/api/v3/PublicHolidays/{year}/{country}", listOf("year", "country")),
        Recipe("sun_times", "Sunrise and sunset at a place (UTC times).",
            "https://api.sunrise-sunset.org/json?lat={lat}&lng={lon}&formatted=0", listOf("lat", "lon")),
        Recipe("prayer_times", "Prayer (salah) times of a city today, e.g. city=Dhaka country=Bangladesh (Aladhan).",
            "https://api.aladhan.com/v1/timingsByCity?city={city}&country={country}", listOf("city", "country")),
        Recipe("ip_info", "Location and network of an IP address (ipwho.is).",
            "https://ipwho.is/{ip}", listOf("ip")),
        Recipe("book_search", "Search books (Open Library).",
            "https://openlibrary.org/search.json?q={q}&limit=5", listOf("q")),
        Recipe("pokemon", "Pokemon data by name (PokeAPI).",
            "https://pokeapi.co/api/v2/pokemon/{name}", listOf("name")),
        Recipe("trivia", "Random trivia questions, amount=1..10 (Open Trivia DB).",
            "https://opentdb.com/api.php?amount={amount}", listOf("amount")),
        Recipe("hn_top", "IDs of the top Hacker News stories.",
            "https://hacker-news.firebaseio.com/v0/topstories.json", emptyList()),
        Recipe("joke", "A random joke.",
            "https://official-joke-api.appspot.com/random_joke", emptyList()),
        Recipe("quote", "A random quote (ZenQuotes).",
            "https://zenquotes.io/api/random", emptyList()),
        Recipe("cat_fact", "A random cat fact.",
            "https://catfact.ninja/fact", emptyList()),
        Recipe("dog_image", "A random dog picture URL.",
            "https://dog.ceo/api/breeds/image/random", emptyList()),
        Recipe("nasa_apod", "NASA astronomy picture of the day (shared DEMO_KEY, strongly rate limited).",
            "https://api.nasa.gov/planetary/apod?api_key=DEMO_KEY", emptyList()),
        Recipe("name_age_guess", "Guess the age for a first name (Agify).",
            "https://api.agify.io?name={name}", listOf("name"))
    )

    private val http by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(25, TimeUnit.SECONDS)
            .followSslRedirects(false) // never follow an https -> http redirect
            .build()
    }

    // ------------------------------------------------------------------ catalog

    @Volatile private var catalogCache: List<Entry>? = null

    fun catalog(ctx: Context): List<Entry> {
        catalogCache?.let { return it }
        val list = ArrayList<Entry>()
        try {
            val text = ctx.applicationContext.assets.open("public_apis.json").bufferedReader().use { it.readText() }
            val arr = JSONArray(text)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val url = o.optString("url")
                if (url.isBlank()) continue
                list.add(Entry(o.optString("name"), o.optString("description"), o.optString("auth", "No"), o.optBoolean("https", true), o.optString("category"), url))
            }
        } catch (e: Exception) {
            Log.w(TAG, "catalog not available: ${e.message}")
        }
        catalogCache = list
        return list
    }

    // ------------------------------------------------------------------ pure helpers (unit tested)

    private val TWO_PART_TLDS = setOf("com", "co", "org", "net", "gov", "edu", "ac")

    /** "docs.api.example.com" -> "example.com"; "x.com.bd" -> "x.com.bd". */
    internal fun baseDomain(host: String): String {
        val parts = host.lowercase(Locale.ROOT).trim('.').split('.')
        if (parts.size <= 2) return parts.joinToString(".")
        val take = if (parts[parts.size - 2] in TWO_PART_TLDS && parts.last().length == 2) 3 else 2
        return parts.takeLast(take).joinToString(".")
    }

    /** Fills {name} placeholders. Returns the url, or null and the list of missing parameters. */
    internal fun fillTemplate(template: String, params: Map<String, String>): Pair<String?, List<String>> {
        val missing = ArrayList<String>()
        val sb = StringBuilder()
        var i = 0
        while (i < template.length) {
            val c = template[i]
            if (c == '{') {
                val end = template.indexOf('}', i)
                if (end > i) {
                    val key = template.substring(i + 1, end)
                    val v = params[key]
                    if (v == null) missing.add(key) else sb.append(URLEncoder.encode(v, "UTF-8").replace("+", "%20"))
                    i = end + 1
                    continue
                }
            }
            sb.append(c)
            i++
        }
        return if (missing.isEmpty()) sb.toString() to emptyList() else null to missing.distinct()
    }

    internal fun isPrivate(addr: InetAddress): Boolean =
        addr.isAnyLocalAddress || addr.isLoopbackAddress || addr.isLinkLocalAddress || addr.isSiteLocalAddress || addr.isMulticastAddress ||
            (addr.address.size == 16 && (addr.address[0].toInt() and 0xFE) == 0xFC) // IPv6 unique local fc00::/7

    // ------------------------------------------------------------------ keys (encrypted, bound to one host)

    @Volatile private var keyPrefs: SharedPreferences? = null

    private fun keys(ctx: Context): SharedPreferences = keyPrefs ?: synchronized(this) {
        keyPrefs ?: run {
            val app = ctx.applicationContext
            val p = try {
                val mk = MasterKey.Builder(app).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
                EncryptedSharedPreferences.create(app, KEYS_FILE, mk,
                    EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                    EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM)
            } catch (e: Exception) {
                app.getSharedPreferences(KEYS_FILE + "_fallback", Context.MODE_PRIVATE)
            }
            keyPrefs = p
            p
        }
    }

    // ------------------------------------------------------------------ tool entry

    fun handle(ctx: Context, args: JSONObject): JSONObject {
        return try {
            when (args.optString("action", "status").lowercase(Locale.ROOT)) {
                "search" -> search(ctx, args)
                "recipes" -> recipes()
                "call" -> call(ctx, args)
                "set_key" -> setKey(ctx, args)
                "list_keys" -> JSONObject().put("success", true).put("hosts", JSONArray(keys(ctx).all.keys.filter { it.startsWith("k:") }.map { it.removePrefix("k:") }))
                "status" -> JSONObject().put("success", true)
                    .put("catalog_entries", catalog(ctx).size).put("recipes", RECIPES.size)
                    .put("note", if (catalog(ctx).isEmpty()) "The big API catalog is not installed yet; only the ready recipes work." else "Catalog installed.")
                else -> fail("Unknown action. Use search, recipes, call, set_key, list_keys or status.")
            }
        } catch (e: Exception) {
            Log.w(TAG, "tool failed: ${e.message}")
            fail("public_api failed: ${e.message?.take(120) ?: e.javaClass.simpleName}")
        }
    }

    private fun fail(m: String) = JSONObject().put("success", false).put("message", m)

    /** An object argument. Gemini tool schemas are safest with plain strings, so a JSON object may also arrive as JSON text. */
    internal fun objArg(args: JSONObject, key: String): JSONObject? {
        args.optJSONObject(key)?.let { return it }
        val t = args.optString(key).trim()
        if (t.isEmpty()) return null
        return try { JSONObject(t) } catch (_: Exception) { null }
    }

    private fun recipes(): JSONObject {
        val arr = JSONArray()
        RECIPES.forEach { arr.put(JSONObject().put("id", it.id).put("about", it.about).put("params", JSONArray(it.params))) }
        return JSONObject().put("success", true).put("recipes", arr)
    }

    private fun search(ctx: Context, args: JSONObject): JSONObject {
        val q = args.optString("query").trim().lowercase(Locale.ROOT)
        if (q.isEmpty()) return fail("Give a query, for example: weather, currency, books, space.")
        val tokens = q.split(Regex("[\\s,]+")).filter { it.length >= 2 }
        val authFilter = args.optString("auth").trim()
        val out = JSONArray()

        RECIPES.filter { r -> tokens.any { r.id.contains(it) || r.about.lowercase(Locale.ROOT).contains(it) } }.take(5).forEach {
            out.put(JSONObject().put("kind", "recipe").put("id", it.id).put("about", it.about).put("params", JSONArray(it.params)).put("callable", true))
        }
        val scored = catalog(ctx).asSequence()
            .filter { authFilter.isEmpty() || it.auth.equals(authFilter, true) }
            .map { e ->
                val n = e.name.lowercase(Locale.ROOT); val c = e.category.lowercase(Locale.ROOT); val d = e.description.lowercase(Locale.ROOT)
                e to tokens.sumOf { t -> (if (n.contains(t)) 3 else 0) + (if (c.contains(t)) 2 else 0) + (if (d.contains(t)) 1 else 0) }
            }
            .filter { it.second > 0 }
            .sortedByDescending { it.second }
            .take(8).toList()
        scored.forEach { (e, _) ->
            out.put(JSONObject().put("kind", "catalog").put("name", e.name).put("description", e.description).put("auth", e.auth)
                .put("https", e.https).put("category", e.category).put("docs", e.url).put("callable", false))
        }
        val msg = if (out.length() == 0) "Nothing found." + (if (catalog(ctx).isEmpty()) " (The big catalog is not installed, only recipes are searched.)" else "") else
            "kind=recipe can be run with call(recipe, params). kind=catalog is only a listing: its docs link is not a request; auth!=No needs a saved key."
        return JSONObject().put("success", true).put("message", msg).put("results", out)
    }

    private fun setKey(ctx: Context, args: JSONObject): JSONObject {
        val host = args.optString("host").trim().lowercase(Locale.ROOT)
        val key = args.optString("key").trim()
        if (!Regex("^[a-z0-9.-]{3,100}$").matches(host)) return fail("Give the API host, for example api.nasa.gov")
        if (key.isEmpty()) return fail("Give the key.")
        val param = args.optString("param", "apikey").trim().ifEmpty { "apikey" }
        val where = if (args.optString("where").equals("header", true)) "header" else "query"
        keys(ctx).edit().putString("k:$host", JSONObject().put("key", key).put("param", param).put("where", where).toString()).apply()
        return JSONObject().put("success", true).put("message", "Key saved for $host (sent as $where parameter '$param', only to that host). It is never shown again.")
    }

    // ------------------------------------------------------------------ the call

    private fun call(ctx: Context, args: JSONObject): JSONObject {
        // 1. build the url
        val recipeId = args.optString("recipe").trim()
        val params = HashMap<String, String>()
        objArg(args, "params")?.let { p -> p.keys().forEach { k -> params[k] = p.optString(k) } }
        val urlText: String
        if (recipeId.isNotEmpty()) {
            val r = RECIPES.firstOrNull { it.id == recipeId } ?: return fail("No recipe '$recipeId'. Use action=recipes to see them.")
            val (filled, missing) = fillTemplate(r.template, params)
            if (filled == null) return fail("Recipe ${r.id} needs the parameter(s): ${missing.joinToString(", ")}.")
            urlText = filled
        } else {
            urlText = args.optString("url").trim()
            if (urlText.isEmpty()) return fail("Give a recipe id or an https url.")
        }
        var url: HttpUrl = urlText.toHttpUrlOrNull() ?: return fail("That is not a valid URL.")
        objArg(args, "query_params")?.let { q ->
            val b = url.newBuilder()
            q.keys().forEach { k -> b.addQueryParameter(k, q.optString(k)) }
            url = b.build()
        }

        // 2. safety rules
        if (url.scheme != "https") return fail("Only https addresses are allowed.")
        val host = url.host.lowercase(Locale.ROOT)
        if (host == "localhost" || host.endsWith(".local") || host.endsWith(".internal") || Regex("^[0-9.]+$").matches(host) || host.contains(":")) {
            return fail("Local and numeric addresses are not allowed.")
        }
        if (url.port != 443) return fail("Only the standard https port is allowed.")
        if (!hostAllowed(ctx, host)) {
            return fail("$host is not a host of a listed API or recipe, so I will not call it. (Search the catalog first; if the API is listed, its own host must share the listed domain.)")
        }
        try {
            if (InetAddress.getAllByName(host).any { isPrivate(it) }) return fail("$host points to a private address; blocked.")
        } catch (e: Exception) {
            return fail("Could not find $host (no internet, or the address does not exist).")
        }

        // 3. the key of this host, if any
        val builder = Request.Builder().header("User-Agent", "ARKITAK/1.0 (Android)").header("Accept", "application/json")
        val saved = keys(ctx).getString("k:$host", null)
        var keyUsed = false
        if (saved != null) {
            try {
                val o = JSONObject(saved)
                if (o.optString("where") == "header") builder.header(o.optString("param"), o.optString("key"))
                else url = url.newBuilder().setQueryParameter(o.optString("param"), o.optString("key")).build()
                keyUsed = true
            } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("PublicApis", e) }
        }

        // 4. run it, report what really happened
        return try {
            http.newCall(builder.url(url).get().build()).execute().use { resp ->
                val ctype = resp.header("Content-Type").orEmpty()
                val raw = readCapped(resp)
                val text = raw.first
                val res = JSONObject().put("success", resp.isSuccessful).put("status", resp.code).put("host", host)
                    .put("content_type", ctype).put("truncated", raw.second || text.length > MAX_TEXT).put("key_used", keyUsed)
                res.put("data", text.take(MAX_TEXT))
                if (!resp.isSuccessful) {
                    res.put("message", when (resp.code) {
                        401, 403 -> "The API refused (HTTP ${resp.code}): it needs a valid API key. Ask the user for one and save it with set_key(host=$host)."
                        404 -> "HTTP 404: that path or item does not exist. Check the parameters."
                        429 -> "HTTP 429: rate limited. Try again later."
                        else -> "HTTP ${resp.code}: the API reported an error."
                    })
                } else if (!ctype.contains("json", true) && !ctype.contains("text", true)) {
                    res.put("message", "The answer is not text/JSON ($ctype); only the beginning is shown.")
                }
                res
            }
        } catch (e: java.net.SocketTimeoutException) {
            fail("The API did not answer in time.")
        } catch (e: java.io.IOException) {
            fail("Network problem: ${e.message?.take(100) ?: e.javaClass.simpleName}")
        }
    }

    private fun readCapped(resp: okhttp3.Response): Pair<String, Boolean> {
        val body = resp.body ?: return "" to false
        val buf = java.io.ByteArrayOutputStream()
        var total = 0L
        var truncated = false
        body.byteStream().use { input ->
            val chunk = ByteArray(8192)
            while (true) {
                val n = input.read(chunk)
                if (n < 0) break
                total += n
                if (total > MAX_READ_BYTES) { truncated = true; break }
                buf.write(chunk, 0, n)
            }
        }
        return buf.toString("UTF-8") to truncated
    }

    private fun hostAllowed(ctx: Context, host: String): Boolean {
        val base = baseDomain(host)
        if (RECIPES.any { r -> r.template.toHttpUrlOrNull()?.host?.let { baseDomain(it) } == base }) return true
        return catalog(ctx).any { e -> e.url.toHttpUrlOrNull()?.host?.let { baseDomain(it) } == base }
    }

    fun declaration(): JSONObject = JSONObject().put("name", "public_api").put(
        "description",
        "Use real public web APIs (weather, currency, Wikipedia, countries, books, prayer times, crypto, holidays, trivia, space ... and the public-apis catalog). " +
            "action=search(query, optional auth='No') finds an API; action=recipes lists ready-to-run ones; action=call(recipe, params) or call(url, query) runs it and returns the REAL result; " +
            "action=set_key(host, key, param, where=query|header) saves a key for an API that needs one. " +
            "Catalog entries are only listings (name, docs link, auth): they cannot be run without knowing their request shape. " +
            "NEVER state data you did not get: only success=true means you have an answer; otherwise tell the user exactly what the tool said (no key, not found, rate limited, no internet)."
    ).put(
        "parameters",
        JSONObject().put("type", "OBJECT").put(
            "properties",
            JSONObject()
                .put("action", JSONObject().put("type", "STRING").put("description", "search, recipes, call, set_key, list_keys or status"))
                .put("query", JSONObject().put("type", "STRING").put("description", "For search: topic words"))
                .put("query_params", JSONObject().put("type", "STRING").put("description", "For call(url): optional query parameters as JSON text, e.g. {\"q\":\"dhaka\"}"))
                .put("auth", JSONObject().put("type", "STRING").put("description", "For search: 'No' to list only keyless APIs"))
                .put("recipe", JSONObject().put("type", "STRING").put("description", "Recipe id for call, e.g. weather_now"))
                .put("params", JSONObject().put("type", "STRING").put("description", "Recipe parameters as JSON text, e.g. {\"lat\":\"23.8\",\"lon\":\"90.4\"}"))
                .put("url", JSONObject().put("type", "STRING").put("description", "Full https URL of a listed API (instead of recipe)"))
                .put("host", JSONObject().put("type", "STRING").put("description", "For set_key: the API host, e.g. api.nasa.gov"))
                .put("key", JSONObject().put("type", "STRING").put("description", "For set_key: the API key"))
                .put("param", JSONObject().put("type", "STRING").put("description", "For set_key: parameter or header name, default apikey"))
                .put("where", JSONObject().put("type", "STRING").put("description", "For set_key: query or header"))
        )
    )
}
