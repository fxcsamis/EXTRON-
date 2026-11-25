package com.jarvis.assistant.data.repository

import com.jarvis.assistant.data.model.ChatTurn
import com.jarvis.assistant.data.preferences.AppPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class ChatRepository(private val preferences: AppPreferences) {

    private val _turns = MutableStateFlow<List<ChatTurn>>(emptyList())
    val turns: StateFlow<List<ChatTurn>> = _turns.asStateFlow()

    init {
        _turns.value = preferences.loadChatHistory()
    }

    @Synchronized
    fun addTurn(userText: String, jarvisText: String) {
        val cleanUser = userText.trim()
        val cleanJarvis = jarvisText.trim()

        if (cleanUser.isEmpty() && cleanJarvis.isEmpty()) return

        val safeUser = com.jarvis.assistant.data.memory.MemorySecretScanner.redactSecrets(cleanUser)
        val safeJarvis = com.jarvis.assistant.data.memory.MemorySecretScanner.redactSecrets(cleanJarvis)

        val currentList = _turns.value.toMutableList()

        if (currentList.isNotEmpty()) {
            val last = currentList.last()
            if (last.userTranscript == safeUser && last.jarvisResponse == safeJarvis) {
                return
            }
        }

        val newTurn = ChatTurn(
            userTranscript = safeUser.ifEmpty { "(Audio query)" },
            jarvisResponse = safeJarvis.ifEmpty { "(Audio response)" }
        )

        currentList.add(newTurn)
        if (currentList.size > 100) {
            currentList.removeAt(0)
        }

        _turns.value = currentList
        preferences.saveChatHistory(currentList)
        try {
            com.jarvis.assistant.longmem.LongMemory.appendTurn(com.jarvis.assistant.JarvisApp.instance, newTurn.userTranscript.takeIf { it != "(Audio query)" && it != "Spoken user query" }.orEmpty(), newTurn.jarvisResponse.takeIf { it != "(Audio response)" }.orEmpty(), newTurn.timestamp)
            com.jarvis.assistant.selfimprove.SelfImprove.onTurn(com.jarvis.assistant.JarvisApp.instance, newTurn.userTranscript.takeIf { it != "(Audio query)" && it != "Spoken user query" }.orEmpty(), newTurn.jarvisResponse.takeIf { it != "(Audio response)" }.orEmpty(), newTurn.timestamp)
        } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("ChatRepository", e) }
    }

    @Synchronized
    fun clearHistory() {
        _turns.value = emptyList()
        preferences.clearChatHistory()
    }
}
