package com.jarvis.assistant.automation.tools

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Locale

enum class ToolAvailability {
    AVAILABLE,
    LOCKED_PREREQ,
    NEEDS_PERMISSION,
    NEEDS_ACCESSIBILITY,
    NEEDS_SHIZUKU,
    NEEDS_NETWORK,
    UNAVAILABLE,
    REMOVED
}

enum class ToolRiskLevel {
    LOW,
    MEDIUM,
    HIGH_CONFIRMATION
}

enum class SyncMode {
    FULL_FIRST_SCAN,
    DIFFERENTIAL_UPDATE,
    REUSED_CACHE,
    RECOVERED_CORRUPTED
}

data class ToolParameterSpec(
    val name: String,
    val type: String,
    val required: Boolean,
    val description: String
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("name", name)
        put("type", type)
        put("required", required)
        put("description", description)
    }

    companion object {
        fun fromJson(o: JSONObject): ToolParameterSpec = ToolParameterSpec(
            name = o.optString("name"),
            type = o.optString("type", "STRING"),
            required = o.optBoolean("required", false),
            description = o.optString("description")
        )
    }
}

data class ToolExecutionSpec(
    val toolName: String,
    val invocationFormat: String,
    val parameters: List<ToolParameterSpec> = emptyList()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("toolName", toolName)
        put("invocationFormat", invocationFormat)
        put("parameters", JSONArray().apply { parameters.forEach { put(it.toJson()) } })
    }

    companion object {
        fun fromJson(o: JSONObject?, fallbackName: String): ToolExecutionSpec {
            if (o == null) return ToolExecutionSpec(fallbackName, "$fallbackName()")
            val paramsArr = o.optJSONArray("parameters")
            val params = buildList {
                if (paramsArr != null) {
                    for (i in 0 until paramsArr.length()) {
                        paramsArr.optJSONObject(i)?.let { add(ToolParameterSpec.fromJson(it)) }
                    }
                }
            }
            return ToolExecutionSpec(
                toolName = o.optString("toolName", fallbackName),
                invocationFormat = o.optString("invocationFormat", "$fallbackName()"),
                parameters = params
            )
        }
    }
}

data class ToolPreconditions(
    val requiresUnlockedScreen: Boolean = false,
    val requiresAccessibility: Boolean = false,
    val requiresShizuku: Boolean = false,
    val requiresNetwork: Boolean = false,
    val requiresVaultPin: Boolean = false,
    val fallbackToolId: String? = null
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("requiresUnlockedScreen", requiresUnlockedScreen)
        put("requiresAccessibility", requiresAccessibility)
        put("requiresShizuku", requiresShizuku)
        put("requiresNetwork", requiresNetwork)
        put("requiresVaultPin", requiresVaultPin)
        if (!fallbackToolId.isNullOrBlank()) put("fallbackToolId", fallbackToolId)
    }

    companion object {
        fun fromJson(o: JSONObject?): ToolPreconditions {
            if (o == null) return ToolPreconditions()
            return ToolPreconditions(
                requiresUnlockedScreen = o.optBoolean("requiresUnlockedScreen", false),
                requiresAccessibility = o.optBoolean("requiresAccessibility", false),
                requiresShizuku = o.optBoolean("requiresShizuku", false),
                requiresNetwork = o.optBoolean("requiresNetwork", false),
                requiresVaultPin = o.optBoolean("requiresVaultPin", false),
                fallbackToolId = o.optString("fallbackToolId").takeIf { it.isNotBlank() }
            )
        }
    }
}

data class ToolRegistryEntry(
    val id: String,
    val name: String,
    val category: String,
    val purpose: String,
    val capabilities: List<String>,
    val howToExecute: ToolExecutionSpec,
    val permissions: List<String>,
    val dependencies: List<String>,
    val preconditions: ToolPreconditions,
    val riskLevel: ToolRiskLevel,
    val version: String,
    val toolRevision: Int,
    val schemaHash: String,
    val availabilityStatus: ToolAvailability,
    val availabilityNote: String = "",
    val firstRegisteredAt: Long,
    val lastUpdatedAt: Long,
    val lastVerifiedAt: Long
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("category", category)
        put("purpose", purpose)
        put("capabilities", JSONArray(capabilities))
        put("howToExecute", howToExecute.toJson())
        put("permissions", JSONArray(permissions))
        put("dependencies", JSONArray(dependencies))
        put("preconditions", preconditions.toJson())
        put("riskLevel", riskLevel.name)
        put("version", version)
        put("toolRevision", toolRevision)
        put("schemaHash", schemaHash)
        put("availabilityStatus", availabilityStatus.name)
        put("availabilityNote", availabilityNote)
        put("firstRegisteredAt", firstRegisteredAt)
        put("lastUpdatedAt", lastUpdatedAt)
        put("lastVerifiedAt", lastVerifiedAt)
    }

    companion object {
        fun fromJson(o: JSONObject): ToolRegistryEntry {
            val id = o.optString("id").trim()
            return ToolRegistryEntry(
                id = id,
                name = o.optString("name", id),
                category = o.optString("category", "general"),
                purpose = o.optString("purpose"),
                capabilities = jsonArrayToStrings(o.optJSONArray("capabilities")),
                howToExecute = ToolExecutionSpec.fromJson(o.optJSONObject("howToExecute"), id),
                permissions = jsonArrayToStrings(o.optJSONArray("permissions")),
                dependencies = jsonArrayToStrings(o.optJSONArray("dependencies")),
                preconditions = ToolPreconditions.fromJson(o.optJSONObject("preconditions")),
                riskLevel = parseEnum(o.optString("riskLevel"), ToolRiskLevel.LOW),
                version = o.optString("version", "1"),
                toolRevision = o.optInt("toolRevision", 1),
                schemaHash = o.optString("schemaHash"),
                availabilityStatus = parseEnum(o.optString("availabilityStatus"), ToolAvailability.AVAILABLE),
                availabilityNote = o.optString("availabilityNote"),
                firstRegisteredAt = o.optLong("firstRegisteredAt"),
                lastUpdatedAt = o.optLong("lastUpdatedAt"),
                lastVerifiedAt = o.optLong("lastVerifiedAt")
            )
        }
    }
}

data class RegistryDelta(
    val syncMode: SyncMode,
    val addedIds: List<String> = emptyList(),
    val updatedIds: List<String> = emptyList(),
    val removedIds: List<String> = emptyList(),
    val reusedIds: List<String> = emptyList(),
    val recoveredFromBackup: Boolean = false,
    val recoveredFromCorruption: Boolean = false,
    val restoredFromSdCard: Boolean = false,
    val storagePathsWritten: List<String> = emptyList(),
    val durationMs: Long = 0L
) {
    val totalActive: Int get() = addedIds.size + updatedIds.size + reusedIds.size

    fun toJson(): JSONObject = JSONObject().apply {
        put("syncMode", syncMode.name)
        put("addedCount", addedIds.size)
        put("updatedCount", updatedIds.size)
        put("removedCount", removedIds.size)
        put("reusedCount", reusedIds.size)
        put("addedIds", JSONArray(addedIds))
        put("updatedIds", JSONArray(updatedIds))
        put("removedIds", JSONArray(removedIds))
        put("recoveredFromBackup", recoveredFromBackup)
        put("recoveredFromCorruption", recoveredFromCorruption)
        put("restoredFromSdCard", restoredFromSdCard)
        put("storagePathsWritten", JSONArray(storagePathsWritten))
        put("durationMs", durationMs)
    }
}

data class ToolRegistryDocument(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val appVersionCode: Long = 0L,
    val appVersionName: String = "",
    val createdAt: Long = 0L,
    val lastSyncedAt: Long = 0L,
    val lastSyncMode: SyncMode = SyncMode.FULL_FIRST_SCAN,
    val tools: LinkedHashMap<String, ToolRegistryEntry> = LinkedHashMap(),
    val integritySha256: String = ""
) {
    fun computeIntegrityHash(): String {
        val canonical = canonicalToolsJson(tools).toString()
        return sha256Hex("sv=$schemaVersion|vc=$appVersionCode|vn=$appVersionName|$canonical")
    }

    fun toJson(): JSONObject {
        val hash = integritySha256.ifBlank { computeIntegrityHash() }
        return JSONObject().apply {
            put("app", "ARKITAK")
            put("schemaVersion", schemaVersion)
            put("appVersionCode", appVersionCode)
            put("appVersionName", appVersionName)
            put("createdAt", createdAt)
            put("lastSyncedAt", lastSyncedAt)
            put("lastSyncMode", lastSyncMode.name)
            put("toolCount", tools.size)
            put("integritySha256", hash)
            put("tools", canonicalToolsJson(tools))
        }
    }

    companion object {
        const val CURRENT_SCHEMA_VERSION = 1

        private fun canonicalToolsJson(map: Map<String, ToolRegistryEntry>): JSONArray {
            val arr = JSONArray()
            map.values.sortedBy { it.id.lowercase(Locale.ROOT) }.forEach { arr.put(it.toJson()) }
            return arr
        }

        fun fromJsonStrict(rawText: String): ToolRegistryDocument? {
            if (rawText.isBlank()) return null
            val obj = try { JSONObject(rawText) } catch (_: Exception) { return null }
            val schemaVer = obj.optInt("schemaVersion", -1)
            if (schemaVer != CURRENT_SCHEMA_VERSION) return null
            val declaredHash = obj.optString("integritySha256", "").trim()
            val arr = obj.optJSONArray("tools") ?: return null
            val map = LinkedHashMap<String, ToolRegistryEntry>(arr.length())
            for (i in 0 until arr.length()) {
                val entryObj = arr.optJSONObject(i) ?: return null
                val entry = ToolRegistryEntry.fromJson(entryObj)
                if (entry.id.isBlank() || entry.schemaHash.isBlank()) return null
                map[entry.id] = entry
            }
            val doc = ToolRegistryDocument(
                schemaVersion = schemaVer,
                appVersionCode = obj.optLong("appVersionCode", 0L),
                appVersionName = obj.optString("appVersionName", ""),
                createdAt = obj.optLong("createdAt", 0L),
                lastSyncedAt = obj.optLong("lastSyncedAt", 0L),
                lastSyncMode = parseEnum(obj.optString("lastSyncMode"), SyncMode.FULL_FIRST_SCAN),
                tools = map,
                integritySha256 = declaredHash
            )
            val expectedHash = doc.computeIntegrityHash()
            if (declaredHash.isBlank() || !declaredHash.equals(expectedHash, ignoreCase = true)) {
                return null
            }
            return doc
        }
    }
}

internal fun jsonArrayToStrings(arr: JSONArray?): List<String> {
    if (arr == null) return emptyList()
    return buildList(arr.length()) {
        for (i in 0 until arr.length()) {
            val s = arr.optString(i).trim()
            if (s.isNotEmpty()) add(s)
        }
    }
}

internal inline fun <reified T : Enum<T>> parseEnum(raw: String?, fallback: T): T {
    if (raw.isNullOrBlank()) return fallback
    return try { enumValueOf<T>(raw.trim()) } catch (_: Exception) { fallback }
}

internal fun sha256Hex(input: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
    return buildString(digest.size * 2) {
        for (b in digest) {
            val v = b.toInt() and 0xFF
            if (v < 0x10) append('0')
            append(v.toString(16))
        }
    }
}
