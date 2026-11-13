package com.jarvis.assistant.util

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Finds the real destination page for a spoken website name or topic in the background
 * (no Google results page, no tapping through results), so Chrome can open it directly.
 */
object WebDirectResolver {

    private const val TAG = "WebDirectResolver"
    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    /** Returns the first organic result URL for [query], or null if none could be found. */
    suspend fun firstResultUrl(query: String): String? = withContext(Dispatchers.IO) {
        val q = query.trim()
        if (q.isEmpty()) return@withContext null
        try {
            val url = "https://html.duckduckgo.com/html/?q=" + URLEncoder.encode(q, "UTF-8")
            val req = Request.Builder().url(url).header("User-Agent", USER_AGENT).build()
            client.newCall(req).execute().use { resp ->
                val html = resp.body?.string().orEmpty()
                parseFirstOrganic(html).also { Log.i(TAG, "query='$q' -> $it") }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Direct resolve failed for '$q': ${e.message}")
            null
        }
    }

    internal fun parseFirstOrganic(html: String): String? {
        val tagRegex = Regex("<a\\b[^>]*class=\"[^\"]*result__a[^\"]*\"[^>]*>", RegexOption.IGNORE_CASE)
        val hrefRegex = Regex("href=\"([^\"]+)\"", RegexOption.IGNORE_CASE)
        for (m in tagRegex.findAll(html)) {
            val href = hrefRegex.find(m.value)?.groupValues?.get(1) ?: continue
            val real = decode(href) ?: continue
            if (isAd(real)) continue
            return real
        }
        return null
    }

    private fun decode(href: String): String? {
        val h = href.replace("&amp;", "&")
        val full = if (h.startsWith("//")) "https:$h" else h
        if (full.contains("duckduckgo.com/y.js")) return null
        val uddg = Regex("[?&]uddg=([^&]+)").find(full)?.groupValues?.get(1)
        val target = if (uddg != null) URLDecoder.decode(uddg, "UTF-8") else full
        return if (target.startsWith("http://") || target.startsWith("https://")) target else null
    }

    private fun isAd(url: String): Boolean =
        url.contains("ad_provider") || url.contains("bing.com/aclick") || url.contains("duckduckgo.com/y.js")
}
