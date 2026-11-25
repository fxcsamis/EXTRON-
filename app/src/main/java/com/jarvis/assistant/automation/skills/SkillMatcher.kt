package com.jarvis.assistant.automation.skills

import java.util.Locale

/**
 * Pure Kotlin procedural skill matcher.
 *
 * Matching formula:
 * 1. Exclude stale skills (`skill.stale`), empty action lists, or skills with `confidence < minConfidence` (`0.35f`).
 * 2. When `targetPackage` is specified and a candidate skill declares a `targetPackage`, enforce package compatibility.
 * 3. Compute normalized text similarity using canonicalized token sets + character bigrams:
 *    `similarity = 0.55f * tokenDice + 0.25f * tokenJaccard + 0.20f * bigramJaccard`
 * 4. Accept only candidates with `similarity >= threshold` (`0.55f` default).
 * 5. Rank passing candidates by `combinedRank = similarity * (0.70f + 0.30f * confidence)`.
 */
object SkillMatcher {

    data class MatchCandidate(
        val skill: AutomationSkill,
        val similarity: Float,
        val combinedRank: Float
    )

    private val STOP_WORDS = setOf(
        "the", "a", "an", "on", "in", "at", "to", "for", "of", "and", "with", "by", "from",
        "my", "me", "please", "pls", "arkitak", "architect", "app", "karo", "koro", "kar",
        "do", "kardo", "karna", "hai", "it", "this", "that", "into", "using", "now"
    )

    private val CANONICAL_SYNONYMS = mapOf(
        "launch" to "open",
        "start" to "open",
        "kholo" to "open",
        "khulo" to "open",
        "find" to "search",
        "lookup" to "search",
        "dhundo" to "search",
        "dhoondh" to "search",
        "talaash" to "search",
        "tap" to "click",
        "press" to "click",
        "select" to "click",
        "enter" to "type",
        "write" to "type",
        "likho" to "type",
        "listen" to "play",
        "bajao" to "play",
        "chalao" to "play",
        "song" to "track",
        "music" to "track",
        "msg" to "message",
        "messages" to "message",
        "chat" to "message",
        "chats" to "message",
        "dms" to "message",
        "dm" to "message",
        "likes" to "liked",
        "posts" to "post",
        "reels" to "reel",
        "settings" to "setting",
        "notifications" to "notification",
        "preferences" to "setting",
        "turn" to "toggle",
        "switch" to "toggle",
        "enable" to "on",
        "activate" to "on",
        "disable" to "off",
        "deactivate" to "off"
    )

    fun normalizeGoalText(goal: String): String {
        return tokenizeNormalized(goal).joinToString(" ")
    }

    internal fun tokenizeNormalized(text: String): List<String> {
        val rawTokens = text.lowercase(Locale.ROOT)
            .split(Regex("[^\\p{L}\\p{M}\\p{N}]+"))
            .filter { it.isNotBlank() }
        return rawTokens.mapNotNull { raw ->
            val mapped = CANONICAL_SYNONYMS[raw] ?: raw
            if (mapped in STOP_WORDS || mapped.length < 2) null else mapped
        }
    }

    internal fun packagesCompatible(skillPkg: String, targetPkg: String?): Boolean {
        val t = targetPkg?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (t.isBlank()) return true
        val s = skillPkg.trim().lowercase(Locale.ROOT)
        if (s.isBlank()) return false
        if (s == t) return true
        // Support short alias vs full package (e.g. "spotify" vs "com.spotify.music")
        val shortSkill = s.substringAfterLast('.')
        val shortTarget = t.substringAfterLast('.')
        return s.contains(t) || t.contains(s) || (shortSkill.length >= 3 && shortSkill == shortTarget)
    }

    fun computeSimilarity(queryGoal: String, candidateGoal: String): Float {
        val qNorm = normalizeGoalText(queryGoal)
        val cNorm = normalizeGoalText(candidateGoal)
        if (qNorm.isBlank() || cNorm.isBlank()) return 0f
        if (qNorm == cNorm) return 1f

        val qTokens = qNorm.split(' ').toSet()
        val cTokens = cNorm.split(' ').toSet()
        val intersectionCount = qTokens.intersect(cTokens).size
        val unionCount = qTokens.union(cTokens).size
        if (unionCount == 0) return 0f

        val tokenDice = (2f * intersectionCount) / (qTokens.size + cTokens.size).toFloat()
        val tokenJaccard = intersectionCount.toFloat() / unionCount.toFloat()
        val bigramJaccard = characterBigramJaccard(qNorm, cNorm)

        return (0.55f * tokenDice + 0.25f * tokenJaccard + 0.20f * bigramJaccard).coerceIn(0f, 1f)
    }

    private fun characterBigramJaccard(a: String, b: String): Float {
        val bgA = bigrams(a)
        val bgB = bigrams(b)
        if (bgA.isEmpty() || bgB.isEmpty()) return 0f
        val inter = bgA.intersect(bgB).size
        val union = bgA.union(bgB).size
        return if (union == 0) 0f else inter.toFloat() / union.toFloat()
    }

    private fun bigrams(s: String): Set<String> {
        val compact = s.replace(" ", "")
        if (compact.length < 2) return if (compact.isEmpty()) emptySet() else setOf(compact)
        val out = HashSet<String>(compact.length)
        for (i in 0 until compact.length - 1) {
            out += compact.substring(i, i + 2)
        }
        return out
    }

    fun findBestMatch(
        queryGoal: String,
        targetPackage: String?,
        skills: List<AutomationSkill>,
        threshold: Float = AutomationSkill.DEFAULT_MATCH_THRESHOLD,
        minConfidence: Float = AutomationSkill.MIN_ACTIVE_CONFIDENCE,
        includeStale: Boolean = false
    ): MatchCandidate? {
        if (queryGoal.isBlank() || skills.isEmpty()) return null
        return skills.asSequence()
            .filter { skill ->
                skill.actions.isNotEmpty() &&
                    (includeStale || (!skill.stale && skill.confidence >= minConfidence)) &&
                    packagesCompatible(skill.targetPackage, targetPackage)
            }
            .map { skill ->
                val sim = computeSimilarity(queryGoal, skill.goalDescription)
                val rank = sim * (0.70f + 0.30f * skill.confidence.coerceIn(0f, 1f))
                MatchCandidate(skill = skill, similarity = sim, combinedRank = rank)
            }
            .filter { it.similarity >= threshold }
            .maxWithOrNull(
                compareBy<MatchCandidate> { it.combinedRank }
                    .thenBy { it.skill.successCount }
                    .thenBy { it.skill.updatedAtMs }
            )
    }
}
