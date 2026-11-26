package com.jarvis.assistant.audio.auth

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

enum class VoiceRole {
    PRIMARY_OWNER,
    TRUSTED_SECONDARY,
    UNTRUSTED
}

enum class VoicePermission {
    CONVERSATION,
    BASIC_TOOLS,
    SENSITIVE_SMS,
    SENSITIVE_CALLS,
    SENSITIVE_FILES,
    SENSITIVE_UNLOCK,
    SENSITIVE_REMOTE_BOT,
    PANIC_CONTROL,
    VOICE_AUTH_ADMIN,
    BACKUP_CARD_ADMIN,
    SYSTEM_ADMIN
}

enum class VoiceSecurityLevel {
    GENERAL_CONVERSATION,
    SENSITIVE_OPERATION
}

/**
 * Defines strict RBAC boundaries so future multi-voice / secondary trusted speakers
 * can be added cleanly without ever inheriting owner-critical security powers.
 */
object VoicePermissionPolicy {
    val PRIMARY_OWNER_PERMISSIONS: Set<VoicePermission> = VoicePermission.values().toSet()

    val SECONDARY_MAX_PERMISSIONS: Set<VoicePermission> = setOf(
        VoicePermission.CONVERSATION,
        VoicePermission.BASIC_TOOLS,
        VoicePermission.SENSITIVE_CALLS,
        VoicePermission.SENSITIVE_SMS,
        VoicePermission.SENSITIVE_FILES
    )

    val OWNER_ONLY_PERMISSIONS: Set<VoicePermission> = setOf(
        VoicePermission.SENSITIVE_UNLOCK,
        VoicePermission.SENSITIVE_REMOTE_BOT,
        VoicePermission.PANIC_CONTROL,
        VoicePermission.VOICE_AUTH_ADMIN,
        VoicePermission.BACKUP_CARD_ADMIN,
        VoicePermission.SYSTEM_ADMIN
    )

    fun effectivePermissions(role: VoiceRole, requested: Set<VoicePermission>): Set<VoicePermission> = when (role) {
        VoiceRole.PRIMARY_OWNER -> PRIMARY_OWNER_PERMISSIONS
        VoiceRole.TRUSTED_SECONDARY -> requested.intersect(SECONDARY_MAX_PERMISSIONS)
        VoiceRole.UNTRUSTED -> emptySet()
    }

    fun isAllowed(role: VoiceRole, held: Set<VoicePermission>, required: VoicePermission): Boolean {
        val normalized = effectivePermissions(role, held)
        if (required in OWNER_ONLY_PERMISSIONS && role != VoiceRole.PRIMARY_OWNER) return false
        return required in normalized
    }

    fun permissionForTool(toolName: String): VoicePermission = when (toolName.trim().lowercase(Locale.ROOT)) {
        "send_sms", "read_sms" -> VoicePermission.SENSITIVE_SMS
        "read_call_log", "call_control", "call_assistant" -> VoicePermission.SENSITIVE_CALLS
        "file_manager", "send_file_to_telegram" -> VoicePermission.SENSITIVE_FILES
        "unlock_phone", "unlock_app", "vault_list", "open_vault" -> VoicePermission.SENSITIVE_UNLOCK
        "telegram_remote", "chat_proxy" -> VoicePermission.SENSITIVE_REMOTE_BOT
        "panic_mode" -> VoicePermission.PANIC_CONTROL
        "voice_auth_admin" -> VoicePermission.VOICE_AUTH_ADMIN
        "shizuku", "grant_shizuku_access", "deny_shizuku_access",
        "shizuku_system_control", "shizuku_app_intelligence", "shizuku_permissions_audit",
        "shizuku_hardware_battery", "shizuku_storage_network", "shizuku_diagnostics_ui_media",
        "shizuku_automation", "run_remote_command" -> VoicePermission.SYSTEM_ADMIN
        else -> VoicePermission.BASIC_TOOLS
    }

    val SENSITIVE_TOOLS: Set<String> = setOf(
        "unlock_phone",
        "unlock_app",
        "open_vault",
        "vault_list",
        "send_sms",
        "read_sms",
        "read_call_log",
        "call_control",
        "file_manager",
        "send_file_to_telegram",
        "panic_mode",
        "telegram_remote",
        "shizuku",
        "grant_shizuku_access",
        "deny_shizuku_access",
        "shizuku_system_control",
        "shizuku_app_intelligence",
        "shizuku_permissions_audit",
        "shizuku_hardware_battery",
        "shizuku_storage_network",
        "shizuku_diagnostics_ui_media",
        "shizuku_automation",
        "run_remote_command"
    )

    fun requiresChallengeResponse(toolName: String): Boolean =
        toolName.trim().lowercase(Locale.ROOT) in SENSITIVE_TOOLS
}

data class VoiceIdentityProfile(
    val identityId: String,
    val displayName: String,
    val role: VoiceRole,
    val permissions: Set<VoicePermission>,
    /** Immutable original enrollment centroid — NEVER overwritten by drift adaptation. */
    val anchorEmbedding: FloatArray,
    /** Mutable adapted centroid bounded closely to [anchorEmbedding]. */
    val adaptedEmbedding: FloatArray,
    /** Immutable original enrollment vectors captured during initial training. */
    val enrolledSamples: List<FloatArray>,
    /** Bounded rolling learned vectors acquired strictly from high-confidence live matches. */
    val learnedSamples: List<FloatArray>,
    val calibratedThreshold: Float,
    val deviceIdHash: String,
    val epoch: Long,
    val driftCount: Int = 0,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
) {
    fun allSamples(): List<FloatArray> = enrolledSamples + learnedSamples

    fun toJson(): JSONObject {
        val obj = JSONObject()
            .put("identityId", identityId)
            .put("displayName", displayName)
            .put("role", role.name)
            .put("permissions", JSONArray().apply {
                VoicePermissionPolicy.effectivePermissions(role, permissions).forEach { put(it.name) }
            })
            .put("anchorEmbedding", floatArrayToJson(anchorEmbedding))
            .put("adaptedEmbedding", floatArrayToJson(adaptedEmbedding))
            .put("enrolledSamples", vectorListToJson(enrolledSamples))
            .put("learnedSamples", vectorListToJson(learnedSamples))
            .put("calibratedThreshold", calibratedThreshold.toDouble())
            .put("deviceIdHash", deviceIdHash)
            .put("epoch", epoch)
            .put("driftCount", driftCount)
            .put("createdAt", createdAt)
            .put("updatedAt", updatedAt)
        return obj
    }

    companion object {
        fun fromJson(obj: JSONObject): VoiceIdentityProfile? {
            val id = obj.optString("identityId", "").trim()
            if (id.isEmpty()) return null
            val role = runCatching { VoiceRole.valueOf(obj.optString("role", VoiceRole.UNTRUSTED.name)) }
                .getOrDefault(VoiceRole.UNTRUSTED)
            val permsArr = obj.optJSONArray("permissions") ?: JSONArray()
            val rawPerms = buildSet {
                for (i in 0 until permsArr.length()) {
                    runCatching { VoicePermission.valueOf(permsArr.getString(i)) }.getOrNull()?.let(::add)
                }
            }
            val anchor = jsonToFloatArray(obj.optJSONArray("anchorEmbedding")) ?: return null
            val adapted = jsonToFloatArray(obj.optJSONArray("adaptedEmbedding")) ?: anchor.copyOf()
            val enrolled = jsonToVectorList(obj.optJSONArray("enrolledSamples"))
            val learned = jsonToVectorList(obj.optJSONArray("learnedSamples"))
            return VoiceIdentityProfile(
                identityId = id,
                displayName = obj.optString("displayName", "Owner"),
                role = role,
                permissions = VoicePermissionPolicy.effectivePermissions(role, rawPerms),
                anchorEmbedding = anchor,
                adaptedEmbedding = adapted,
                enrolledSamples = enrolled,
                learnedSamples = learned,
                calibratedThreshold = obj.optDouble("calibratedThreshold", 0.0).toFloat(),
                deviceIdHash = obj.optString("deviceIdHash", ""),
                epoch = obj.optLong("epoch", 1L),
                driftCount = obj.optInt("driftCount", 0),
                createdAt = obj.optLong("createdAt", 0L),
                updatedAt = obj.optLong("updatedAt", 0L)
            )
        }

        internal fun floatArrayToJson(arr: FloatArray): JSONArray =
            JSONArray().apply { for (v in arr) put(v.toDouble()) }

        internal fun jsonToFloatArray(arr: JSONArray?): FloatArray? {
            if (arr == null || arr.length() == 0) return null
            return FloatArray(arr.length()) { i -> arr.optDouble(i, 0.0).toFloat() }
        }

        internal fun vectorListToJson(list: List<FloatArray>): JSONArray =
            JSONArray().apply { list.forEach { put(floatArrayToJson(it)) } }

        internal fun jsonToVectorList(arr: JSONArray?): List<FloatArray> {
            if (arr == null) return emptyList()
            val out = ArrayList<FloatArray>(arr.length())
            for (i in 0 until arr.length()) {
                jsonToFloatArray(arr.optJSONArray(i))?.let(out::add)
            }
            return out
        }
    }
}

data class AuthorizedBackupCard(
    val cardId: String,
    val label: String,
    val pathHint: String,
    val deviceIdHash: String,
    val epoch: Long,
    val registeredAt: Long,
    val cardHmac: String,
    val cardSalt: String = ""
) {
    fun toJson(): JSONObject = JSONObject()
        .put("cardId", cardId)
        .put("label", label)
        .put("pathHint", pathHint)
        .put("deviceIdHash", deviceIdHash)
        .put("epoch", epoch)
        .put("registeredAt", registeredAt)
        .put("cardHmac", cardHmac)
        .put("cardSalt", cardSalt)

    companion object {
        fun fromJson(obj: JSONObject): AuthorizedBackupCard? {
            val cardId = obj.optString("cardId", "").trim()
            if (cardId.isEmpty()) return null
            return AuthorizedBackupCard(
                cardId = cardId,
                label = obj.optString("label", "Authorized SD Card"),
                pathHint = obj.optString("pathHint", ""),
                deviceIdHash = obj.optString("deviceIdHash", ""),
                epoch = obj.optLong("epoch", 1L),
                registeredAt = obj.optLong("registeredAt", 0L),
                cardHmac = obj.optString("cardHmac", ""),
                cardSalt = obj.optString("cardSalt", "")
            )
        }
    }
}

/**
 * Container persisted securely for primary owner plus extensible secondary voices.
 */
data class VoiceIdentityVault(
    val schemaVersion: Int = 3,
    val primaryOwner: VoiceIdentityProfile?,
    val secondaryIdentities: List<VoiceIdentityProfile> = emptyList(),
    val authorizedCards: List<AuthorizedBackupCard> = emptyList(),
    val epoch: Long = 1L,
    val updatedAt: Long = System.currentTimeMillis()
) {
    fun allIdentities(): List<VoiceIdentityProfile> =
        listOfNotNull(primaryOwner) + secondaryIdentities.filter { it.role != VoiceRole.PRIMARY_OWNER }

    fun toJson(): JSONObject = JSONObject()
        .put("schemaVersion", schemaVersion)
        .put("epoch", epoch)
        .put("updatedAt", updatedAt)
        .apply {
            primaryOwner?.let { put("primaryOwner", it.toJson()) }
            put("secondaryIdentities", JSONArray().apply { secondaryIdentities.forEach { put(it.toJson()) } })
            put("authorizedCards", JSONArray().apply { authorizedCards.forEach { put(it.toJson()) } })
        }

    companion object {
        fun fromJson(obj: JSONObject): VoiceIdentityVault {
            val primary = obj.optJSONObject("primaryOwner")?.let { VoiceIdentityProfile.fromJson(it) }
            val secArr = obj.optJSONArray("secondaryIdentities") ?: JSONArray()
            val secondary = ArrayList<VoiceIdentityProfile>(secArr.length())
            for (i in 0 until secArr.length()) {
                secArr.optJSONObject(i)?.let { VoiceIdentityProfile.fromJson(it) }?.let { profile ->
                    // Hard safety guard: restored secondary profiles can never promote themselves to PRIMARY_OWNER
                    val safeRole = if (profile.role == VoiceRole.PRIMARY_OWNER) VoiceRole.TRUSTED_SECONDARY else profile.role
                    secondary.add(
                        profile.copy(
                            role = safeRole,
                            permissions = VoicePermissionPolicy.effectivePermissions(safeRole, profile.permissions)
                        )
                    )
                }
            }
            val cardsArr = obj.optJSONArray("authorizedCards") ?: JSONArray()
            val cards = ArrayList<AuthorizedBackupCard>(cardsArr.length())
            for (i in 0 until cardsArr.length()) {
                cardsArr.optJSONObject(i)?.let { AuthorizedBackupCard.fromJson(it) }?.let(cards::add)
            }
            return VoiceIdentityVault(
                schemaVersion = obj.optInt("schemaVersion", 2),
                primaryOwner = primary,
                secondaryIdentities = secondary,
                authorizedCards = cards,
                epoch = obj.optLong("epoch", 1L),
                updatedAt = obj.optLong("updatedAt", 0L)
            )
        }
    }
}
