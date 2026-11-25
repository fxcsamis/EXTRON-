package com.jarvis.assistant.data.memory

import kotlinx.coroutines.flow.Flow

class MemoryRepository(private val memoryDao: MemoryDao) {

    fun getAllMemoriesFlow(): Flow<List<MemoryEntity>> = memoryDao.getAllMemoriesFlow()

    suspend fun getAllMemories(): List<MemoryEntity> = memoryDao.getAllMemories()

    fun getMemoriesByCategoryFlow(category: String): Flow<List<MemoryEntity>> {
        return if (category == "All") {
            memoryDao.getAllMemoriesFlow()
        } else {
            memoryDao.getMemoriesByCategoryFlow(category)
        }
    }

    fun searchMemoriesFlow(query: String): Flow<List<MemoryEntity>> = memoryDao.searchMemoriesFlow(query)

    suspend fun searchMemories(query: String): List<MemoryEntity> = memoryDao.searchMemories(query)

    suspend fun saveMemory(
        rawText: String,
        category: String = MemoryEntity.CATEGORY_NOTES,
        key: String = "",
        value: String = ""
    ): Long {
        if (MemorySecretScanner.looksLikeSecret(rawText) ||
            MemorySecretScanner.looksLikeSecret(key) ||
            MemorySecretScanner.looksLikeSecret(value)
        ) {
            android.util.Log.w("MemoryRepository", "Blocked secret write to Room memory repository.")
            return -1L
        }
        val calculatedKey = key.ifBlank {
            rawText.take(30).trim()
        }
        val calculatedValue = value.ifBlank { rawText }

        val entity = MemoryEntity(
            category = category,
            key = calculatedKey,
            value = calculatedValue,
            rawText = rawText
        )
        return memoryDao.insertMemory(entity)
    }

    /** Puts a memory back as it was (used when restoring from the SD card). */
    suspend fun importMemory(entity: MemoryEntity): Long {
        if (MemorySecretScanner.looksLikeSecret(entity.rawText) ||
            MemorySecretScanner.looksLikeSecret(entity.key) ||
            MemorySecretScanner.looksLikeSecret(entity.value)
        ) {
            android.util.Log.w("MemoryRepository", "Blocked secret import from SD backup.")
            return -1L
        }
        return memoryDao.insertMemory(entity.copy(id = 0))
    }

    suspend fun updateMemory(memory: MemoryEntity): Boolean {
        if (MemorySecretScanner.looksLikeSecret(memory.rawText) ||
            MemorySecretScanner.looksLikeSecret(memory.key) ||
            MemorySecretScanner.looksLikeSecret(memory.value)
        ) {
            android.util.Log.w("MemoryRepository", "Blocked secret update in Room memory repository.")
            return false
        }
        memoryDao.updateMemory(memory)
        return true
    }

    suspend fun deleteMemoryById(id: Long) {
        memoryDao.deleteMemoryById(id)
    }

    suspend fun deleteMemoriesByKeyword(keyword: String): Int {
        return memoryDao.deleteMemoriesByKeyword(keyword)
    }
}

