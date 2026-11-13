package com.jarvis.assistant.automation.nickname

import java.util.Locale

/**
 * Text helpers of the nickname finder: understands Bangla script, Banglish and English spellings of the same word
 * ("Barsat", "Barsaat", "বরসাত") and ignores command words ("play koro", "chalao", "amar ... gan ta").
 */
internal object NicknameText {

    private val STOP = setOf(
        "play", "plays", "playing", "chalao", "chalaw", "chalaao", "chalo", "chala", "bajao", "baja", "sunao", "suno", "shunao", "shono",
        "koro", "kor", "kore", "korun", "dao", "din", "de", "do", "den", "ta", "ti", "tar", "tai", "gan", "gaan", "gana", "gane", "gaan", "ganta", "gantar",
        "song", "songs", "music", "audio", "mp3", "track", "my", "amar", "amader", "mera", "meri", "the", "a", "an", "please", "plz", "pls",
        "ekta", "ekti", "ke", "from", "phone", "local", "offline", "sd", "card", "on", "in", "to", "vai", "bhai", "bro", "arkitak", "jarvis",
        "file", "faile", "ei", "oi", "oita", "eita", "shuru", "suru", "start", "open", "khulo", "kholo",
        "গান", "গানটি", "গানটা", "গানের", "চালাও", "চালিয়ে", "চালান", "বাজাও", "শোনাও", "শোনান", "করো", "কর", "দাও", "দিন", "আমার", "আমাকে", "একটা", "একটি",
        "টা", "টি", "মিউজিক", "সং", "অডিও", "প্লে", "ফাইল", "খোলো", "ওই", "এই"
    )
    private val NOISE_FILE_TOKENS = setOf(
        "official", "video", "videos", "audio", "lyrics", "lyrical", "lyric", "hd", "full", "mp3", "mp4", "song", "songs", "remastered", "new", "latest",
        "www", "com", "ytmp3", "savefrom", "x2mate", "y2mate", "download", "free", "kbps", "feat", "ft", "version", "original", "music", "track"
    )

    private val BN = mapOf(
        'অ' to "a", 'আ' to "a", 'ই' to "i", 'ঈ' to "i", 'উ' to "u", 'ঊ' to "u", 'ঋ' to "ri", 'এ' to "e", 'ঐ' to "oi", 'ও' to "o", 'ঔ' to "ou",
        'া' to "a", 'ি' to "i", 'ী' to "i", 'ু' to "u", 'ূ' to "u", 'ৃ' to "ri", 'ে' to "e", 'ৈ' to "oi", 'ো' to "o", 'ৌ' to "ou",
        'ক' to "k", 'খ' to "kh", 'গ' to "g", 'ঘ' to "gh", 'ঙ' to "ng", 'চ' to "ch", 'ছ' to "ch", 'জ' to "j", 'ঝ' to "jh", 'ঞ' to "n",
        'ট' to "t", 'ঠ' to "th", 'ড' to "d", 'ঢ' to "dh", 'ণ' to "n", 'ত' to "t", 'থ' to "th", 'দ' to "d", 'ধ' to "dh", 'ন' to "n",
        'প' to "p", 'ফ' to "f", 'ব' to "b", 'ভ' to "bh", 'ম' to "m", 'য' to "j", 'র' to "r", 'ল' to "l", 'শ' to "sh", 'ষ' to "sh", 'স' to "s", 'হ' to "h",
        '\u09DC' to "r", '\u09DD' to "rh", '\u09DF' to "y", '\u09BC' to "", 'ৎ' to "t", 'ং' to "ng", 'ঃ' to "h", 'ঁ' to "", '্' to "",
        '০' to "0", '১' to "1", '২' to "2", '৩' to "3", '৪' to "4", '৫' to "5", '৬' to "6", '৭' to "7", '৮' to "8", '৯' to "9"
    )

    /** Bangla script -> rough Latin letters; anything else is just lower-cased. */
    fun latin(s: String): String {
        val sb = StringBuilder()
        for (ch in s.lowercase(Locale.ROOT)) sb.append(BN[ch] ?: ch.toString())
        return sb.toString()
    }

    /** Words of a spoken request without the command words, in the user's own script. */
    fun words(raw: String): List<String> =
        raw.lowercase(Locale.ROOT)
            .replace(Regex("\\.(mp3|m4a|wav|ogg|opus|flac|aac|amr|mp4|pdf|docx?|xlsx?|pptx?|txt)\\b"), " ")
            .split(Regex("[^\\p{L}\\p{M}\\p{N}]+"))
            .filter { it.isNotBlank() && it !in STOP && latin(it) !in STOP }

    /** Latin tokens of a request, command words removed. */
    fun tokens(raw: String): List<String> = words(raw).map { latin(it) }.filter { it.isNotBlank() }

    /** Tokens of a file name: extension, separators, quality tags and "official video" noise removed. */
    fun fileTokens(name: String): List<String> {
        val base = name.substringBeforeLast('.', name)
        return latin(base).split(Regex("[^a-z0-9]+"))
            .filter { it.isNotBlank() && it !in NOISE_FILE_TOKENS && !Regex("\\d{2,3}k(bps)?").matches(it) && !Regex("\\d{3,}kbps").matches(it) }
    }

    /** Consonant skeleton: "barsaat" and "barsat" both become "brst". Makes spelling variants equal. */
    fun skeleton(s: String): String {
        var x = latin(s).replace(Regex("[^a-z]"), "")
        for ((a, b) in listOf("sh" to "s", "kh" to "k", "gh" to "g", "th" to "t", "dh" to "d", "bh" to "b", "jh" to "j", "ph" to "f", "ch" to "c", "ck" to "k", "q" to "k", "z" to "j", "x" to "ks", "w" to "v"))
            x = x.replace(a, b)
        x = x.replace(Regex("[aeiouyh]"), "")
        return x.replace(Regex("(.)\\1+"), "$1")
    }

    fun lev(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var prev = IntArray(b.length + 1) { it }
        var cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            cur[0] = i
            for (j in 1..b.length) {
                val c = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = minOf(cur[j - 1] + 1, prev[j] + 1, prev[j - 1] + c)
            }
            val t = prev; prev = cur; cur = t
        }
        return prev[b.length]
    }

    fun ratio(a: String, b: String): Double {
        val m = maxOf(a.length, b.length)
        return if (m == 0) 1.0 else 1.0 - lev(a, b).toDouble() / m
    }

    /** Do two single words mean the same (spelling variants allowed)? */
    fun sameWord(q: String, f: String): Boolean {
        if (q == f) return true
        val sq = skeleton(q); val sf = skeleton(f)
        if (sq.length >= 2 && sq == sf) return true
        if (q.length >= 4 && f.length >= 4 && ratio(q, f) >= 0.8) return true
        if (q.length >= 3 && f.startsWith(q)) return true
        return false
    }

    /** Similarity of a spoken nickname and a saved nickname, 0..1. */
    fun nickScore(q: String, saved: String): Double {
        val a = q.replace(" ", ""); val b = saved.replace(" ", "")
        if (a.isEmpty() || b.isEmpty()) return 0.0
        if (a == b) return 1.0
        var best = ratio(a, b)
        val sa = skeleton(a); val sb = skeleton(b)
        if (sa.length >= 3 && sb.length >= 3) best = maxOf(best, ratio(sa, sb) * 0.93)
        return best
    }
}
