package com.jarvis.assistant.util

/**
 * Reusable fuzzy app-name matcher shared across AppLauncher and ShizukuPermissionManager.
 * Preserves ARKITAK's spoken aliases, ordinal cleanup, and ranked matching priority:
 * 1) SPOKEN_ALIASES exact label
 * 2) SPOKEN_ALIASES contains label
 * 3) exact label match
 * 4) startsWith label match
 * 5) contains label match
 * 6) packageName contains normalized query
 */
object AppNameMatcher {

    val SPOKEN_ALIASES: Map<String, List<String>> = mapOf(
        "google pay" to listOf("gpay", "google pay"),
        "gpay" to listOf("gpay", "google pay"),
        "phone pay" to listOf("phonepe"),
        "phonepay" to listOf("phonepe"),
        "pubg" to listOf("bgmi", "pubg mobile", "pubg"),
        "pubg mobile" to listOf("bgmi", "pubg mobile", "pubg"),
        "free fire" to listOf("free fire max", "free fire"),
        "ff" to listOf("free fire max", "free fire"),
        "insta" to listOf("instagram"),
        "whats app" to listOf("whatsapp"),
        "snap chat" to listOf("snapchat"),
        "snap" to listOf("snapchat"),
        "fb" to listOf("facebook"),
        "yt" to listOf("youtube"),
        "photos" to listOf("photos", "google photos"),
        "google photos" to listOf("photos", "google photos"),
        "google photo" to listOf("photos", "google photos"),
        "photo" to listOf("photos", "google photos"),
        "chatgpt" to listOf("chatgpt", "chat gpt"),
        "chat gpt" to listOf("chatgpt", "chat gpt"),
        "gemini" to listOf("gemini", "google gemini"),
        "google gemini" to listOf("gemini", "google gemini"),
        "bard" to listOf("gemini", "google gemini"),
        "termux" to listOf("termux", "termius"),
        "mt manager" to listOf("mt manager", "mt"),
        "sd maid" to listOf("sd maid se", "sd maid"),
        "hail" to listOf("hail"),
        "app ops" to listOf("app ops", "appops")
    )

    private val ORDINAL_REGEX = Regex("\\b(1|2|first|second|1st|2nd|dual|clone)\\b")

    fun normalizeQuery(spokenName: String): Pair<String, String> {
        val rawQuery = spokenName.trim().lowercase()
        if (rawQuery.isEmpty()) return "" to ""
        val cleanQuery = rawQuery
            .replace(ORDINAL_REGEX, "")
            .replace(Regex("\\s+"), " ")
            .trim()
            .ifEmpty { rawQuery }
        return rawQuery to cleanQuery
    }

    fun <T> match(
        spokenName: String,
        items: List<T>,
        labelOf: (T) -> String,
        packageOf: (T) -> String
    ): List<T> {
        val (rawQuery, cleanQuery) = normalizeQuery(spokenName)
        if (rawQuery.isEmpty() || items.isEmpty()) return emptyList()

        SPOKEN_ALIASES[cleanQuery]?.let { candidates ->
            for (candidate in candidates) {
                val hit = items.filter { labelOf(it).lowercase() == candidate }
                if (hit.isNotEmpty()) return hit
            }
            for (candidate in candidates) {
                val hit = items.filter { labelOf(it).lowercase().contains(candidate) }
                if (hit.isNotEmpty()) return hit
            }
        }

        val exactMatches = items.filter { labelOf(it).lowercase() == cleanQuery }
        if (exactMatches.isNotEmpty()) return exactMatches

        val startsWithMatches = items.filter { labelOf(it).lowercase().startsWith(cleanQuery) }
        if (startsWithMatches.isNotEmpty()) return startsWithMatches

        val containsMatches = items.filter { labelOf(it).lowercase().contains(cleanQuery) }
        if (containsMatches.isNotEmpty()) return containsMatches

        val compactQuery = cleanQuery.replace(" ", "")
        val pkgMatches = items.filter { packageOf(it).lowercase().contains(compactQuery) }
        if (pkgMatches.isNotEmpty()) return pkgMatches

        if (cleanQuery != rawQuery) {
            val rawExact = items.filter { labelOf(it).lowercase() == rawQuery }
            if (rawExact.isNotEmpty()) return rawExact

            val rawContains = items.filter { labelOf(it).lowercase().contains(rawQuery) }
            if (rawContains.isNotEmpty()) return rawContains
        }

        return emptyList()
    }
}
