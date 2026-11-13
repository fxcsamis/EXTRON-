package com.jarvis.assistant.remote

import java.util.Locale

/** Voice service operational mode from the perspective of incoming Telegram routing. */
enum class VoiceAppState {
    SLEEP,
    VOICE_ACTIVE,
    SILENT_TASK
}

/** Deterministic routing outcome for a single incoming Telegram update. */
enum class TelegramRouteAction {
    IGNORE_DUPLICATE,
    REJECT_UNALLOWED,
    ANSWER_CHAT,
    RUN_SILENT_AGENT,
    REQUEST_ACCESSIBILITY,
    QUEUE_VOICE_CONFIRMATION,
    QUEUE_WHILE_SILENT_BUSY
}

/**
 * Queued Telegram request waiting for the owner's spoken confirmation during [VoiceAppState.VOICE_ACTIVE].
 */
data class PendingTelegramRequest(
    val id: String,
    val chatId: String,
    val summary: String,
    val text: String,
    val timestamp: Long,
    val expiresAt: Long = timestamp + DEFAULT_TTL_MS
) {
    fun isExpired(nowMs: Long): Boolean = nowMs >= expiresAt

    companion object {
        const val DEFAULT_TTL_MS: Long = 60_000L
    }
}

/** Structured summary returned from an agentic run so ChatLlm can phrase a clean Telegram reply. */
data class RemoteTaskOutcome(
    val success: Boolean,
    val steps: Int,
    val whatChanged: String,
    val errors: String,
    val rawText: String
)

/**
 * Pure, Android-free routing and security primitives for Telegram <-> ARKITAK two-LLM architecture.
 */
object TelegramRouter {

    fun resolveVoiceAppState(
        isSessionOn: Boolean,
        isStandby: Boolean,
        isSilentTaskRunning: Boolean
    ): VoiceAppState = when {
        isSilentTaskRunning -> VoiceAppState.SILENT_TASK
        isSessionOn -> VoiceAppState.VOICE_ACTIVE
        else -> {
            // Covered for clarity: standby, idle, snoozed, stopped all map to SLEEP.
            val _standby = isStandby
            VoiceAppState.SLEEP
        }
    }

    /**
     * Pure routing function (zero Android dependencies) determining how an incoming Telegram request
     * is handled based on voice-app state, sender allowlist, agent requirement, and Accessibility binder state.
     */
    fun routeTelegramRequest(
        state: VoiceAppState,
        senderAllowed: Boolean,
        needsAgent: Boolean,
        accessibilityEnabled: Boolean,
        isDuplicateUpdate: Boolean = false
    ): TelegramRouteAction {
        if (isDuplicateUpdate) return TelegramRouteAction.IGNORE_DUPLICATE
        if (!senderAllowed) return TelegramRouteAction.REJECT_UNALLOWED
        if (!needsAgent) return TelegramRouteAction.ANSWER_CHAT

        return when (state) {
            VoiceAppState.SLEEP -> {
                if (accessibilityEnabled) TelegramRouteAction.RUN_SILENT_AGENT
                else TelegramRouteAction.REQUEST_ACCESSIBILITY
            }
            VoiceAppState.VOICE_ACTIVE -> TelegramRouteAction.QUEUE_VOICE_CONFIRMATION
            VoiceAppState.SILENT_TASK -> TelegramRouteAction.QUEUE_WHILE_SILENT_BUSY
        }
    }

    private val BOT_TOKEN_REGEX = Regex("bot\\d{5,}:[A-Za-z0-9_-]{20,}")

    /** Redacts any Telegram bot token URL fragments before logging or showing errors. */
    fun redactBotToken(raw: String?): String {
        if (raw.isNullOrEmpty()) return ""
        return BOT_TOKEN_REGEX.replace(raw, "bot[REDACTED]")
    }
}

/**
 * Thread-safe bounded LRU deduplicator keyed by Telegram `update_id`.
 */
class UpdateIdDeduper(private val maxEntries: Int = 512) {
    private val seen = LinkedHashSet<Long>()

    @Synchronized
    fun markAndCheckDuplicate(updateId: Long): Boolean {
        if (!seen.add(updateId)) return true
        while (seen.size > maxEntries) {
            val first = seen.iterator().next()
            seen.remove(first)
        }
        return false
    }

    @Synchronized
    fun contains(updateId: Long): Boolean = updateId in seen

    @Synchronized
    fun clear() {
        seen.clear()
    }
}

/**
 * Pure FIFO confirmation queue for Telegram requests arriving while [VoiceAppState.VOICE_ACTIVE],
 * with a hard 60-second expiry.
 */
class PendingTelegramQueue(
    private val ttlMs: Long = PendingTelegramRequest.DEFAULT_TTL_MS,
    private val maxSize: Int = 5
) {
    enum class EnqueueResult { QUEUED, FULL, EXPIRED }

    private val items = ArrayDeque<PendingTelegramRequest>()

    @Synchronized
    fun enqueue(request: PendingTelegramRequest, nowMs: Long = System.currentTimeMillis()): EnqueueResult {
        val normalized = if (request.expiresAt <= request.timestamp) {
            request.copy(expiresAt = request.timestamp + ttlMs)
        } else {
            request
        }
        if (normalized.isExpired(nowMs)) return EnqueueResult.EXPIRED
        if (items.size >= maxSize) return EnqueueResult.FULL
        items.addLast(normalized)
        return EnqueueResult.QUEUED
    }

    @Synchronized
    fun popExpired(nowMs: Long = System.currentTimeMillis()): List<PendingTelegramRequest> {
        if (items.isEmpty()) return emptyList()
        val expired = ArrayList<PendingTelegramRequest>()
        val kept = ArrayDeque<PendingTelegramRequest>()
        for (req in items) {
            if (req.isExpired(nowMs)) expired.add(req) else kept.addLast(req)
        }
        items.clear()
        items.addAll(kept)
        return expired
    }

    @Synchronized
    fun peekHead(nowMs: Long = System.currentTimeMillis()): PendingTelegramRequest? {
        while (items.isNotEmpty() && items.first().isExpired(nowMs)) {
            items.removeFirst()
        }
        return items.firstOrNull()
    }

    @Synchronized
    fun consumeHead(nowMs: Long = System.currentTimeMillis()): PendingTelegramRequest? {
        while (items.isNotEmpty()) {
            val head = items.removeFirst()
            if (!head.isExpired(nowMs)) return head
        }
        return null
    }

    @Synchronized
    fun consumeById(id: String): PendingTelegramRequest? {
        val it = items.iterator()
        while (it.hasNext()) {
            val item = it.next()
            if (item.id == id) {
                it.remove()
                return item
            }
        }
        return null
    }

    @Synchronized
    fun size(): Int = items.size

    @Synchronized
    fun clear(): List<PendingTelegramRequest> = items.toList().also { items.clear() }
}

/**
 * Pure confirmation & sensitive-tool policy for Telegram-originated tasks.
 * Does NOT replace or weaken `strictOwnerOk` on the spoken voice path.
 */
object SensitiveRemoteToolPolicy {

    val SENSITIVE_EXACT = setOf(
        "send_sms",
        "read_sms",
        "read_call_log",
        "add_contact",
        "call_control",
        "file_manager",
        "permission_center"
    )

    val SENSITIVE_PREFIXES = listOf("unlock_", "vault_")

    private val YES_WORDS = setOf(
        "yes", "ya", "yeah", "yep", "ok", "okay", "sure", "confirm", "confirmed", "allow",
        "go ahead", "run it", "do it", "hae", "ha", "haan", "hya", "hyan", "han", "ji",
        "হ্যাঁ", "হা", "হ্যা", "করো", "কর"
    )

    private val NO_WORDS = setOf(
        "no", "na", "nah", "nope", "cancel", "stop", "decline", "reject", "deny", "don't",
        "dont", "mat", "mat karo", "nahi", "না", "নাহ", "বাতিল"
    )

    fun isSensitive(toolName: String): Boolean {
        val clean = toolName.trim().lowercase(Locale.ROOT)
        if (clean in SENSITIVE_EXACT) return true
        return SENSITIVE_PREFIXES.any { clean.startsWith(it) }
    }

    fun isExplicitYes(raw: String): Boolean = parseDecision(raw) == true

    fun isExplicitNo(raw: String): Boolean = parseDecision(raw) == false

    fun parseDecision(raw: String): Boolean? {
        val clean = raw.trim().lowercase(Locale.ROOT)
            .replace(Regex("[.,!?\"']+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (clean.isEmpty()) return null
        if (NO_WORDS.any { clean == it || clean.startsWith("$it ") || clean.endsWith(" $it") }) {
            return false
        }
        if (YES_WORDS.any { clean == it || clean.startsWith("$it ") || clean.endsWith(" $it") }) {
            return true
        }
        return null
    }
}
