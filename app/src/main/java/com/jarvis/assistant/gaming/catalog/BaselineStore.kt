package com.jarvis.assistant.gaming.catalog

import android.content.Context
import org.json.JSONObject

/**
 * Crash-safe persistent store holding captured pre-session baselines so every system tweak
 * applied during Gaming Mode or Command Center can be cleanly rolled back.
 */
class BaselineStore(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun saveBaseline(commandId: String, originalValue: String?) {
        val map = loadAll().toMutableMap()
        if (!map.containsKey(commandId)) {
            map[commandId] = originalValue ?: NULL_SENTINEL
            persist(map)
        }
    }

    fun getBaseline(commandId: String): Pair<Boolean, String?> {
        val map = loadAll()
        if (!map.containsKey(commandId)) return false to null
        val raw = map[commandId]
        return true to (if (raw == NULL_SENTINEL || raw == "null") null else raw)
    }

    fun removeBaseline(commandId: String) {
        val map = loadAll().toMutableMap()
        map.remove(commandId)
        persist(map)
    }

    fun loadAll(): Map<String, String> {
        val raw = prefs.getString(KEY_BASELINES_JSON, null) ?: return emptyMap()
        return try {
            val obj = JSONObject(raw)
            buildMap {
                obj.keys().forEach { k -> put(k, obj.optString(k)) }
            }
        } catch (_: Exception) {
            emptyMap()
        }
    }

    fun capturedIds(): Set<String> = loadAll().keys

    fun clearAll() {
        prefs.edit().remove(KEY_BASELINES_JSON).apply()
    }

    fun recordSessionBackend(backendKey: String) {
        prefs.edit().putString(KEY_APPLIED_BACKEND, backendKey).apply()
    }

    fun getSessionBackend(): String? = prefs.getString(KEY_APPLIED_BACKEND, null)

    fun clearSessionBackend() {
        prefs.edit().remove(KEY_APPLIED_BACKEND).apply()
    }

    private fun persist(map: Map<String, String>) {
        val obj = JSONObject()
        map.forEach { (k, v) -> obj.put(k, v) }
        prefs.edit().putString(KEY_BASELINES_JSON, obj.toString()).apply()
    }

    companion object {
        private const val PREFS_NAME = "arkitak_command_baselines"
        private const val KEY_BASELINES_JSON = "baselines_json"
        private const val KEY_APPLIED_BACKEND = "applied_backend"
        private const val NULL_SENTINEL = "__ARKITAK_NULL__"

        @Volatile
        private var instance: BaselineStore? = null

        fun getInstance(context: Context): BaselineStore =
            instance ?: synchronized(this) {
                instance ?: BaselineStore(context.applicationContext).also { instance = it }
            }
    }
}
