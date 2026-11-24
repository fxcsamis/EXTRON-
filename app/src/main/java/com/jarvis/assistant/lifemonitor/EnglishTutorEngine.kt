package com.jarvis.assistant.lifemonitor

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Pure Room-backed Progress Store & Session Context Tool for 3:00 PM English Coaching.
 *
 * ZERO hardcoded word banks, ZERO hardcoded grammar rules, ZERO canned lessons:
 * ARKITAK's live AI brain dynamically selects words, explains Bangla meanings & pronunciation,
 * evaluates the user's spoken/written sentences, conducts quizzes, and logs mastery here.
 */
object EnglishTutorEngine {

    /**
     * Returns factual Room learning history (previously learned words to avoid repeats,
     * yesterday's words due for revision, weak words needing reinforcement, and accuracy stats)
     * so ARKITAK itself can design today's fresh 5-10 word lesson dynamically.
     */
    suspend fun getSessionContext(
        ctx: Context,
        requestedCount: Int = 6,
        nowMs: Long = System.currentTimeMillis()
    ): JSONObject {
        val app = ctx.applicationContext
        val db = LifeMonitorDatabase.getInstance(app)
        val today = LifeMonitorPreferences.dateKey(nowMs)
        val count = requestedCount.coerceIn(5, 10)

        val allWords = db.englishWordDao().getAll()
        val todayWords = allWords.filter { it.learnedDateKey == today }
        val dueRevisionWords = allWords
            .filter { it.learnedDateKey != today && it.masteryLevel < 5 }
            .sortedWith(compareBy<EnglishWordProgressEntity> { it.masteryLevel }.thenBy { it.lastReviewedAtMs })
            .take(5)

        val learnedHistoryArr = JSONArray().apply {
            allWords.take(40).forEach { put(it.word) }
        }
        val todayArr = JSONArray().apply {
            todayWords.forEach { w ->
                put(wordToJson(w))
            }
        }
        val revisionArr = JSONArray().apply {
            dueRevisionWords.forEach { w ->
                put(wordToJson(w))
            }
        }

        val stats = getProgressReport(app)
        return JSONObject().apply {
            put("success", true)
            put("dateKey", today)
            put("requestedWordCount", count)
            put("alreadyTaughtTodayCount", todayWords.size)
            put("todayWords", todayArr)
            put("dueRevisionWords", revisionArr)
            put("previouslyLearnedWords", learnedHistoryArr)
            put("stats", stats)
            put(
                "summary",
                "Room history loaded (${allWords.size} total words tracked, ${todayWords.size} today, ${dueRevisionWords.size} due for revision). AI brain should choose fresh words not in previouslyLearnedWords."
            )
        }
    }

    /**
     * Persists vocabulary words that ARKITAK dynamically taught in the live conversation.
     */
    suspend fun recordTaughtWords(
        ctx: Context,
        wordsArray: JSONArray,
        nowMs: Long = System.currentTimeMillis()
    ): JSONObject {
        val app = ctx.applicationContext
        val db = LifeMonitorDatabase.getInstance(app)
        val today = LifeMonitorPreferences.dateKey(nowMs)
        val saved = mutableListOf<String>()

        for (i in 0 until wordsArray.length()) {
            val item = wordsArray.optJSONObject(i) ?: continue
            val word = item.optString("word").trim()
            if (word.isEmpty()) continue
            val existing = db.englishWordDao().getByWord(word)
            val entity = EnglishWordProgressEntity(
                word = word,
                bengaliMeaning = item.optString("bengali_meaning", existing?.bengaliMeaning.orEmpty()).trim(),
                pronunciationBn = item.optString("pronunciation_bn", existing?.pronunciationBn.orEmpty()).trim(),
                exampleSentence = item.optString("example", existing?.exampleSentence.orEmpty()).trim(),
                exampleMeaningBn = item.optString("example_meaning_bn", existing?.exampleMeaningBn.orEmpty()).trim(),
                learnedDateKey = existing?.learnedDateKey?.ifBlank { today } ?: today,
                reviewedCount = (existing?.reviewedCount ?: 0) + 1,
                quizCorrectCount = existing?.quizCorrectCount ?: 0,
                quizAttemptCount = existing?.quizAttemptCount ?: 0,
                lastReviewedAtMs = nowMs,
                masteryLevel = existing?.masteryLevel ?: 1
            )
            db.englishWordDao().upsert(entity)
            saved += word
        }

        if (saved.isNotEmpty()) {
            db.disciplineEventDao().insert(
                DisciplineEventEntity(
                    timestampMs = nowMs,
                    dateKey = today,
                    eventType = "ENGLISH_SESSION",
                    title = "English Words Logged",
                    details = "Logged ${saved.size} taught word(s): ${saved.joinToString(", ")}"
                )
            )
        }

        return JSONObject()
            .put("success", saved.isNotEmpty())
            .put("savedCount", saved.size)
            .put("savedWords", JSONArray(saved))
            .put("summary", if (saved.isNotEmpty()) "Saved ${saved.size} word(s) to Room." else "No valid words supplied to save.")
    }

    /**
     * Records the outcome of ARKITAK's evaluation of a user's practice sentence or quiz answer.
     */
    suspend fun recordPracticeResult(
        ctx: Context,
        word: String,
        isCorrect: Boolean,
        note: String = "",
        bengaliMeaning: String = "",
        pronunciationBn: String = "",
        exampleSentence: String = "",
        exampleMeaningBn: String = "",
        nowMs: Long = System.currentTimeMillis()
    ): JSONObject {
        val app = ctx.applicationContext
        val cleanWord = word.trim()
        if (cleanWord.isEmpty()) {
            return JSONObject().put("success", false).put("summary", "Missing target word.")
        }
        val db = LifeMonitorDatabase.getInstance(app)
        val today = LifeMonitorPreferences.dateKey(nowMs)
        val existing = db.englishWordDao().getByWord(cleanWord)

        val currentMastery = existing?.masteryLevel ?: 1
        val nextMastery = if (isCorrect) (currentMastery + 1).coerceAtMost(5) else (currentMastery - 1).coerceAtLeast(1)

        val updated = EnglishWordProgressEntity(
            word = existing?.word ?: cleanWord,
            bengaliMeaning = bengaliMeaning.ifBlank { existing?.bengaliMeaning.orEmpty() },
            pronunciationBn = pronunciationBn.ifBlank { existing?.pronunciationBn.orEmpty() },
            exampleSentence = exampleSentence.ifBlank { existing?.exampleSentence.orEmpty() },
            exampleMeaningBn = exampleMeaningBn.ifBlank { existing?.exampleMeaningBn.orEmpty() },
            learnedDateKey = existing?.learnedDateKey?.ifBlank { today } ?: today,
            reviewedCount = (existing?.reviewedCount ?: 0) + 1,
            quizCorrectCount = (existing?.quizCorrectCount ?: 0) + if (isCorrect) 1 else 0,
            quizAttemptCount = (existing?.quizAttemptCount ?: 0) + 1,
            lastReviewedAtMs = nowMs,
            masteryLevel = nextMastery
        )
        db.englishWordDao().upsert(updated)

        if (note.isNotBlank()) {
            db.disciplineEventDao().insert(
                DisciplineEventEntity(
                    timestampMs = nowMs,
                    dateKey = today,
                    eventType = "ENGLISH_PRACTICE",
                    title = "Practice: $cleanWord (${if (isCorrect) "PASS" else "NEEDS_REVIEW"})",
                    details = note
                )
            )
        }

        return JSONObject()
            .put("success", true)
            .put("word", updated.word)
            .put("correct", isCorrect)
            .put("masteryLevel", updated.masteryLevel)
            .put("quizAttempts", updated.quizAttemptCount)
            .put("quizCorrect", updated.quizCorrectCount)
            .put("summary", "Recorded practice for '${updated.word}' (mastery ${updated.masteryLevel}/5).")
    }

    suspend fun getProgressReport(ctx: Context): JSONObject {
        val all = LifeMonitorDatabase.getInstance(ctx.applicationContext).englishWordDao().getAll()
        val total = all.size
        val mastered = all.count { it.masteryLevel >= 3 }
        val attempts = all.sumOf { it.quizAttemptCount }
        val correct = all.sumOf { it.quizCorrectCount }
        val accuracy = if (attempts == 0) 0 else ((correct * 100) / attempts)
        val daysActive = all.map { it.learnedDateKey }.distinct().size
        val weakWords = JSONArray().apply {
            all.filter { it.masteryLevel <= 2 }.take(6).forEach { put(it.word) }
        }
        val recentArr = JSONArray().apply {
            all.take(10).forEach { put(wordToJson(it)) }
        }
        return JSONObject().apply {
            put("success", true)
            put("totalWordsLearned", total)
            put("masteredWords", mastered)
            put("activeLearningDays", daysActive)
            put("quizAttempts", attempts)
            put("quizCorrect", correct)
            put("quizAccuracyPercent", accuracy)
            put("weakWords", weakWords)
            put("recentWords", recentArr)
            put("summary", "Words tracked: $total | Mastered: $mastered | Active days: $daysActive | Accuracy: $accuracy%")
        }
    }

    private fun wordToJson(w: EnglishWordProgressEntity): JSONObject = JSONObject().apply {
        put("word", w.word)
        put("bengaliMeaning", w.bengaliMeaning)
        put("pronunciationBn", w.pronunciationBn)
        put("exampleSentence", w.exampleSentence)
        put("exampleMeaningBn", w.exampleMeaningBn)
        put("learnedDateKey", w.learnedDateKey)
        put("masteryLevel", w.masteryLevel)
        put("quizAttempts", w.quizAttemptCount)
        put("quizCorrect", w.quizCorrectCount)
    }
}
