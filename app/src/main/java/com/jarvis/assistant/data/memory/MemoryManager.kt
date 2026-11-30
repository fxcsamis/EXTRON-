package com.jarvis.assistant.data.memory

import android.util.Log
import com.jarvis.assistant.data.model.ChatTurn
import com.jarvis.assistant.data.preferences.AppPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.Locale

class MemoryManager(
    private val repository: MemoryRepository,
    private val preferences: AppPreferences,
    private val chatRepository: com.jarvis.assistant.data.repository.ChatRepository,
    private val scope: CoroutineScope
) {
    companion object {
        private const val TAG = "MemoryManager"
        private const val MAX_SHORT_TERM_TURNS = 30
    }

    // --- Short-Term Memory (Preloaded with persistent history) ---
    private val _shortTermHistory = MutableStateFlow<List<ChatTurn>>(emptyList())
    val shortTermHistory: StateFlow<List<ChatTurn>> = _shortTermHistory.asStateFlow()
    private val shortTermSummary = StringBuilder()

    @Volatile
    private var cachedRoomFavSong: String = ""

    init {
        purgeInheritedDefaults()
        // Preload recent persistent chat turns so memory is continuous across app restarts
        scope.launch(Dispatchers.IO) {
            val savedTurns = chatRepository.turns.value
            _shortTermHistory.value = savedTurns.takeLast(MAX_SHORT_TERM_TURNS)
            Log.i(TAG, "Preloaded ${_shortTermHistory.value.size} persistent turns into active memory.")
        }
        // Keep Room-backed preferences (like favorite song / birthday) in sync across updates, manual edits, and SD restores
        scope.launch(Dispatchers.IO) {
            try {
                repository.getAllMemoriesFlow().collect { all ->
                    syncDerivedPreferencesFromMemories(all)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Memory sync observer stopped: ${e.message}")
            }
        }
    }

    private fun syncDerivedPreferencesFromMemories(all: List<MemoryEntity>) {
        val extractedSong = extractFavoriteSongFromList(all)
        if (!extractedSong.isNullOrBlank()) {
            cachedRoomFavSong = extractedSong
            if (preferences.favoriteSong.isBlank()) {
                preferences.favoriteSong = extractedSong
            }
        }
        if (preferences.userBirthday.isBlank()) {
            val bdayMem = all.firstOrNull {
                it.key.equals("user_birthday", ignoreCase = true) ||
                    it.rawText.contains("birthday is", ignoreCase = true)
            }
            val bdayVal = bdayMem?.value
                ?.replace(Regex("(?i)^user'?s\\s+birthday\\s+is\\s+"), "")
                ?.trim()
                ?.trimEnd('.')
                .orEmpty()
            if (bdayVal.isNotBlank() && !bdayVal.equals("birthday", ignoreCase = true)) {
                preferences.userBirthday = bdayVal
            }
        }
    }

    /** Once: removes the favorite song ("Tadipaar") and sample data that came with the original open-source project. */
    private fun purgeInheritedDefaults() {
        try {
            val ctx = com.jarvis.assistant.JarvisApp.instance.applicationContext
            val flags = ctx.getSharedPreferences("arkitak_migrations", android.content.Context.MODE_PRIVATE)
            if (flags.getBoolean("inherited_defaults_purged", false)) return
            if (preferences.favoriteSong.equals("Tadipaar", ignoreCase = true)) preferences.favoriteSong = ""
            scope.launch(Dispatchers.IO) {
                try { repository.deleteMemoriesByKeyword("Tadipaar") } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("MemoryManager", e) }
                flags.edit().putBoolean("inherited_defaults_purged", true).apply()
            }
        } catch (e: Exception) {
            Log.w(TAG, "default purge skipped: ${e.message}")
        }
    }

    fun addShortTermTurn(userText: String, jarvisText: String) {
        val cleanUser = userText.trim()
        val cleanJarvis = jarvisText.trim()
        if (cleanUser.isEmpty() && cleanJarvis.isEmpty()) return

        val current = _shortTermHistory.value.toMutableList()
        val turn = ChatTurn(
            userTranscript = cleanUser,
            jarvisResponse = cleanJarvis
        )
        current.add(turn)

        if (current.size > MAX_SHORT_TERM_TURNS) {
            val pruned = current.removeAt(0)
            if (shortTermSummary.length < 800) {
                shortTermSummary.append("${pruned.userTranscript} -> ${pruned.jarvisResponse}; ")
            }
        }
        _shortTermHistory.value = current

        try {
            val ctx = com.jarvis.assistant.JarvisApp.instance.applicationContext
            com.jarvis.assistant.data.preferences.CommanderProfile.recordTopicThread(ctx, cleanUser, cleanJarvis)
        } catch (_: Exception) {
        }

        // Trigger automatic semantic extraction on user input
        learnPreferencesFromConversation(cleanUser)
    }

    private fun explicitOwnerLabelOrNull(): String? = try {
        val ctx = com.jarvis.assistant.JarvisApp.instance.applicationContext
        if (com.jarvis.assistant.data.preferences.CommanderProfile.isExplicitTitle(ctx)) {
            com.jarvis.assistant.data.preferences.CommanderProfile.effectiveTitle(ctx, preferences.userName)
        } else null
    } catch (_: Exception) {
        null
    }

    private fun optionalTagSuffix(): String = explicitOwnerLabelOrNull()?.let { ", $it" }.orEmpty()

    // --- Long-Term Memory (Persistent in SQLite Room Database) ---

    suspend fun rememberFact(rawInput: String): String {
        val clean = rawInput
            .replace(Regex("(?i)^(hey (?:arkitak|architect)|(?:arkitak|architect)|please)?\\s*(remember that|remember to|remember|yaad rakhna ki|yaad rakhna)\\s*"), "")
            .trim()

        if (clean.isBlank()) {
            return "I didn't catch what you'd like me to remember${optionalTagSuffix()}."
        }

        if (MemorySecretScanner.looksLikeSecret(clean)) {
            Log.w(TAG, "Refused to store secret-like content in rememberFact.")
            return "Security notice: passwords, PINs, API keys, card numbers, and government IDs are never saved to memory${optionalTagSuffix()}. Store sensitive credentials in the Vault instead."
        }

        learnPreferencesFromConversation(clean)

        val lower = clean.lowercase(Locale.ROOT)
        val category = when {
            lower.contains("favorite") || lower.contains("prefer") || lower.contains("like") || lower.contains("song") || lower.contains("music") || lower.contains("app") || lower.contains("pasand") ->
                MemoryEntity.CATEGORY_PREFERENCES
            lower.contains("routine") || lower.contains("gym") || lower.contains("work") || lower.contains("wake up") || lower.contains("sleep") || lower.contains("at ") || lower.contains("pm") || lower.contains("am") ->
                MemoryEntity.CATEGORY_ROUTINES
            lower.contains("name") || lower.contains("birthday") || lower.contains("live in") || lower.contains("age") || lower.contains("i am") || lower.contains("my ") || lower.contains("mera") || lower.contains("meri") ->
                MemoryEntity.CATEGORY_PERSONAL
            lower.contains("call") || lower.contains("contact") || lower.contains("phone") || lower.contains("number") || lower.contains("friend") || lower.contains("brother") || lower.contains("sister") || lower.contains("mom") || lower.contains("dad") || lower.contains("bhai") || lower.contains("dost") ->
                MemoryEntity.CATEGORY_CONTACTS
            else ->
                MemoryEntity.CATEGORY_NOTES
        }

        val key = clean.take(40).trim()
        val rowId = repository.saveMemory(
            rawText = clean,
            category = category,
            key = key,
            value = clean
        )
        if (rowId < 0L) {
            return "Security notice: that looks sensitive and was not saved to memory${optionalTagSuffix()}."
        }
        Log.i(TAG, "Saved long-term memory in category '$category': $clean")
        val response = "Got it${optionalTagSuffix()} — I've saved that to memory: $clean."
        chatRepository.addTurn(clean, response)
        return response
    }

    suspend fun forgetFact(query: String): String {
        val clean = query
            .replace(Regex("(?i)^(hey (?:arkitak|architect)|(?:arkitak|architect)|please)?\\s*(forget that|forget my|forget about|forget|bhool jao)\\s*"), "")
            .trim()

        if (clean.isBlank()) {
            return "Tell me what you'd like me to forget${optionalTagSuffix()}."
        }

        val deletedCount = repository.deleteMemoriesByKeyword(clean)
        val response = if (deletedCount > 0) {
            "Done${optionalTagSuffix()} — I removed $clean from memory."
        } else {
            "I couldn't find any memory matching '$clean'."
        }
        chatRepository.addTurn(clean, response)
        return response
    }

    suspend fun getWhatDoYouRemember(): String {
        val all = repository.getAllMemories()
        if (all.isEmpty()) {
            return "My memory core is clear right now${optionalTagSuffix()}. Share any preferences, plans, or details and I'll keep them."
        }

        val count = all.size
        val topFacts = all.take(6).joinToString(". ") { it.rawText }
        val response = "I have $count saved items in memory${optionalTagSuffix()}, including: $topFacts."
        chatRepository.addTurn("What do you remember about me?", response)
        return response
    }

    // --- Direct Recall Responses ---

    suspend fun getBirthdayResponse(): String {
        val bday = preferences.userBirthday
        if (bday.isNotBlank()) {
            val reply = "Your birthday is $bday."
            chatRepository.addTurn("When is my birthday?", reply)
            return reply
        }
        val memories = repository.searchMemories("birthday")
        val mem = memories.firstOrNull()
        if (mem != null) {
            preferences.userBirthday = mem.value
            val reply = "Your birthday is ${mem.value}."
            chatRepository.addTurn("When is my birthday?", reply)
            return reply
        }
        val notSet = "You haven't told me your birthday yet${optionalTagSuffix()}. Just tell me the date and I'll remember it."
        chatRepository.addTurn("When is my birthday?", notSet)
        return notSet
    }

    fun getFavoriteSongResponse(): String {
        val song = resolveSongQuery("my favorite song")
        val reply = if (song.isBlank()) "I don't know your favorite song yet${optionalTagSuffix()}. Tell me or play a few songs and I'll learn it."
        else "Your favorite song is $song."
        chatRepository.addTurn("What is my favorite song?", reply)
        return reply
    }

    suspend fun getRoutineResponse(): String {
        val allMemories = repository.getAllMemories()
        val routines = allMemories.filter { it.category == MemoryEntity.CATEGORY_ROUTINES }
        if (routines.isNotEmpty()) {
            val summary = routines.joinToString("; ") { it.rawText }
            val reply = "Here is your recorded daily routine${optionalTagSuffix()}: $summary."
            chatRepository.addTurn("What is my routine?", reply)
            return reply
        }
        if (preferences.dailyRoutine.isNotBlank()) {
            val reply = "Your daily routine is: ${preferences.dailyRoutine}."
            chatRepository.addTurn("What is my routine?", reply)
            return reply
        }
        val notSet = "You haven't recorded your routine yet${optionalTagSuffix()}. Share your schedule anytime and I'll keep track of it."
        chatRepository.addTurn("What is my routine?", notSet)
        return notSet
    }

    // --- Automatic Habit & Preference Learning ---

    fun trackSongPlay(rawQuery: String) {
        val clean = rawQuery
            .replace(Regex("(?i)\\s+(song|video|gana|track|music|audio)$"), "")
            .replace(Regex("(?i)^(play|chalao|bajao)\\s+"), "")
            .trim()

        if (clean.isBlank() || isFavoriteSongQuery(clean)) return
        if (MemorySecretScanner.looksLikeSecret(clean)) {
            Log.w(TAG, "Blocked secret-like query in trackSongPlay.")
            return
        }

        val currentFav = preferences.recordSongPlay(clean)
        Log.i(TAG, "Tracked song play: '$clean'. Current top favorite: '$currentFav'")

        scope.launch(Dispatchers.IO) {
            repository.saveMemory(
                rawText = "User played and likes the song $clean",
                category = MemoryEntity.CATEGORY_PREFERENCES,
                key = "song_$clean",
                value = clean
            )
            if (currentFav.equals(clean, ignoreCase = true)) {
                cachedRoomFavSong = clean
                repository.deleteMemoriesByKeyword("favorite_song")
                repository.saveMemory(
                    rawText = "User's favorite song is $clean",
                    category = MemoryEntity.CATEGORY_PREFERENCES,
                    key = "favorite_song",
                    value = clean
                )
            }
        }
    }

    private fun cleanExtractedSongTitle(raw: String): String {
        var s = raw.trim()
        s = s.replace(Regex("(?i)\\s+on\\s+(youtube|spotify|yt\\s*music|gaana|jiosaavn)\\.?$"), "").trim()
        if ((s.startsWith("'") && s.endsWith("'")) || (s.startsWith("\"") && s.endsWith("\""))) {
            s = s.substring(1, s.length - 1).trim()
        }
        return s.trim().trimEnd('.', ',').trim()
    }

    internal fun extractSongFromMemory(mem: MemoryEntity): String? {
        val raw = mem.rawText.trim()
        val key = mem.key.trim()
        if (raw.contains("Tadipaar", true) || mem.value.contains("Tadipaar", true)) return null

        val explicitMatch = Regex(
            "(?i)(?:user'?s\\s+|my\\s+)?fav[ou]{0,2}r[aiou]{1,3}t[e]?\\s+(?:song|music|track|gana|gaan)\\s*(?:is|:)\\s*['\"]?(.+?)['\"]?(?:\\s+on\\s+(?:youtube|spotify|yt\\s*music))?[.!]?$"
        ).find(raw)
        if (explicitMatch != null) {
            val cleaned = cleanExtractedSongTitle(explicitMatch.groupValues[1])
            if (cleaned.length >= 2) return cleaned
        }

        if (key.equals("favorite_song", ignoreCase = true)) {
            val v = cleanExtractedSongTitle(mem.value.ifBlank { raw })
            if (v.length >= 2 && !v.contains("favorite song", ignoreCase = true)) return v
        }

        val likedMatch = Regex("(?i)(?:user\\s+played\\s+and\\s+likes\\s+the\\s+song|user\\s+likes\\s+(?:the\\s+)?song)\\s+['\"]?(.+?)['\"]?[.!]?$").find(raw)
        if (likedMatch != null) {
            val cleaned = cleanExtractedSongTitle(likedMatch.groupValues[1])
            if (cleaned.length >= 2) return cleaned
        }

        if (key.startsWith("song_", ignoreCase = true)) {
            val v = cleanExtractedSongTitle(mem.value.ifBlank { key.removePrefix("song_") })
            if (v.length >= 2) return v
        }
        return null
    }

    internal fun extractFavoriteSongFromList(all: List<MemoryEntity>): String? {
        // Explicit favorite entries win over general "played and likes" entries; list is already newest-first from DAO.
        val sorted = all.sortedByDescending { it.timestamp }
        for (mem in sorted) {
            val isExplicitFav = mem.key.equals("favorite_song", ignoreCase = true) ||
                Regex("(?i)fav[ou]{0,2}r[aiou]{1,3}t[e]?\\s+(?:song|music|track|gana|gaan)").containsMatchIn(mem.rawText)
            if (isExplicitFav) {
                extractSongFromMemory(mem)?.let { return it }
            }
        }
        for (mem in sorted) {
            if (mem.key.startsWith("song_", ignoreCase = true) ||
                mem.rawText.contains("likes the song", ignoreCase = true)
            ) {
                extractSongFromMemory(mem)?.let { return it }
            }
        }
        return null
    }

    internal fun isFavoriteSongQuery(rawQuery: String): Boolean {
        val clean = rawQuery.lowercase(Locale.ROOT)
            .replace(Regex("[?!.,\"']+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (clean.isBlank()) return false
        val exactSet = setOf(
            "my favorite song", "my favourite song", "my favroit song", "my fav song", "my favrt song",
            "favorite song", "favourite song", "favroit song", "fav song",
            "my song", "my favorite", "my favourite", "something i like", "a song i like",
            "mera favorite gana", "mera favourite gana", "mera favorite song", "mera favourite song",
            "mera pasandida gana", "pasandida gana",
            "amar favorite song", "amar favourite song", "amar priyo gaan", "amar pochonder gaan", "priyo gaan"
        )
        if (clean in exactSet) return true
        return Regex(
            "^(?:play|chalao|bajao|sunao|what is|which is|tell me|bol|bolo)?\\s*(?:my|amar|mera)?\\s*(?:fav[ou]{0,2}r[aiou]{1,3}t[e]?|favrt|fav|priyo|pochonder|pasandida)\\s*(?:song|gana|gaan|music|track)$"
        ).matches(clean)
    }

    fun resolveSongQuery(rawQuery: String): String {
        if (!isFavoriteSongQuery(rawQuery)) {
            return rawQuery
        }

        val prefFav = preferences.favoriteSong
        if (prefFav.isNotBlank() && !prefFav.equals("Tadipaar", ignoreCase = true)) {
            return prefFav
        }

        if (cachedRoomFavSong.isNotBlank()) {
            preferences.favoriteSong = cachedRoomFavSong
            return cachedRoomFavSong
        }

        val mostPlayed = preferences.getSongPlayCounts().maxByOrNull { it.value }?.key
        if (!mostPlayed.isNullOrBlank()) {
            return mostPlayed
        }

        // Cross-check Room DB directly (covers reinstalled/imported/SD-restored or manually added Memory Core rows)
        val roomSong = try {
            kotlinx.coroutines.runBlocking(Dispatchers.IO) {
                extractFavoriteSongFromList(repository.getAllMemories())
            }
        } catch (_: Exception) {
            null
        }
        if (!roomSong.isNullOrBlank()) {
            cachedRoomFavSong = roomSong
            preferences.favoriteSong = roomSong
            return roomSong
        }

        // Cross-check LongMemory favorites as secondary fallback
        val longMemSong = try {
            val ctx = com.jarvis.assistant.JarvisApp.instance.applicationContext
            val favs = com.jarvis.assistant.longmem.LongMemory.byCat(ctx, com.jarvis.assistant.longmem.Cat.FAVORITE)
            val hit = favs.firstOrNull {
                it.text.contains("song", ignoreCase = true) ||
                    it.text.contains("gana", ignoreCase = true) ||
                    it.text.contains("gaan", ignoreCase = true) ||
                    it.text.contains("music", ignoreCase = true)
            }
            hit?.let { mem ->
                val m = Regex("(?i)(?:song|music|track|gana|gaan)\\s*(?:is|:)?\\s*['\"]?(.+?)['\"]?(?:\\s+on\\s+youtube)?[.!]?$").find(mem.text)
                cleanExtractedSongTitle(m?.groupValues?.get(1) ?: mem.text)
            }?.takeIf { it.isNotBlank() && !it.contains("Tadipaar", ignoreCase = true) }
        } catch (_: Exception) {
            null
        }
        if (!longMemSong.isNullOrBlank()) {
            cachedRoomFavSong = longMemSong
            preferences.favoriteSong = longMemSong
            return longMemSong
        }

        return ""
    }

    /**
     * Expanded Semantic Learning Engine: Extracts personal facts, preferences, routines,
     * relationships, and knowledge from spoken user conversation in English and Hinglish.
     * Everything learned is immediately committed to Room Database (MemoryRepository).
     */
    fun learnPreferencesFromConversation(userSpeech: String) {
        val clean = userSpeech.trim()
        if (clean.isBlank() || clean.length < 3) return
        if (MemorySecretScanner.looksLikeSecret(clean)) {
            Log.w(TAG, "Skipping preference extraction because input looks like a secret.")
            return
        }

        scope.launch(Dispatchers.IO) {
            val adaptation = try {
                com.jarvis.assistant.data.preferences.CommanderProfile.applyCommanderInstruction(
                    com.jarvis.assistant.JarvisApp.instance.applicationContext, clean
                )
            } catch (_: Exception) {
                null
            }
            val lower = clean.lowercase(Locale.ROOT)

            // 1. EXPLICIT "REMEMBER THAT" / "YAAD RAKHNA" STATEMENTS
            val rememberMatch = Regex("(?i).*(?:remember\\s+that|remember\\s+to|remember|yaad\\s+rakhna\\s+ki|yaad\\s+rakhna)\\s+(.+)$").find(clean)
            if (rememberMatch != null) {
                val fact = rememberMatch.groupValues[1].trim()
                if (fact.length > 3) {
                    repository.saveMemory(
                        rawText = fact,
                        category = MemoryEntity.CATEGORY_NOTES,
                        key = fact.take(30),
                        value = fact
                    )
                    Log.i(TAG, "Learned explicit fact: $fact")
                }
            }

            // 2. USER NAME & IDENTITY
            val isNegativeName = Regex("(?i)\\b(?:don't|do\\s+not|never|not|ar)\\s+(?:call\\s+me|bolo|dako|dakba|dakhba)\\b")
                .containsMatchIn(clean)
            if (adaptation?.changedField == "title" && adaptation.newValue != "flexible") {
                repository.deleteMemoriesByKeyword("User's preferred name is")
                repository.saveMemory(
                    rawText = "User's preferred addressing title is ${adaptation.newValue}",
                    category = MemoryEntity.CATEGORY_PERSONAL,
                    key = "user_name",
                    value = adaptation.newValue
                )
            }
            val nameMatch = if (!isNegativeName) {
                Regex("(?i).*\\b(?:my\\s+name\\s+is|call\\s+me|i\\s+am\\s+called|mera\\s+naam\\s+hai|mera\\s+naam)\\s+([a-zA-Z]+)(?:[.,!]|\\s+\$|\\s+hai)?").find(clean)
            } else null
            if (nameMatch != null) {
                val name = nameMatch.groupValues[1].trim().replaceFirstChar { it.uppercase() }
                if (name.length > 1 && !listOf("arkitak", "architect", "sir", "boss", "you", "who", "not", "just", "only").contains(name.lowercase(Locale.ROOT))) {
                    preferences.userName = name
                    repository.saveMemory(
                        rawText = "User's preferred name is $name",
                        category = MemoryEntity.CATEGORY_PERSONAL,
                        key = "user_name",
                        value = name
                    )
                    Log.i(TAG, "Learned user name: $name")
                }
            }

            // 3. BIRTHDAY EXTRACTION (English & Hinglish)
            val bdayMatch = Regex("(?i).*\\b(?:my\\s+birthday\\s+is|born\\s+on|my\\s+bday\\s+is)\\s+(?:on\\s+)?([a-zA-Z0-9\\s,]+?)(?:[.,!]|\$|\\s+sir|\\s+(?:arkitak|architect))").find(clean)
                ?: Regex("(?i).*\\b(?:mera\\s+)?(?:birthday|bday|janamdin)\\s+(?:hai\\s+)?([a-zA-Z0-9\\s]+?)(?:\\s+ko\\s+hai|\\s+ko|\\s+hai)?\$").find(clean)
                ?: Regex("(?i).*\\b([a-zA-Z0-9\\s]+?)\\s+(?:ko\\s+mera\\s+birthday\\s+hai|mera\\s+birthday\\s+hai).*").find(clean)

            if (bdayMatch != null) {
                var bday = bdayMatch.groupValues[1].trim()
                bday = bday.replace(Regex("(?i)^(on|ko|hai)\\s+"), "")
                    .replace(Regex("(?i)\\s+(ko|hai|sir|(?:arkitak|architect)|please)$"), "")
                    .trim()
                if (bday.isNotBlank() && bday.length >= 3 && !listOf("sir", "arkitak", "architect", "today", "tomorrow", "when").contains(bday.lowercase(Locale.ROOT))) {
                    preferences.userBirthday = bday
                    repository.deleteMemoriesByKeyword("birthday")
                    repository.saveMemory(
                        rawText = "User's birthday is $bday",
                        category = MemoryEntity.CATEGORY_PERSONAL,
                        key = "user_birthday",
                        value = bday
                    )
                    Log.i(TAG, "Learned user's birthday: $bday")
                }
            }

            // 4. USER LOCATION / RESIDENCE
            val locMatch = Regex("(?i).*\\b(?:i\\s+live\\s+in|i\\s+stay\\s+in|my\\s+hometown\\s+is|my\\s+city\\s+is|main\\s+rehta\\s+hoon|mera\\s+ghar\\s+hai)\\s+([a-zA-Z\\s]+?)(?:[.,!]|\$|\\s+me|\\s+mein)").find(clean)
            if (locMatch != null) {
                val loc = locMatch.groupValues[1].trim().replaceFirstChar { it.uppercase() }
                if (loc.isNotBlank() && loc.length > 2 && !listOf("here", "there", "home", "house").contains(loc.lowercase(Locale.ROOT))) {
                    preferences.userLocation = loc
                    repository.saveMemory(
                        rawText = "User lives in $loc",
                        category = MemoryEntity.CATEGORY_PERSONAL,
                        key = "user_location",
                        value = loc
                    )
                    Log.i(TAG, "Learned user location: $loc")
                }
            }

            // 5. USER JOB / PROFESSION
            val jobMatch = Regex("(?i).*\\b(?:i\\s+work\\s+as\\s+(?:a\\s+)?|i\\s+am\\s+a\\s+|my\\s+job\\s+is\\s+(?:a\\s+)?|mera\\s+kaam\\s+hai\\s+)([a-zA-Z\\s]+?)(?:[.,!]|\$|\\s+engineer|\\s+developer|\\s+doctor)").find(clean)
            if (jobMatch != null) {
                val job = jobMatch.groupValues[1].trim()
                if (job.isNotBlank() && job.length > 2 && !listOf("human", "person", "user", "good", "bad").contains(job.lowercase(Locale.ROOT))) {
                    repository.saveMemory(
                        rawText = "User's profession/job is $job",
                        category = MemoryEntity.CATEGORY_PERSONAL,
                        key = "user_profession",
                        value = job
                    )
                    Log.i(TAG, "Learned user profession: $job")
                }
            }

            // 6. FAVORITE SONG LEARNING
            val favSongMatch = Regex("(?i).*\\b(?:my\\s+fav[ou]{0,2}r[aiou]{1,3}t[e]?\\s+song\\s+is|i\\s+love\\s+the\\s+song|mera\\s+favou?rite\\s+gana\\s+hai|mera\\s+pasandida\\s+gana|amar\\s+priyo\\s+(?:gan|gaan))\\s+(.+?)(?:\\s+on\\s+(?:youtube|spotify)|[.,!]|$)").find(clean)
            if (favSongMatch != null) {
                val song = cleanExtractedSongTitle(favSongMatch.groupValues[1])
                if (song.isNotBlank() && song.length > 1) {
                    cachedRoomFavSong = song
                    preferences.favoriteSong = song
                    repository.deleteMemoriesByKeyword("favorite_song")
                    repository.saveMemory(
                        rawText = "User's favorite song is $song",
                        category = MemoryEntity.CATEGORY_PREFERENCES,
                        key = "favorite_song",
                        value = song
                    )
                    Log.i(TAG, "Learned user's favorite song: $song")
                }
            }

            // 7. FAVORITE APP LEARNING
            val appMatch = Regex("(?i).*\\b(?:my\\s+favou?rite\\s+app\\s+is|i\\s+use\\s+)([a-zA-Z0-9\\s]+?)(?:\\s+the\\s+most|\\s+app)?(?:[.,!]|\$)?$").find(clean)
            if (appMatch != null) {
                val app = appMatch.groupValues[1].trim()
                if (app.isNotBlank() && app.length > 2 && !listOf("this", "phone", "internet", "device").contains(app.lowercase(Locale.ROOT))) {
                    preferences.favoriteApp = app
                    repository.saveMemory(
                        rawText = "User's favorite app is $app",
                        category = MemoryEntity.CATEGORY_PREFERENCES,
                        key = "favorite_app",
                        value = app
                    )
                    Log.i(TAG, "Learned user's favorite app: $app")
                }
            }

            // 8. PERSONAL RELATIONSHIPS / CONTACTS
            val contactMatch = Regex("(?i).*\\b([a-zA-Z0-9]+)\\s+is\\s+my\\s+(brother|sister|friend|best\\s+friend|mom|dad|father|mother|cousin|boss|wife|husband)[.,!]?$").find(clean)
                ?: Regex("(?i).*\\b([a-zA-Z0-9]+)\\s+mera\\s+(bhai|dost|yaar|papa|mummy)[.,!]?$").find(clean)
            if (contactMatch != null) {
                val name = contactMatch.groupValues[1].trim().replaceFirstChar { it.uppercase() }
                val relation = contactMatch.groupValues[2].trim()
                if (name.isNotBlank() && name.length > 1 && !listOf("who", "he", "she", "this", "that", "it").contains(name.lowercase(Locale.ROOT))) {
                    repository.saveMemory(
                        rawText = "$name is user's $relation",
                        category = MemoryEntity.CATEGORY_CONTACTS,
                        key = "relation_$name",
                        value = relation
                    )
                    Log.i(TAG, "Learned personal relationship: $name is $relation")
                }
            }

            // 9. GENERAL PREFERENCES (e.g. food, vehicles, colors, hobbies)
            val prefMatch = Regex("(?i).*\\b(?:i\\s+love\\s+|i\\s+like\\s+|my\\s+favou?rite\\s+)([a-zA-Z0-9\\s]+?)\\s+(?:is|are)\\s+([a-zA-Z0-9\\s]+?)[.,!]?$").find(clean)
            if (prefMatch != null) {
                val topic = prefMatch.groupValues[1].trim()
                val prefValue = prefMatch.groupValues[2].trim()
                if (topic.isNotBlank() && prefValue.isNotBlank() && topic.length < 25 && prefValue.length < 40) {
                    repository.saveMemory(
                        rawText = "User's favorite $topic is $prefValue",
                        category = MemoryEntity.CATEGORY_PREFERENCES,
                        key = "pref_${topic.take(20)}",
                        value = prefValue
                    )
                    Log.i(TAG, "Learned general preference: $topic -> $prefValue")
                }
            }
        }
    }

    /**
     * Builds the complete prompt context for Gemini Live.
     * Contains:
     * 1. Core Profile
     * 2. All categorized Room database memories (persistent across restarts)
     * 3. Recent 15 conversation turns across sessions (persistent dialogue memory)
     */
    suspend fun getSystemPromptContext(): String {
        try { SdCardMemory.awaitInitialRestore() } catch (_: Exception) {}
        val all = repository.getAllMemories()
        syncDerivedPreferencesFromMemories(all)
        val favSong = extractFavoriteSongFromList(all)
            ?.also {
                cachedRoomFavSong = it
                if (preferences.favoriteSong.isBlank()) preferences.favoriteSong = it
            }
            ?: resolveSongQuery("my favorite song")
        val sb = StringBuilder("\n${com.jarvis.assistant.security.DeveloperInfo.ownerIdentityPromptSection(includeSensitiveDob = true)}\n\n[USER PERSONAL PROFILE & MEMORY CORE - PERMANENT STORAGE]:\n")
        val explicitTitle = explicitOwnerLabelOrNull()
        if (explicitTitle != null) {
            sb.append("- Owner's Requested Title (STRICT LOCK): $explicitTitle — ALWAYS address the owner ONLY as \"$explicitTitle\" (or omit titles), NEVER as 'Sami' or 'Shanto'.\n")
        } else {
            sb.append("- Addressing Style: Flexible, context-aware companion (vary naturally among \"My King\", \"Sir\", \"Boss\", \"Shanto\", \"Sami\", or direct natural speech — never repeat a single fixed label like \"Commander\"; use warm \"তুমি / Tumi\" in Bengali).\n")
        }
        sb.append("- User's Birthday: ${preferences.userBirthday.ifBlank { "${com.jarvis.assistant.security.DeveloperInfo.OWNER_DOB} (${com.jarvis.assistant.security.DeveloperInfo.OWNER_DOB_NUMERIC})" }}\n")
        sb.append("- User's Known Favorite Song: $favSong\n")
        sb.append("- User's Favorite App: ${preferences.favoriteApp.ifBlank { "YouTube" }}\n")
        if (preferences.userLocation.isNotBlank()) {
            sb.append("- User's Location: ${preferences.userLocation}\n")
        }
        if (preferences.userAge.isNotBlank()) {
            sb.append("- User's Age: ${preferences.userAge} years old\n")
        }
        if (preferences.dailyRoutine.isNotBlank()) {
            sb.append("- User's Daily Routine: ${preferences.dailyRoutine}\n")
        }

        if (all.isNotEmpty()) {
            sb.append("\n[ALL PERMANENT MEMORIES FROM DATABASE]:\n")
            val prioritized = all.sortedWith(
                compareBy<MemoryEntity> {
                    when (it.category) {
                        MemoryEntity.CATEGORY_PREFERENCES -> 0
                        MemoryEntity.CATEGORY_PERSONAL -> 1
                        MemoryEntity.CATEGORY_CONTACTS -> 2
                        MemoryEntity.CATEGORY_ROUTINES -> 3
                        else -> 4
                    }
                }.thenByDescending { it.timestamp }
            )
            prioritized.take(100).forEach { mem ->
                sb.append("- [${mem.category}] ${mem.rawText}\n")
            }
        }

        if (shortTermSummary.isNotEmpty()) {
            sb.append("\n[EARLIER SESSION SUMMARY]:\n${shortTermSummary}\n")
        }

        // Persistent Dialogue History across App Restarts
        val recentTurns = chatRepository.turns.value.takeLast(15)
        if (recentTurns.isNotEmpty()) {
            sb.append("\n[PERSISTENT DIALOGUE HISTORY ACROSS APP RESTARTS]:\n")
            sb.append("You remember what was discussed in previous conversations with the owner:\n")
            recentTurns.forEach { turn ->
                val u = turn.userTranscript.trim()
                val j = turn.jarvisResponse.trim()
                if (u.isNotBlank() && j.isNotBlank() && u != "(Audio query)" && j != "(Audio response)") {
                    sb.append("User: \"$u\"\n")
                    sb.append("ARKITAK: \"$j\"\n")
                }
            }
        }

        return sb.toString()
    }
}
