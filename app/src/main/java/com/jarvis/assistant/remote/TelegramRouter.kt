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

/** High-level classification for incoming non-command Telegram text messages. */
enum class MessageIntent {
    CHAT,
    AGENT
}

/**
 * Pure, Android-free, network-free classifier deciding whether an incoming Telegram message is
 * plain conversation ([MessageIntent.CHAT]) or requires a phone/screen/device action ([MessageIntent.AGENT]).
 *
 * Runs BEFORE the Offline Mode gate so casual messages never hit offline prompts or wake the device agent.
 */
object TelegramMessageClassifier {

    private val PURE_SMALL_TALK = setOf(
        "hey", "hi", "hello", "yo", "hola", "sup", "whats up", "what's up", "wassup",
        "good morning", "good afternoon", "good evening", "good night", "gm", "gn",
        "how are you", "how r u", "how are u", "how's it going", "hows it going",
        "how you doing", "thanks", "thank you", "thx", "ty", "tysm",
        "ok", "okay", "k", "kk", "okey", "alright", "sure", "cool", "nice", "great", "awesome",
        "lol", "lmao", "rofl", "haha", "hahaha", "hehe", "hmm", "hm", "oh", "ah", "wow",
        "fine", "good", "not bad", "same here", "bye", "goodbye", "see you", "cya",
        "salam", "assalamu alaikum", "wa alaikum assalam",
        "kemon acho", "kemon achen", "ki khobor", "valo achi", "bhalo achi", "valoi",
        "dhonnobad", "accha", "acha", "thik ache", "thk ache",
        "হ্যালো", "হাই", "কেমন আছো", "কেমন আছেন", "কি খবর", "ভালো আছি",
        "ধন্যবাদ", "ওকে", "ঠিক আছে", "আচ্ছা", "বাই"
    )

    private val GREETING_ONLY_PREFIX = Regex(
        "^(?:hey|hi|hello|yo|thanks|thank you|thx|ok|okay|lol|haha|gm|gn|bye)(?:\\s+(?:arkitak|bro|mate|man|friend|there))?$"
    )

    private val DEVICE_DATA_TARGET = Regex(
        "\\b(?:my\\s+screen|on\\s+(?:my\\s+|the\\s+)?screen|on\\s+my\\s+phone|my\\s+notifications?|my\\s+unread|" +
            "my\\s+messages?|my\\s+sms|my\\s+texts?|my\\s+calls?|my\\s+call\\s+log|missed\\s+calls?|" +
            "my\\s+whatsapp|my\\s+contacts?|my\\s+files?|my\\s+battery|my\\s+photos?)\\b"
    )

    private val QUESTION_OR_EXPLANATION_PREFIX = Regex(
        "^(?:what(?:'s|\\s+is|\\s+are|\\s+was|\\s+were|\\s+does|\\s+do|\\s+did)|" +
            "who(?:'s|\\s+is|\\s+are|\\s+was|\\s+were)|" +
            "where(?:'s|\\s+is|\\s+are|\\s+was)|" +
            "when(?:'s|\\s+is|\\s+are|\\s+was|\\s+did)|" +
            "why(?:\\s+is|\\s+are|\\s+do|\\s+does|\\s+did|\\s+am|\\s+were)|" +
            "how(?:\\s+do\\s+i|\\s+can\\s+i|\\s+could\\s+i|\\s+do\\s+you|\\s+to|\\s+does|\\s+did|\\s+is|\\s+are|\\s+were|\\s+old|\\s+much|\\s+many|\\s+far|\\s+long)|" +
            "explain\\b|define\\b|meaning\\s+of\\b|tell\\s+me\\s+(?:a\\s+joke|about|the\\s+meaning|why|what|who|how)|" +
            "do\\s+you\\s+(?:know|like|think|play|have|want|remember))"
    )

    private val POLITE_OR_ADDRESS_PREFIX = Regex(
        "^(?:(?:hey|hi|hello|yo)\\s+)?arkitak[,:]?\\s+|" +
            "^(?:please|pls|plz|kindly)\\s+|" +
            "^(?:can|could|would|will)\\s+you\\s+(?:please\\s+)?|" +
            "^(?:i\\s+need\\s+you\\s+to|i\\s+want\\s+you\\s+to|help\\s+me\\s+to?|tell\\s+arkitak\\s+to)\\s+"
    )

    private val IMPERATIVE_ACTION_START = Regex(
        "^(?:play|pause|resume|open|launch|close|minimize|switch\\s+to|go\\s+to|" +
            "call|dial|send|text|message|dm|email|reply\\s+to|forward|" +
            "turn\\s+on|turn\\s+off|switch\\s+on|switch\\s+off|enable|disable|toggle|" +
            "activate|deactivate|set|change|adjust|increase|decrease|raise|lower|" +
            "mute|unmute|silence|search|google|capture|record|lock|unlock|restart|reboot|" +
            "download|install|uninstall|delete|remove|tap|click|press|scroll|swipe|type|navigate)\\b"
    )

    private val SPLIT_TURN_TOGGLE = Regex("^(?:turn|switch)\\s+.+\\s+(?:on|off)\\b")

    private val ACTION_PHRASE_ANYWHERE = Regex(
        "\\b(?:take\\s+(?:a\\s+)?(?:photo|picture|pic|selfie|video|screenshot)|" +
            "make\\s+(?:a\\s+)?(?:call|phone\\s+call)|" +
            "send\\s+(?:a\\s+)?(?:message|sms|text|email|photo|picture|file)|" +
            "send\\s+\\S+\\s+(?:a\\s+)?(?:message|sms|text)|" +
            "turn\\s+(?:on|off)\\s+\\S+|" +
            "(?:read|check|show|list|inspect|open)\\s+(?:my\\s+)?(?:unread|notifications?|messages?|sms|texts?|calls?|call\\s+log|missed\\s+calls?|battery|screen|files?)|" +
            "(?:lock(?:ed)?|unlock(?:ed)?)\\s+(?:my\\s+)?(?:phone|screen|device|mobile)|(?:phone|screen|device|mobile)\\s+(?:lock(?:ed)?|unlock(?:ed)?)|" +
            "whatsapp\\s+(?:message|call|msg))\\b"
    )

    private val BANGLISH_OR_BANGLA_ACTION = Regex(
        "(?:\\b(?:kholo|chalao|pathao|barao|komao|screenshot\\s+nao|" +
            "(?:call|phone)\\s+(?:koro|kora|kor|koren|korun|dao|din|de|lagao|lagan)|" +
            "(?:msg|message|sms|whatsapp)\\s+(?:koro|kora|kor|dao|pathao)|" +
            "(?:wifi|bluetooth|torch|flashlight|hotspot|data|gps|location|dnd)\\s+(?:on|off)|" +
            "(?:open|close|start|stop|lock|locked|unlock|unlocked|chalu|bondho|bandho|band|search|download|install|uninstall|mute|unmute|restart|reboot)\\s+(?:koro|kora|kor|koren|korun|dao|din|de|nao|nin))\\b|" +
            "খোলো|খুলো|চালাও|পাঠাও|কল\\s*করো|কল\\s*দাও|ফোন\\s*(?:করো|লক\\s*করো)|লক\\s*করো|আনলক\\s*করো|মেসেজ\\s*পাঠাও|স্ক্রিনশট|টর্চ|ওয়াইফাই|ব্লুটুথ|অ্যালার্ম|বাড়াও|কমাও|বন্ধ\\s*করো|চালু\\s*করো|ছবি\\s*তোলো)"
    )

    fun classify(rawText: String): MessageIntent {
        val norm = normalize(rawText)
        if (norm.isEmpty()) return MessageIntent.CHAT

        val noPunct = norm.trimEnd('.', '!', '?', '~', ',', ';', ':').trim()
        if (noPunct in PURE_SMALL_TALK || GREETING_ONLY_PREFIX.matches(noPunct)) {
            return MessageIntent.CHAT
        }

        val body = stripPolitePrefixes(norm)
        val hasDeviceTarget = DEVICE_DATA_TARGET.containsMatchIn(norm)

        // General knowledge / how-to questions ("what's the weather", "how do I turn on wifi") stay CHAT
        // unless the user is explicitly asking about live state on their phone ("what's on my screen").
        if (!hasDeviceTarget && (QUESTION_OR_EXPLANATION_PREFIX.containsMatchIn(norm) || QUESTION_OR_EXPLANATION_PREFIX.containsMatchIn(body))) {
            return MessageIntent.CHAT
        }

        if (IMPERATIVE_ACTION_START.containsMatchIn(body) ||
            SPLIT_TURN_TOGGLE.containsMatchIn(body) ||
            ACTION_PHRASE_ANYWHERE.containsMatchIn(body) ||
            BANGLISH_OR_BANGLA_ACTION.containsMatchIn(norm) ||
            hasDeviceTarget
        ) {
            return MessageIntent.AGENT
        }

        return MessageIntent.CHAT
    }

    private val MESSAGING_OR_SMS_REQUEST = Regex(
        "^(?:send\\s+(?:an?\\s+)?(?:sms|text|message|msg|whatsapp)|text\\s+\\S+|message\\s+\\S+|dm\\s+\\S+|" +
            "read\\s+(?:my\\s+)?(?:sms|texts?|messages?|unread)|check\\s+(?:my\\s+)?(?:sms|messages?|unread|messenger)|" +
            "reply\\s+to\\s+\\S+|sms\\b)|" +
            "\\b(?:send\\s+(?:an?\\s+)?(?:sms|text|message)\\s+to|send\\s+\\S+\\s+(?:an?\\s+)?(?:sms|text|message)|" +
            "whatsapp\\s+(?:message|msg)|(?:sms|msg|message)\\s+(?:koro|pathao|dekho))\\b|" +
            "মেসেজ\\s*পাঠাও|এসএমএস"
    )

    /**
     * Returns true when [rawText] asks for SMS sending/reading or messaging/chat-platform tasks
     * (which belong exclusively to Chat LLM under the strict two-LLM separation).
     */
    fun isMessagingOrSmsRequest(rawText: String): Boolean {
        val norm = normalize(rawText)
        if (norm.isEmpty()) return false
        val body = stripPolitePrefixes(norm)
        return MESSAGING_OR_SMS_REQUEST.containsMatchIn(norm) || MESSAGING_OR_SMS_REQUEST.containsMatchIn(body)
    }

    private fun normalize(raw: String): String {
        var t = raw.trim().lowercase(Locale.ROOT).replace(Regex("\\s+"), " ")
        if (t.startsWith("/")) {
            t = t.removePrefix("/")
            val first = t.substringBefore(' ')
            t = first.substringBefore('@') + t.removePrefix(first)
        }
        return t.trim()
    }

    private fun stripPolitePrefixes(norm: String): String {
        var cur = norm
        repeat(3) {
            val next = POLITE_OR_ADDRESS_PREFIX.replaceFirst(cur, "").trim()
            if (next.isEmpty() || next == cur) return cur
            cur = next
        }
        return cur
    }
}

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
        "send_file_to_telegram",
        "permission_center",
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
