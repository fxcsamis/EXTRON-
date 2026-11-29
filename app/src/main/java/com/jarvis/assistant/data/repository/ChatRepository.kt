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
        val loaded = preferences.loadChatHistory()
        _turns.value = resolveStaleProcessingTurns(loaded)
    }

    private fun resolveStaleProcessingTurns(list: List<ChatTurn>, nowMs: Long = System.currentTimeMillis()): List<ChatTurn> {
        var changed = false
        val updated = list.map { turn ->
            if (turn.resolvedStatus == ChatTurn.STATUS_PROCESSING && nowMs - turn.timestamp > 90_000L) {
                changed = true
                turn.copy(
                    status = ChatTurn.STATUS_FAILED,
                    jarvisResponse = turn.jarvisResponse.ifBlank { "Connection ended before ARKITAK could reply." }
                )
            } else {
                turn
            }
        }
        if (changed) {
            preferences.saveChatHistory(updated)
        }
        return updated
    }

    /**
     * Immediately persists an outgoing user message with [ChatTurn.STATUS_PROCESSING] (yellow tick)
     * so sent messages never vanish on Live reconnect, interruption, or network failure.
     */
    @Synchronized
    fun addPendingUserTurn(userText: String): String? {
        val cleanUser = userText.trim()
        if (cleanUser.isEmpty()) return null
        val safeUser = com.jarvis.assistant.data.memory.MemorySecretScanner.redactSecrets(cleanUser)
        val currentList = _turns.value.toMutableList()
        val newTurn = ChatTurn(
            userTranscript = safeUser,
            jarvisResponse = "",
            timestamp = System.currentTimeMillis(),
            status = ChatTurn.STATUS_PROCESSING
        )
        currentList.add(newTurn)
        if (currentList.size > 100) {
            currentList.removeAt(0)
        }
        _turns.value = currentList
        preferences.saveChatHistory(currentList)
        return newTurn.id
    }

    @Synchronized
    fun completeTurnById(
        turnId: String,
        jarvisText: String,
        status: String = ChatTurn.STATUS_SUCCESS
    ): Boolean {
        val cleanJarvis = jarvisText.trim()
        val safeJarvis = com.jarvis.assistant.data.memory.MemorySecretScanner.redactSecrets(cleanJarvis)
        val currentList = _turns.value.toMutableList()
        val idx = currentList.indexOfFirst { it.id == turnId }
        if (idx < 0) return false

        val existing = currentList[idx]
        val finalResponse = if (status == ChatTurn.STATUS_SUCCESS) {
            safeJarvis.ifEmpty { "(Audio response)" }
        } else {
            safeJarvis.ifEmpty { existing.jarvisResponse }
        }
        val updatedTurn = existing.copy(
            jarvisResponse = finalResponse,
            status = status
        )
        currentList[idx] = updatedTurn
        _turns.value = currentList
        preferences.saveChatHistory(currentList)

        if (status == ChatTurn.STATUS_SUCCESS && finalResponse.isNotBlank()) {
            try {
                val cleanUser = updatedTurn.userTranscript
                    .takeIf { it != "(Audio query)" && it != "Spoken user query" }
                    .orEmpty()
                val cleanReply = updatedTurn.jarvisResponse
                    .takeIf { it != "(Audio response)" }
                    .orEmpty()
                com.jarvis.assistant.longmem.LongMemory.appendTurn(
                    com.jarvis.assistant.JarvisApp.instance,
                    cleanUser,
                    cleanReply,
                    updatedTurn.timestamp
                )
                com.jarvis.assistant.selfimprove.SelfImprove.onTurn(
                    com.jarvis.assistant.JarvisApp.instance,
                    cleanUser,
                    cleanReply,
                    updatedTurn.timestamp
                )
            } catch (e: Exception) {
                com.jarvis.assistant.util.Swallow.log("ChatRepository", e)
            }
        }
        return true
    }

    @Synchronized
    fun markTurnFailed(turnId: String, errorNote: String = ""): Boolean {
        return completeTurnById(
            turnId = turnId,
            jarvisText = errorNote,
            status = ChatTurn.STATUS_FAILED
        )
    }

    @Synchronized
    @JvmOverloads
    fun addTurn(
        userText: String,
        jarvisText: String,
        status: String = ChatTurn.STATUS_SUCCESS
    ) {
        val cleanUser = userText.trim()
        val cleanJarvis = jarvisText.trim()

        if (cleanUser.isEmpty() && cleanJarvis.isEmpty()) return

        val safeUser = com.jarvis.assistant.data.memory.MemorySecretScanner.redactSecrets(cleanUser)
        val safeJarvis = com.jarvis.assistant.data.memory.MemorySecretScanner.redactSecrets(cleanJarvis)

        val currentList = _turns.value.toMutableList()

        if (currentList.isNotEmpty()) {
            val last = currentList.last()
            if (last.userTranscript == safeUser &&
                last.jarvisResponse == safeJarvis &&
                last.resolvedStatus == status
            ) {
                return
            }
        }

        val newTurn = ChatTurn(
            userTranscript = safeUser.ifEmpty { "(Audio query)" },
            jarvisResponse = safeJarvis.ifEmpty { if (status == ChatTurn.STATUS_SUCCESS) "(Audio response)" else "" },
            status = status
        )

        currentList.add(newTurn)
        if (currentList.size > 100) {
            currentList.removeAt(0)
        }

        _turns.value = currentList
        preferences.saveChatHistory(currentList)
        if (status == ChatTurn.STATUS_SUCCESS) {
            try {
                com.jarvis.assistant.longmem.LongMemory.appendTurn(com.jarvis.assistant.JarvisApp.instance, newTurn.userTranscript.takeIf { it != "(Audio query)" && it != "Spoken user query" }.orEmpty(), newTurn.jarvisResponse.takeIf { it != "(Audio response)" }.orEmpty(), newTurn.timestamp)
                com.jarvis.assistant.selfimprove.SelfImprove.onTurn(com.jarvis.assistant.JarvisApp.instance, newTurn.userTranscript.takeIf { it != "(Audio query)" && it != "Spoken user query" }.orEmpty(), newTurn.jarvisResponse.takeIf { it != "(Audio response)" }.orEmpty(), newTurn.timestamp)
            } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("ChatRepository", e) }
        }
    }

    @Synchronized
    fun clearHistory() {
        _turns.value = emptyList()
        preferences.clearChatHistory()
    }
}
