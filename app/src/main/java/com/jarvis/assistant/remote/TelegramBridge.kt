package com.jarvis.assistant.remote

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import android.util.Log
import com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService
import com.jarvis.assistant.chat.ChatLlm
import com.jarvis.assistant.offline.OfflineMode
import com.jarvis.assistant.offline.SleepMode
import com.jarvis.assistant.shizuku.ShizukuGrant
import com.jarvis.assistant.shizuku.ShizukuManager
import com.jarvis.assistant.util.PermissionHelper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Telegram Bot API transport & two-LLM router for ARKITAK:
 * 1. Long-polls Telegram (`getUpdates` for `message` and `callback_query`), deduplicating by `update_id`.
 * 2. Allows task/command execution ONLY from the linked allowlisted owner `chatId`.
 * 3. Keeps casual chat inside [ChatLlm] (never waking the voice app or interrupting a live voice session).
 * 4. Routes delegated device tasks through [TelegramRouter.routeTelegramRequest], handles accessibility
 *    preflight (`YES`/`NO`), per-task sensitive tool `YES`/`NO` confirmations, and live-voice queuing.
 */
object TelegramBridge {

    private const val TAG = "TelegramBridge"
    private const val API = "https://api.telegram.org"
    private const val STATE_PREFS = "arkitak_telegram_bridge"
    private const val K_OFFSET = "update_offset"
    private const val MAX_TEXT = 4000 // Telegram's hard limit is 4096 characters per message

    const val A11Y_PROMPT_TEXT =
        "To do this, ARKITAK needs the Accessibility permission so it can read the screen and tap for you. Reply YES to turn it on, NO to cancel."

    enum class State { STOPPED, STARTING, RUNNING, ERROR }

    enum class ThinkingPhase(val label: String, val emoji: String) {
        THINKING("Thinking", "💭"),
        PROCESSING("Processing", "⚙️"),
        SEARCHING("Searching", "🌐"),
        RESEARCHING("Researching", "📚"),
        SENDING("Sending", "📤"),
        WAITING_CONFIRM("Waiting for confirmation", "⏳")
    }

    data class SendResult(val ok: Boolean, val error: String?, val messageId: Long = 0L)

    private class PendingA11yPrompt(val chatId: String, val task: String, val askedAt: Long)
    private class PendingSensitiveConfirm(
        val id: String,
        val chatId: String,
        val toolName: String,
        val argsSummary: String,
        val deferred: CompletableDeferred<Boolean>,
        val askedAt: Long,
        @Volatile var promptMessageId: Long = 0L
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var job: Job? = null
    @Volatile private var worker: Job? = null

    private val work = Channel<JSONObject>(Channel.UNLIMITED)
    private val deduper = UpdateIdDeduper(maxEntries = 512)
    private val confirmSeq = AtomicLong(1L)

    @Volatile private var state = State.STOPPED
    @Volatile private var detail = "not started"
    @Volatile private var lastPollAt = 0L
    @Volatile private var lastReplyAt = 0L
    @Volatile private var lastSendError: String? = null
    @Volatile private var handled = 0

    private val histories = HashMap<String, MutableList<Pair<String, String>>>()

    private class PendingOnline(val task: String, val remainingAtPause: Long, val askedAt: Long)
    private val pendingOnline = HashMap<String, PendingOnline>()
    private val pendingA11y = ConcurrentHashMap<String, PendingA11yPrompt>()
    private val pendingSensitive = ConcurrentHashMap<String, PendingSensitiveConfirm>()
    private val latestSensitiveByChat = ConcurrentHashMap<String, String>()
    private val recentlyResolvedSensitive = ConcurrentHashMap<String, Pair<Boolean, Long>>()
    private val knownUsernameChatIds = ConcurrentHashMap<String, String>()
    private const val K_KNOWN_USERS = "known_username_chat_ids_json"

    private val YES_WORDS = setOf(
        "yes", "ya", "yeah", "yep", "ok", "okay", "sure", "go", "go online", "online",
        "hae", "ha", "hya", "hyan", "হ্যাঁ", "হা", "হ্যা", "করো", "কর", "অনলাইন"
    )
    private val NO_WORDS = setOf("no", "na", "nah", "nope", "cancel", "না", "নাহ", "বাতিল")
    private val lastStartHint = HashMap<String, Long>()

    internal interface TestTransport {
        fun send(chatId: String, text: String, hasYesNoMarkup: Boolean = false): Long
        fun edit(chatId: String, messageId: Long, text: String, hasYesNoMarkup: Boolean = false)
        fun sendDocument(chatId: String, fileName: String, sizeBytes: Long, caption: String): Long = 0L
    }

    private val DEFAULT_CHAT_RESPONDER: suspend (Context, String, List<Pair<String, String>>) -> ChatLlm.Reply =
        { app, sys, turns -> ChatLlm.chat(app, sys, turns, json = false) }
    private val DEFAULT_DELEGATED_ROUTER: suspend (Context, String, String, String) -> String =
        { app, token, chatId, task -> TelegramAgent.routeDelegatedTask(app, token, chatId, task, allowBackgroundWithoutA11y = true) }

    @Volatile internal var intentClassifier: (String) -> MessageIntent = TelegramMessageClassifier::classify
    @Volatile internal var offlineModeChecker: (Context) -> Boolean = OfflineMode::isOffline
    @Volatile internal var chatLlmResponder: suspend (Context, String, List<Pair<String, String>>) -> ChatLlm.Reply =
        DEFAULT_CHAT_RESPONDER
    @Volatile internal var telegramChatResponder: (suspend (Context, String, List<Pair<String, String>>) -> ChatLlm.TelegramChatOutcome)? = null
    @Volatile internal var delegatedTaskRouter: suspend (Context, String, String, String) -> String =
        DEFAULT_DELEGATED_ROUTER
    @Volatile internal var agentRunnerOnResume: suspend (Context, String) -> String? =
        { app, task -> TelegramAgent.runAgent(app, task) }
    @Volatile internal var testTransport: TestTransport? = null

    internal fun resetTestHooks() {
        intentClassifier = TelegramMessageClassifier::classify
        offlineModeChecker = OfflineMode::isOffline
        chatLlmResponder = DEFAULT_CHAT_RESPONDER
        telegramChatResponder = null
        delegatedTaskRouter = DEFAULT_DELEGATED_ROUTER
        agentRunnerOnResume = { app, task -> TelegramAgent.runAgent(app, task) }
        testTransport = null
        deduper.clear()
        clearPendingConfirmations()
        synchronized(pendingOnline) { pendingOnline.clear() }
        synchronized(histories) { histories.clear() }
        lastStartHint.clear()
        handled = 0
        lastSendError = null
        currentThinking = null
        activeTaskThinking = null
        activeTaskToken = null
        activeTaskChatId = null
        recentlyResolvedSensitive.clear()
        knownUsernameChatIds.clear()
    }

    private val pollHttp by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .callTimeout(60, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }
    private val sendHttp by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(25, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }
    private val uploadHttp by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .callTimeout(150, TimeUnit.SECONDS)
            .build()
    }

    private fun store(ctx: Context) = ctx.applicationContext.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE)

    internal fun recordKnownChatUsername(ctx: Context, rawUsername: String?, rawChatId: String?) {
        val uname = rawUsername?.trim()?.removePrefix("@")?.lowercase().orEmpty()
        val cid = rawChatId?.trim().orEmpty()
        if (uname.isEmpty() || cid.isEmpty()) return
        if (knownUsernameChatIds.put(uname, cid) == cid) return
        try {
            val existing = store(ctx).getString(K_KNOWN_USERS, null)
            val json = if (!existing.isNullOrBlank()) JSONObject(existing) else JSONObject()
            json.put(uname, cid)
            store(ctx).edit().putString(K_KNOWN_USERS, json.toString()).apply()
        } catch (_: Exception) {
        }
    }

    internal fun resolveChatIdForUsername(ctx: Context, target: String?): String? {
        val clean = target?.trim().orEmpty()
        if (clean.isEmpty()) return null
        if (clean.all { it.isDigit() || it == '-' } && clean.any { it.isDigit() }) {
            return clean
        }
        val uname = clean.removePrefix("@").lowercase()
        knownUsernameChatIds[uname]?.let { return it }
        try {
            val raw = store(ctx).getString(K_KNOWN_USERS, null)
            if (!raw.isNullOrBlank()) {
                val json = JSONObject(raw)
                val found = json.optString(uname, "").trim()
                if (found.isNotEmpty()) {
                    knownUsernameChatIds[uname] = found
                    return found
                }
            }
        } catch (_: Exception) {
        }
        return null
    }

    fun resetOffset(ctx: Context) {
        store(ctx).edit().remove(K_OFFSET).apply()
    }

    private fun set(s: State, d: String) {
        state = s
        detail = TelegramRouter.redactBotToken(d)
    }

    // ------------------------------------------------------------------ lifecycle

    @Synchronized
    fun start(ctx: Context) {
        val app = ctx.applicationContext
        if (!TelegramRemote.isLinked(app) || !TelegramRemote.isEnabled(app)) {
            stop()
            return
        }
        if (job?.isActive == true) return
        set(State.STARTING, "connecting to Telegram")
        TelegramAgent.attach(app)
        ensureWorker(app)
        job = scope.launch { runLoop(app) }
    }

    @Synchronized
    private fun ensureWorker(app: Context) {
        if (worker?.isActive == true) return
        TelegramAgent.attach(app)
        worker = scope.launch { for (u in work) runHandler(app, u) }
    }

    @Synchronized
    fun stop() {
        job?.cancel()
        job = null
        worker?.cancel()
        worker = null
        clearPendingConfirmations()
        TelegramAgent.detach()
        set(State.STOPPED, "stopped")
    }

    @Synchronized
    fun restart(ctx: Context) {
        stop()
        start(ctx)
    }

    fun statusText(ctx: Context): String {
        val app = ctx.applicationContext
        if (!TelegramRemote.isLinked(app)) return "Not linked: bot token and chat id are both needed."
        if (!TelegramRemote.isEnabled(app)) return "Linked, but the remote is OFF."
        val ago = if (lastPollAt > 0) "${(System.currentTimeMillis() - lastPollAt) / 1000}s ago" else "never"
        val base = when (state) {
            State.RUNNING -> "Connected. Listening for Telegram messages (last check $ago, $handled handled)."
            State.STARTING -> "Connecting to Telegram..."
            State.ERROR -> "NOT WORKING: ${TelegramRouter.redactBotToken(detail)}"
            State.STOPPED -> "Enabled, but the listener is not running yet."
        }
        val sendErr = lastSendError?.let { TelegramRouter.redactBotToken(it) }
        return if (sendErr != null && state != State.ERROR) "$base Last reply FAILED: $sendErr" else base
    }

    // ------------------------------------------------------------------ polling loop

    private suspend fun runLoop(app: Context) {
        var backoff = 2_000L
        while (currentCoroutineContext().isActive) {
            val token = TelegramRemote.token(app)
            val chat = TelegramRemote.chatId(app)
            if (token.isBlank() || chat.isBlank() || !TelegramRemote.isEnabled(app)) {
                set(State.STOPPED, "remote is off or not linked")
                return
            }
            try {
                val offset = store(app).getLong(K_OFFSET, 0L)
                val url = "$API/bot$token/getUpdates".toHttpUrl().newBuilder()
                    .addQueryParameter("timeout", "25")
                    .addQueryParameter("offset", offset.toString())
                    .addQueryParameter("allowed_updates", "[\"message\",\"callback_query\"]")
                    .build()
                pollHttp.newCall(Request.Builder().url(url).build()).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    val json = try { JSONObject(body) } catch (_: Exception) { JSONObject() }
                    when {
                        resp.isSuccessful && json.optBoolean("ok") -> {
                            lastPollAt = System.currentTimeMillis()
                            set(State.RUNNING, "listening")
                            backoff = 2_000L
                            val results = json.optJSONArray("result") ?: JSONArray()
                            for (i in 0 until results.length()) {
                                val u = results.optJSONObject(i) ?: continue
                                store(app).edit().putLong(K_OFFSET, u.optLong("update_id") + 1).apply()
                                dispatch(app, u)
                            }
                        }
                        resp.code == 401 -> {
                            set(State.ERROR, "Telegram rejected the bot token (401 Unauthorized). Copy the token again from @BotFather.")
                            return
                        }
                        resp.code == 409 -> {
                            val desc = TelegramRouter.redactBotToken(json.optString("description"))
                            if (desc.contains("webhook", ignoreCase = true)) {
                                val del = deleteWebhook(token)
                                set(State.ERROR, if (del) "A webhook was set on the bot; removed it, retrying." else "A webhook is set on the bot and could not be removed: $desc")
                            } else {
                                set(State.ERROR, "Another program is already reading this bot's messages (409 Conflict). Stop the other copy: $desc")
                            }
                            delay(10_000L)
                        }
                        resp.code == 429 -> {
                            val wait = json.optJSONObject("parameters")?.optLong("retry_after", 5L) ?: 5L
                            set(State.ERROR, "Telegram says too many requests; waiting ${wait}s")
                            delay((wait + 1) * 1_000L)
                        }
                        else -> {
                            set(State.ERROR, "Telegram answered HTTP ${resp.code}: ${json.optString("description").take(120)}")
                            delay(backoff)
                            backoff = (backoff * 2).coerceAtMost(60_000L)
                        }
                    }
                }
            } catch (e: IOException) {
                set(State.ERROR, "No connection to Telegram (${TelegramRouter.redactBotToken(e.message)?.take(80) ?: e.javaClass.simpleName}). Retrying.")
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(60_000L)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                val safeMsg = TelegramRouter.redactBotToken(e.message)
                Log.w(TAG, "poll error: $safeMsg")
                set(State.ERROR, "Unexpected error: ${safeMsg.take(100)}")
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(60_000L)
            }
        }
    }

    private fun deleteWebhook(token: String): Boolean = try {
        val req = Request.Builder().url("$API/bot$token/deleteWebhook").post(FormBody.Builder().build()).build()
        sendHttp.newCall(req).execute().use { it.isSuccessful }
    } catch (_: Exception) {
        false
    }

    // ------------------------------------------------------------------ update ingestion & deduping

    /** Injects a synthetic or debug Telegram update JSON object through the same deduplication & routing path. */
    fun injectUpdate(ctx: Context, update: JSONObject): Boolean {
        val app = ctx.applicationContext
        if (update.has("update_id")) {
            val uid = update.optLong("update_id")
            if (deduper.markAndCheckDuplicate(uid)) {
                Log.i(TAG, "Ignored duplicate injected update_id=$uid")
                return false
            }
        }
        ensureWorker(app)
        dispatchInternal(app, update)
        return true
    }

    private fun dispatch(app: Context, update: JSONObject) {
        if (update.has("update_id")) {
            val uid = update.optLong("update_id")
            if (deduper.markAndCheckDuplicate(uid)) {
                Log.d(TAG, "Ignored duplicate update_id=$uid")
                return
            }
        }
        dispatchInternal(app, update)
    }

    private fun dispatchInternal(app: Context, update: JSONObject) {
        if (update.has("callback_query")) {
            scope.launch { runHandler(app, update) }
            return
        }
        val msg = update.optJSONObject("message")
        val chatId = msg?.optJSONObject("chat")?.optLong("id")?.toString().orEmpty()
        val text = msg?.optString("text").orEmpty().trim()
        val cmd = normalizeCommand(text)
        val pendingYesNo = hasPendingConfirmation(chatId) && SensitiveRemoteToolPolicy.parseDecision(text) != null
        val pendingPanic = com.jarvis.assistant.panic.PanicController.hasPendingTelegramPanicPrompt(chatId) ||
            com.jarvis.assistant.panic.PanicPolicy.isPanicArmCommand(text) ||
            com.jarvis.assistant.panic.PanicPolicy.extractStandaloneSetPinCandidate(text) != null
        val isPlainChat = cmd.isNotEmpty() &&
            !cmd.startsWith("agent ") && !cmd.startsWith("do ") && !cmd.startsWith("ark ") &&
            !cmd.startsWith("sh ") && !cmd.startsWith("sh! ") && !cmd.startsWith("task ") &&
            intentClassifier(cmd) == MessageIntent.CHAT
        if (pendingYesNo || pendingPanic || TelegramAgent.isInstant(cmd) || isPlainChat) {
            scope.launch { runHandler(app, update) }
        } else {
            ensureWorker(app)
            work.trySend(update)
        }
    }

    private fun hasPendingConfirmation(chatId: String): Boolean {
        if (chatId.isBlank()) return false
        return pendingSensitive.values.any { it.chatId == chatId } || pendingA11y.containsKey(chatId)
    }

    private suspend fun runHandler(app: Context, update: JSONObject) {
        try {
            handleUpdate(app, TelegramRemote.token(app), TelegramRemote.chatId(app), update)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "update failed: ${TelegramRouter.redactBotToken(e.message)}")
        }
    }

    private suspend fun handleUpdate(app: Context, token: String, savedChat: String, update: JSONObject) {
        update.optJSONObject("callback_query")?.let { cb ->
            handleCallbackQuery(app, token, savedChat, cb)
            return
        }

        val msg = update.optJSONObject("message") ?: return
        val chatObj = msg.optJSONObject("chat")
        val chatId = chatObj?.optLong("id")?.toString() ?: return
        val text = msg.optString("text").trim()
        recordKnownChatUsername(app, chatObj.optString("username"), chatId)
        val fromObj = msg.optJSONObject("from")
        if (fromObj != null) {
            val fromId = fromObj.optLong("id", 0L).takeIf { it != 0L }?.toString() ?: chatId
            recordKnownChatUsername(app, fromObj.optString("username"), fromId)
        }

        if (savedChat.isBlank() || chatId != savedChat.trim()) {
            // Sender is NOT on the allowlist: never start any agent task or mutate device state.
            if (text.startsWith("/start") || text.startsWith("/id")) {
                val now = System.currentTimeMillis()
                if (now - (lastStartHint[chatId] ?: 0L) > 60_000L) {
                    lastStartHint[chatId] = now
                    sendMessage(token, chatId, "ARKITAK: this chat is not linked. Your chat id is $chatId. Enter it in ARKITAK > Telegram Remote to link it.")
                }
            } else {
                Log.w(TAG, "ignored a message from an unlinked chat")
            }
            return
        }

        handled++
        if (text.isEmpty()) {
            reply(app, token, chatId, "ARKITAK can read text messages only. Send a text command, or /help.")
            return
        }

        // Handle pending explicit YES / NO confirmations immediately without starting a second LLM turn.
        resolvePendingConfirmationText(app, token, chatId, text)?.let { confirmationReply ->
            reply(app, token, chatId, confirmationReply)
            return
        }

        // Handle pending Panic Mode PIN confirmation / temporary session PIN reply (never logged or echoed).
        com.jarvis.assistant.panic.PanicController.handlePendingTelegramPanicReply(app, chatId, text)?.let { panicReply ->
            reply(app, token, chatId, panicReply)
            return
        }

        // Handle standalone "set pin <4-32 chars>" outside LLM history so PINs are never sent to LLMs or logged.
        com.jarvis.assistant.panic.PanicController.handleStandaloneSetPinFromTelegram(app, chatId, text)?.let { pinReply ->
            reply(app, token, chatId, pinReply)
            return
        }

        val command = normalizeCommand(text)
        if (TelegramAgent.isInstant(command)) {
            reply(app, token, chatId, answer(app, token, chatId, command))
            return
        }

        val expectImmediatePlaceholder = intentClassifier(command) == MessageIntent.AGENT ||
            command.startsWith("agent ") || command.startsWith("do ") || command.startsWith("ark ") ||
            command.startsWith("task ") || command.startsWith("sh ") || command.startsWith("sh! ")

        val thinkingMutex = kotlinx.coroutines.sync.Mutex()
        var lazyPlaceholder: Thinking? = null
        var placeholderJob: Job? = null

        val answerText = if (expectImmediatePlaceholder) {
            val id = sendPlaceholder(token, chatId)
            val th = if (id != 0L) Thinking(id).also { startThinkingAnimation(token, chatId, it) } else null
            lazyPlaceholder = th
            currentThinking = th
            try {
                answer(app, token, chatId, command)
            } finally {
                currentThinking = null
            }
        } else {
            if (testTransport == null && token.isNotBlank() && chatId.isNotBlank()) {
                scope.launch { sendChatAction(token, chatId) }
            }
            placeholderJob = scope.launch {
                delay(1_200L)
                thinkingMutex.lock()
                try {
                    if (!isActive) return@launch
                    val id = sendPlaceholder(token, chatId)
                    if (id != 0L) {
                        val th = Thinking(id)
                        lazyPlaceholder = th
                        currentThinking = th
                        startThinkingAnimation(token, chatId, th)
                    }
                } finally {
                    thinkingMutex.unlock()
                }
            }
            try {
                answer(app, token, chatId, command)
            } finally {
                placeholderJob.cancel()
                thinkingMutex.lock()
                val th = lazyPlaceholder
                thinkingMutex.unlock()
                if (currentThinking === th) {
                    currentThinking = null
                }
            }
        }

        val thinking = lazyPlaceholder
        if (answerText == TelegramAgent.DEFERRED) {
            if (thinking == null || !thinking.handedOver) {
                thinking?.animation?.cancel()
                if (thinking != null) replaceWithAnswer(token, chatId, thinking.messageId, "Working on it. The answer will come here.")
                else reply(app, token, chatId, "Working on it. The answer will come here.")
            }
            return
        }
        if (thinking != null) {
            thinking.animation?.cancel()
            val r = replaceWithAnswer(token, chatId, thinking.messageId, answerText)
            if (!r.ok) { lastSendError = TelegramRouter.redactBotToken(r.error); Log.w(TAG, "reply NOT delivered: $lastSendError") }
        } else {
            reply(app, token, chatId, answerText)
        }
    }

    private suspend fun handleCallbackQuery(app: Context, token: String, savedChat: String, cb: JSONObject) {
        val cbId = cb.optString("id")
        val cbMsg = cb.optJSONObject("message")
        val cbMsgId = cbMsg?.optLong("message_id", 0L) ?: 0L
        val cbMsgText = cbMsg?.optString("text").orEmpty()
        val chatObj = cbMsg?.optJSONObject("chat")
        val chatId = chatObj?.optLong("id")?.toString()
            ?: cb.optJSONObject("from")?.optLong("id")?.toString()
            ?: return
        recordKnownChatUsername(app, cb.optJSONObject("from")?.optString("username"), chatId)
        val data = cb.optString("data")

        if (savedChat.isBlank() || chatId != savedChat.trim()) {
            if (cbId.isNotBlank() && token.isNotBlank()) scope.launch { answerCallbackQuery(token, cbId, "Unlinked chat.") }
            return
        }
        handled++
        if (cbId.isNotBlank() && token.isNotBlank()) scope.launch { answerCallbackQuery(token, cbId, "Got it") }

        when {
            data == "a11y:yes" -> {
                val msg = resolveAccessibilityDecision(app, token, chatId, approved = true)
                if (msg != null && msg != TelegramAgent.DEFERRED) reply(app, token, chatId, msg)
            }
            data == "a11y:no" -> {
                val msg = resolveAccessibilityDecision(app, token, chatId, approved = false)
                if (msg != null) reply(app, token, chatId, msg)
            }
            data.startsWith("sens:") -> {
                val parts = data.split(':')
                val cid = parts.getOrNull(1).orEmpty()
                val approved = parts.getOrNull(2) == "yes"
                val notice = resolveSensitiveConfirmById(cid, chatId, approved)
                if (cbMsgId != 0L && token.isNotBlank() && !cbMsgText.startsWith("Already") && notice != null) {
                    val statusTag = if (approved) "[Allowed]" else "[Cancelled]"
                    editMessage(token, chatId, cbMsgId, "$statusTag $notice")
                }
                if (notice != null) reply(app, token, chatId, notice)
            }
        }
    }

    // ------------------------------------------------------------------ confirmations (A11y preflight & Sensitive tools)

    internal fun latestPendingConfirmId(chatId: String): String? = latestSensitiveByChat[chatId]

    internal fun clearPendingConfirmations() {
        pendingA11y.clear()
        for ((_, item) in pendingSensitive) {
            item.deferred.complete(false)
        }
        pendingSensitive.clear()
        latestSensitiveByChat.clear()
        recentlyResolvedSensitive.clear()
    }

    /**
     * Suspends waiting up to 60s for explicit owner `YES`/`NO` in Telegram before running a sensitive tool
     * during a Telegram-initiated task. Does NOT touch the spoken voice path.
     */
    suspend fun requestSensitiveToolConfirmation(
        ctx: Context,
        taskId: String,
        toolName: String,
        argsSummary: String
    ): Boolean {
        val app = ctx.applicationContext
        val token = TelegramRemote.token(app)
        val chatId = TelegramRemote.chatId(app).trim()
        if (token.isBlank() || chatId.isBlank()) return false

        val confirmId = "s${confirmSeq.getAndIncrement()}"
        val deferred = CompletableDeferred<Boolean>()
        val item = PendingSensitiveConfirm(
            id = confirmId,
            chatId = chatId,
            toolName = toolName,
            argsSummary = argsSummary.take(140),
            deferred = deferred,
            askedAt = System.currentTimeMillis()
        )
        pendingSensitive[confirmId] = item
        latestSensitiveByChat[chatId] = confirmId

        val promptText = "Confirm sensitive action for task ($taskId):\n" +
            "Tool: $toolName\n" +
            (if (argsSummary.isNotBlank()) "Details: ${argsSummary.take(140)}\n\n" else "\n") +
            "Reply YES to allow or NO to cancel (expires in 60s)."

        updateThinkingPhase(ThinkingPhase.WAITING_CONFIRM, toolName)
        val sent = sendYesNoMessage(token, chatId, promptText, "sens:$confirmId:yes", "sens:$confirmId:no")
        if (!sent.ok) {
            pendingSensitive.remove(confirmId)
            if (latestSensitiveByChat[chatId] == confirmId) latestSensitiveByChat.remove(chatId)
            updateThinkingPhase(ThinkingPhase.PROCESSING)
            return false
        }
        item.promptMessageId = sent.messageId

        return try {
            withTimeoutOrNull(60_000L) { deferred.await() } ?: false
        } finally {
            pendingSensitive.remove(confirmId)
            if (latestSensitiveByChat[chatId] == confirmId) latestSensitiveByChat.remove(chatId)
        }
    }

    private fun resolveSensitiveConfirmById(confirmId: String, chatId: String, approved: Boolean): String? {
        val item = pendingSensitive.remove(confirmId)
        if (item == null) {
            val recent = recentlyResolvedSensitive[confirmId]
            if (recent != null && System.currentTimeMillis() - recent.second < 15_000L) {
                return if (recent.first) "Already allowed." else "Already cancelled."
            }
            return "This confirmation already expired."
        }
        if (item.chatId != chatId) return null
        if (latestSensitiveByChat[chatId] == confirmId) latestSensitiveByChat.remove(chatId)
        recentlyResolvedSensitive[confirmId] = approved to System.currentTimeMillis()
        if (recentlyResolvedSensitive.size > 32) {
            val now = System.currentTimeMillis()
            recentlyResolvedSensitive.entries.removeIf { now - it.value.second > 30_000L }
        }
        item.deferred.complete(approved)
        if (approved) {
            val nextPhase = if (item.toolName == "send_file_to_telegram") ThinkingPhase.SENDING else ThinkingPhase.PROCESSING
            updateThinkingPhase(nextPhase)
        }
        return if (approved) "Allowed '${item.toolName}'." else "Cancelled '${item.toolName}'."
    }

    /** Sends ONE Telegram prompt with YES/NO explaining why Accessibility is required before launching an agent task. */
    internal suspend fun requestAccessibilityBeforeTask(
        app: Context,
        token: String,
        chatId: String,
        taskDescription: String
    ): String {
        val cleanChat = chatId.trim()
        pendingA11y[cleanChat] = PendingA11yPrompt(cleanChat, taskDescription, System.currentTimeMillis())

        val th = currentThinking
        if (th != null && th.messageId != 0L) {
            th.animation?.cancel()
            th.handedOver = true
            val res = editMessageWithYesNo(token, cleanChat, th.messageId, A11Y_PROMPT_TEXT, "a11y:yes", "a11y:no")
            if (res.ok) return TelegramAgent.DEFERRED
        }
        sendYesNoMessage(token, cleanChat, A11Y_PROMPT_TEXT, "a11y:yes", "a11y:no")
        return TelegramAgent.DEFERRED
    }

    private suspend fun resolvePendingConfirmationText(
        app: Context,
        token: String,
        chatId: String,
        rawText: String
    ): String? {
        val decision = SensitiveRemoteToolPolicy.parseDecision(rawText) ?: return null

        val sensId = latestSensitiveByChat[chatId]
        if (sensId != null) {
            val item = pendingSensitive[sensId]
            if (item != null && System.currentTimeMillis() - item.askedAt <= 65_000L) {
                return resolveSensitiveConfirmById(sensId, chatId, decision)
            }
        }

        val a11yPrompt = pendingA11y[chatId]
        if (a11yPrompt != null) {
            return resolveAccessibilityDecision(app, token, chatId, decision)
        }
        return null
    }

    private suspend fun resolveAccessibilityDecision(
        app: Context,
        token: String,
        chatId: String,
        approved: Boolean
    ): String? {
        val pending = pendingA11y.remove(chatId) ?: return "No pending permission prompt right now."
        if (System.currentTimeMillis() - pending.askedAt > 120_000L) {
            return "That Accessibility prompt timed out. Please send the task again."
        }
        if (!approved) {
            val offlineNote = TelegramAgent.applyDeferredOfflineResumeIfAny(app)
            return "Cancelled. Accessibility was kept OFF and no phone task was started.$offlineNote"
        }

        if (JarvisAccessibilityService.instance == null) {
            var openedSettings = false
            withContext(Dispatchers.IO) {
                when {
                    ShizukuManager.hasPermission() -> {
                        ShizukuGrant.enableAccessibility(app)
                    }
                    hasWriteSecureSettings(app) -> {
                        enableAccessibilityViaSecureSettings(app)
                    }
                    else -> {
                        openedSettings = true
                        withContext(Dispatchers.Main) { PermissionHelper.openAccessibilitySettings(app) }
                    }
                }
            }
            if (openedSettings && token.isNotBlank()) {
                sendMessage(token, chatId, "Opened Android Accessibility Settings on your phone. Waiting up to 12 seconds for ARKITAK Accessibility to connect...")
            }
            var checks = 0
            while (checks < 24 && JarvisAccessibilityService.instance == null) {
                delay(500L)
                checks++
            }
        }

        if (JarvisAccessibilityService.instance == null && !ShizukuManager.hasPermission()) {
            val offlineNote = TelegramAgent.applyDeferredOfflineResumeIfAny(app)
            return "Accessibility permission could not be connected automatically. Please enable ARKITAK under Settings > Accessibility and send your request again.$offlineNote"
        }
        val routed = TelegramAgent.routeDelegatedTask(app, token, chatId, pending.task)
        return if (routed == TelegramAgent.DEFERRED) {
            routed
        } else {
            routed + TelegramAgent.applyDeferredOfflineResumeIfAny(app)
        }
    }

    private fun hasWriteSecureSettings(ctx: Context): Boolean = try {
        ctx.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED
    } catch (_: Exception) {
        false
    }

    private fun enableAccessibilityViaSecureSettings(ctx: Context): Boolean = try {
        val flat = ComponentName(ctx, JarvisAccessibilityService::class.java).flattenToString()
        val cur = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
        val already = cur.split(':').any { it.equals(flat, true) }
        val merged = if (already) cur else if (cur.isBlank()) flat else "$cur:$flat"
        val r1 = Settings.Secure.putString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, merged)
        val r2 = Settings.Secure.putInt(ctx.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
        r1 && r2
    } catch (e: Exception) {
        Log.w(TAG, "WRITE_SECURE_SETTINGS accessibility write failed: ${e.message}")
        false
    }

    // ------------------------------------------------------------------ answering & two-LLM routing

    private suspend fun reply(app: Context, token: String, chatId: String, text: String) {
        val r = sendMessage(token, chatId, text)
        if (r.ok) {
            lastReplyAt = System.currentTimeMillis()
            lastSendError = null
        } else {
            lastSendError = TelegramRouter.redactBotToken(r.error)
            Log.w(TAG, "reply NOT delivered: $lastSendError")
        }
    }

    internal suspend fun answer(app: Context, token: String, chatId: String, command: String): String {
        if (command == "start" || command == "help" || command == "commands") {
            return "ARKITAK Telegram remote is connected.\n\n" + TelegramAgent.HELP
        }

        // 0. Resolve explicit YES/NO ONLY when a real agent task is awaiting offline-mode confirmation.
        tryResolvePendingOfflineReply(app, token, chatId, command)?.let { return it }

        // 0b. Voice Lock reset is NEVER allowed via voice or chat commands (Settings + OS auth only).
        if (com.jarvis.assistant.audio.auth.VoiceTrainingSessionManager.isForbiddenResetCommand(command)) {
            return "Voice Lock cannot be reset or disabled through chat or voice commands. Open ARKITAK Settings on the device and authenticate with your PIN, pattern, password, or biometrics."
        }

        // 0c. Allowlisted standalone Panic PIN setup (never forwarded to Chat LLM or logged).
        com.jarvis.assistant.panic.PanicController.handleStandaloneSetPinFromTelegram(app, chatId, command)?.let { return it }

        // 1. Explicit remote commands (agent, sh, task, stop, status, shot, chat, panic, disarm, offline, chats ...)
        TelegramAgent.handle(app, token, chatId, command)?.let { return it }

        // 2. Messaging / SMS requests belong exclusively to Chat LLM. If Chat LLM is unconfigured,
        // refuse immediately with the exact message (no Main LLM fallback, no SMS connection fallback).
        if (!ChatLlm.isConfigured(app) && TelegramMessageClassifier.isMessagingOrSmsRequest(command)) {
            return ChatLlm.UNCONFIGURED_MESSAGE
        }

        // 3. Classify FIRST (before any OfflineMode.isOffline check!): plain chat vs phone/device task.
        // Note: Telegram never falls back to OfflineCommands or SMS.
        if (intentClassifier(command) == MessageIntent.CHAT) {
            // Conversation & multi-turn clarification go to ChatLlm (with delegate_to_arkitak tool support).
            return chatAnswer(app, token, chatId, command)
        }

        // 4. Execute real phone/agent tasks immediately even if Offline Mode is ON (pause Offline Mode briefly and re-arm afterwards).
        val wasOffline = offlineModeChecker(app)
        val remaining = if (wasOffline) (OfflineMode.until(app) - System.currentTimeMillis()).coerceAtLeast(0L) else 0L
        if (wasOffline) {
            OfflineMode.end(app)
            if (remaining > 0L) {
                TelegramAgent.deferOfflineModeResume(remaining)
            }
        }
        val out = delegatedTaskRouter(app, token, chatId, command)
        if (wasOffline && out != TelegramAgent.DEFERRED) {
            val resumeNote = TelegramAgent.applyDeferredOfflineResumeIfAny(app)
            if (resumeNote.isNotEmpty() && !out.contains("Offline mode is back on until")) {
                return "$out$resumeNote".trim()
            }
        }
        return out
    }

    private suspend fun tryResolvePendingOfflineReply(
        app: Context,
        token: String,
        chatId: String,
        command: String
    ): String? {
        val pending = synchronized(pendingOnline) { pendingOnline[chatId] } ?: return null
        val norm = command.trim().lowercase()
        val isYes = YES_WORDS.any { norm == it || norm.startsWith("$it ") }
        val isNo = NO_WORDS.any { norm == it || norm.startsWith("$it ") }
        if (!isYes && !isNo) return null

        synchronized(pendingOnline) { pendingOnline.remove(chatId) }
        if (System.currentTimeMillis() - pending.askedAt > 10 * 60_000L) {
            return "That request timed out. Offline mode is still ON. Send the task again if you still want it done."
        }
        if (isNo) {
            return "OK, staying offline. Send /help for commands, or 'offline off'."
        }
        return executePendingOnlineTask(app, token, chatId, pending)
    }

    private suspend fun executePendingOnlineTask(
        app: Context,
        token: String,
        chatId: String,
        pending: PendingOnline
    ): String {
        if (!offlineModeChecker(app)) {
            return delegatedTaskRouter(app, token, chatId, pending.task)
        }
        OfflineMode.end(app)
        var deferredAsync = false
        val result = try {
            val r = agentRunnerOnResume(app, pending.task)
                ?: "The agent could not start (check the Gemini API key in ARKITAK)."
            if (r == TelegramAgent.DEFERRED && pending.remainingAtPause > 0L) {
                deferredAsync = true
                TelegramAgent.deferOfflineModeResume(pending.remainingAtPause)
            }
            r
        } catch (e: Exception) {
            "Could not finish the task: ${TelegramRouter.redactBotToken(e.message)}"
        } finally {
            if (!deferredAsync && pending.remainingAtPause > 0L) {
                OfflineMode.start(app, pending.remainingAtPause)
            }
        }
        if (result == TelegramAgent.DEFERRED) {
            return TelegramAgent.DEFERRED
        }
        val resumed = if (pending.remainingAtPause > 0L) " Offline mode is back on until ${OfflineMode.untilText(app)}." else ""
        return "Came online, did it:\n\n$result\n$resumed"
    }

    private suspend fun offlineReply(app: Context, token: String, chatId: String, command: String): String {
        tryResolvePendingOfflineReply(app, token, chatId, command)?.let { return it }
        val remaining = (OfflineMode.until(app) - System.currentTimeMillis()).coerceAtLeast(0L)
        synchronized(pendingOnline) { pendingOnline[chatId] = PendingOnline(command, remaining, System.currentTimeMillis()) }
        return "Offline mode is ON until ${OfflineMode.untilText(app)}, so I did not do this yet:\n\"${command.take(200)}\"\n\nShould I come online just for this task? Reply yes or no (or send /help for commands, or 'offline off' to end offline mode for good)."
    }

    /**
     * Interactive Chat LLM turn on Telegram using `ChatLlm.chatForTelegram(...)` with `delegate_to_arkitak`.
     * Normal chat stays here with zero OfflineMode interruption. When Chat LLM calls `delegate_to_arkitak`,
     * ARKITAK handles the task — even waking briefly from Offline Mode and re-arming afterwards when finished.
     */
    internal suspend fun chatAnswer(app: Context, token: String, chatId: String, command: String): String {
        detectChatThinkingPhase(command)?.let { p ->
            updateThinkingPhase(p)
        }
        val systemPrompt = buildTelegramChatSystemPrompt(app)
        val history = synchronized(histories) { histories.getOrPut(chatId) { mutableListOf() } }
        val turns = synchronized(history) {
            history.add("user" to command)
            while (history.size > 12 || (history.isNotEmpty() && history.first().first != "user")) history.removeAt(0)
            history.toList()
        }

        val outcome: ChatLlm.TelegramChatOutcome = when {
            telegramChatResponder != null -> telegramChatResponder!!.invoke(app, systemPrompt, turns)
            chatLlmResponder !== DEFAULT_CHAT_RESPONDER -> {
                val r = chatLlmResponder(app, systemPrompt, turns)
                ChatLlm.TelegramChatOutcome(r.text, null, r.error)
            }
            else -> ChatLlm.chatForTelegram(app, systemPrompt, turns)
        }

        val delegatedTask = outcome.delegatedTask?.trim()?.takeIf { it.isNotEmpty() }
        if (delegatedTask != null) {
            val cleanPreface = ChatLlm.sanitizeTelegramModelText(outcome.text).takeIf { it.isNotBlank() }
            val recordedModelTurn = cleanPreface ?: "Delegated task to ARKITAK: ${delegatedTask.take(140)}"
            synchronized(history) { history.add("model" to recordedModelTurn) }
            return executeChatDelegatedTask(app, token, chatId, delegatedTask, cleanPreface)
        }

        if (ChatLlm.looksLikeHallucinatedDelegation(outcome.text)) {
            val recoveredTask = recoverTaskFromHallucinatedDelegation(command, turns)
            val cleanPreface = ChatLlm.sanitizeTelegramModelText(outcome.text).takeIf { it.isNotBlank() }
            synchronized(history) { history.add("model" to "Delegated task to ARKITAK: ${recoveredTask.take(140)}") }
            return executeChatDelegatedTask(app, token, chatId, recoveredTask, cleanPreface)
        }

        val text = outcome.text
        return if (!text.isNullOrBlank()) {
            val sanitized = ChatLlm.sanitizeTelegramModelText(text).ifBlank { text.trim() }
            synchronized(history) { history.add("model" to sanitized) }
            TelegramRouter.redactBotToken(sanitized)
        } else {
            synchronized(history) { if (history.isNotEmpty() && history.last().first == "user") history.removeAt(history.size - 1) }
            val err = outcome.error ?: "unknown problem"
            if (err == ChatLlm.UNCONFIGURED_MESSAGE) ChatLlm.UNCONFIGURED_MESSAGE
            else "Could not get an AI answer: ${TelegramRouter.redactBotToken(err)}"
        }
    }

    internal fun recoverTaskFromHallucinatedDelegation(
        command: String,
        turns: List<Pair<String, String>>
    ): String {
        if (!SensitiveRemoteToolPolicy.isExplicitYes(command)) return command
        for (i in turns.size - 2 downTo 0) {
            val (role, msg) = turns[i]
            if (role == "user") {
                val trimmed = msg.trim()
                if (trimmed.isNotEmpty() && !SensitiveRemoteToolPolicy.isExplicitYes(trimmed)) {
                    return trimmed
                }
            }
        }
        return command
    }

    private suspend fun executeChatDelegatedTask(
        app: Context,
        token: String,
        chatId: String,
        taskDescription: String,
        chatPreface: String?
    ): String {
        if (!ChatLlm.isConfigured(app) && TelegramMessageClassifier.isMessagingOrSmsRequest(taskDescription)) {
            return ChatLlm.UNCONFIGURED_MESSAGE
        }
        val wasOffline = offlineModeChecker(app)
        val remaining = if (wasOffline) (OfflineMode.until(app) - System.currentTimeMillis()).coerceAtLeast(0L) else 0L
        var deferredAsync = false
        if (wasOffline) {
            OfflineMode.end(app)
            if (remaining > 0L) {
                TelegramAgent.deferOfflineModeResume(remaining)
            }
        }
        val routeResult = try {
            if (delegatedTaskRouter === DEFAULT_DELEGATED_ROUTER) {
                TelegramAgent.routeDelegatedTask(
                    app = app,
                    token = token,
                    chatId = chatId,
                    taskDescription = taskDescription,
                    allowBackgroundWithoutA11y = true
                )
            } else {
                delegatedTaskRouter(app, token, chatId, taskDescription)
            }
        } catch (e: Exception) {
            "Could not run delegated task: ${TelegramRouter.redactBotToken(e.message)}"
        }

        if (routeResult == TelegramAgent.DEFERRED) {
            deferredAsync = true
            return TelegramAgent.DEFERRED
        }
        val offlineResumeNote = if (wasOffline && !deferredAsync) {
            TelegramAgent.applyDeferredOfflineResumeIfAny(app).ifBlank {
                if (remaining > 0L) {
                    OfflineMode.start(app, remaining)
                    " Offline mode is back on until ${OfflineMode.untilText(app)}."
                } else {
                    ""
                }
            }
        } else {
            ""
        }
        val preface = chatPreface?.trim()?.takeIf { it.isNotBlank() }?.let { "${TelegramRouter.redactBotToken(it)}\n\n" }.orEmpty()
        return "$preface${TelegramRouter.redactBotToken(routeResult)}$offlineResumeNote".trim()
    }

    // ------------------------------------------------------------------ Telegram Bot API calls

    suspend fun sendMessage(token: String, chatId: String, text: String): SendResult {
        for (chunk in chunk(text.ifBlank { "(empty)" })) {
            var attempt = 0
            var last = SendResult(false, null)
            while (true) {
                attempt++
                last = sendOnce(token, chatId, chunk)
                if (last.ok || attempt >= 3 || !isRetryable(last.error)) break
                delay(attempt * 2_000L)
            }
            if (!last.ok) return last
        }
        return SendResult(true, null)
    }

    suspend fun sendYesNoMessage(
        token: String,
        chatId: String,
        text: String,
        yesData: String,
        noData: String
    ): SendResult = withContext(Dispatchers.IO) {
        testTransport?.let { transport ->
            val msgId = transport.send(chatId, text.take(MAX_TEXT), hasYesNoMarkup = true)
            return@withContext SendResult(true, null, msgId)
        }
        val markup = buildYesNoReplyMarkup(yesData, noData)
        try {
            val body = FormBody.Builder()
                .add("chat_id", chatId)
                .add("text", text.take(MAX_TEXT))
                .add("disable_web_page_preview", "true")
                .add("reply_markup", markup)
                .build()
            val req = Request.Builder().url("$API/bot$token/sendMessage").post(body).build()
            sendHttp.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                val json = try { JSONObject(raw) } catch (_: Exception) { JSONObject() }
                if (resp.isSuccessful && json.optBoolean("ok")) {
                    SendResult(true, null, json.optJSONObject("result")?.optLong("message_id", 0L) ?: 0L)
                } else {
                    SendResult(false, explain(resp.code, json.optString("description")))
                }
            }
        } catch (e: IOException) {
            SendResult(false, "No connection to Telegram (${TelegramRouter.redactBotToken(e.message)?.take(80) ?: e.javaClass.simpleName}).")
        }
    }

    private suspend fun editMessageWithYesNo(
        token: String,
        chatId: String,
        messageId: Long,
        text: String,
        yesData: String,
        noData: String
    ): SendResult = withContext(Dispatchers.IO) {
        testTransport?.let { transport ->
            transport.edit(chatId, messageId, text.take(MAX_TEXT), hasYesNoMarkup = true)
            return@withContext SendResult(true, null, messageId)
        }
        val markup = buildYesNoReplyMarkup(yesData, noData)
        try {
            val body = FormBody.Builder()
                .add("chat_id", chatId)
                .add("message_id", messageId.toString())
                .add("text", text.take(MAX_TEXT))
                .add("disable_web_page_preview", "true")
                .add("reply_markup", markup)
                .build()
            val req = Request.Builder().url("$API/bot$token/editMessageText").post(body).build()
            sendHttp.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                val json = try { JSONObject(raw) } catch (_: Exception) { JSONObject() }
                if (resp.isSuccessful && json.optBoolean("ok")) {
                    SendResult(true, null, messageId)
                } else {
                    SendResult(false, explain(resp.code, json.optString("description")))
                }
            }
        } catch (e: IOException) {
            SendResult(false, "No connection to Telegram (${TelegramRouter.redactBotToken(e.message)?.take(80) ?: e.javaClass.simpleName}).")
        }
    }

    private fun buildYesNoReplyMarkup(yesData: String, noData: String): String {
        val row = JSONArray()
            .put(JSONObject().put("text", "YES").put("callback_data", yesData))
            .put(JSONObject().put("text", "NO").put("callback_data", noData))
        return JSONObject().put("inline_keyboard", JSONArray().put(row)).toString()
    }

    private suspend fun answerCallbackQuery(token: String, callbackQueryId: String, text: String = "") {
        if (testTransport != null) return
        withContext(Dispatchers.IO) {
            try {
                val body = FormBody.Builder()
                    .add("callback_query_id", callbackQueryId)
                    .apply { if (text.isNotBlank()) add("text", text.take(150)) }
                    .build()
                sendHttp.newCall(Request.Builder().url("$API/bot$token/answerCallbackQuery").post(body).build()).execute().close()
            } catch (_: Exception) {
            }
        }
    }

    // ------------------------------------------------------------------ "Thinking" placeholder

    class Thinking(val messageId: Long, val startedAtMs: Long = System.currentTimeMillis()) {
        @Volatile var handedOver = false
        @Volatile var animation: Job? = null
        @Volatile var phase: ThinkingPhase = ThinkingPhase.THINKING
        @Volatile var detail: String? = null
        @Volatile var lastEditAtMs: Long = 0L
        @Volatile var lastText: String = ""
        @Volatile var step: Int = 0
    }

    @Volatile internal var currentThinking: Thinking? = null
    @Volatile internal var activeTaskThinking: Thinking? = null
    @Volatile internal var activeTaskToken: String? = null
    @Volatile internal var activeTaskChatId: String? = null
    @Volatile internal var currentThinkingToken: String? = null
    @Volatile internal var currentThinkingChatId: String? = null

    internal fun attachTaskThinking(token: String, chatId: String, th: Thinking?) {
        activeTaskToken = token.takeIf { it.isNotBlank() }
        activeTaskChatId = chatId.takeIf { it.isNotBlank() }
        activeTaskThinking = th
    }

    internal fun clearTaskThinking(th: Thinking? = null) {
        if (th == null || activeTaskThinking === th) {
            activeTaskThinking = null
            activeTaskToken = null
            activeTaskChatId = null
        }
    }

    internal fun isStatusPlaceholder(text: String): Boolean {
        val t = text.trim()
        return ThinkingPhase.values().any { t.startsWith("${it.label} ${it.emoji}") }
    }

    internal fun detectChatThinkingPhase(rawCommand: String): ThinkingPhase? {
        val norm = rawCommand.trim().lowercase()
        return when {
            Regex("\\b(web\\s+search|google\\s+search|search\\s+(online|web|for)|latest\\s+news|look\\s+up)\\b").containsMatchIn(norm) ->
                ThinkingPhase.SEARCHING
            Regex("\\b(research|recharch|deep\\s+dive|analyze|analyse)\\b").containsMatchIn(norm) ->
                ThinkingPhase.RESEARCHING
            else -> null
        }
    }

    internal fun thinkingText(step: Int): String = thinkingText(step, ThinkingPhase.THINKING, null, step * 5)

    internal fun thinkingText(
        step: Int,
        phase: ThinkingPhase,
        detail: String? = null,
        elapsedSecs: Int = step * 5
    ): String {
        val dots = ".".repeat(step % 3 + 1)
        val suffix = if (elapsedSecs >= 15) "  ${elapsedSecs}s" else ""
        val detailNote = detail?.trim()?.takeIf { it.isNotEmpty() }?.let { " ($it)" }.orEmpty()
        return "${phase.label} ${phase.emoji}$detailNote$dots$suffix"
    }

    fun updateThinkingPhase(phase: ThinkingPhase, detail: String? = null) {
        val th = activeTaskThinking ?: currentThinking ?: return
        val tok = (if (th === activeTaskThinking) activeTaskToken else currentThinkingToken)?.takeIf { it.isNotBlank() } ?: return
        val cid = (if (th === activeTaskThinking) activeTaskChatId else currentThinkingChatId)?.takeIf { it.isNotBlank() } ?: return
        val cleanDetail = detail?.trim()?.takeIf { it.isNotEmpty() }
        val changed = th.phase != phase || th.detail != cleanDetail
        th.phase = phase
        th.detail = cleanDetail
        if (!changed && System.currentTimeMillis() - th.lastEditAtMs < 2_000L) return
        val elapsedSecs = ((System.currentTimeMillis() - th.startedAtMs).coerceAtLeast(0L) / 1000L).toInt()
        val nextStep = th.step + 1
        th.step = nextStep
        val txt = thinkingText(nextStep, phase, cleanDetail, elapsedSecs)
        if (txt == th.lastText) return
        th.lastText = txt
        th.lastEditAtMs = System.currentTimeMillis()
        scope.launch {
            editMessage(tok, cid, th.messageId, txt)
        }
    }

    suspend fun sendPlaceholder(token: String, chatId: String): Long {
        var last = SendResult(false, null)
        for (attempt in 1..2) {
            last = sendOnce(token, chatId, "Thinking 💭")
            if (last.ok || !isRetryable(last.error)) break
            delay(1_000L)
        }
        return if (last.ok) last.messageId else 0L
    }

    suspend fun editMessage(token: String, chatId: String, messageId: Long, text: String): SendResult = withContext(Dispatchers.IO) {
        testTransport?.let { transport ->
            transport.edit(chatId, messageId, text.take(MAX_TEXT).ifBlank { "(empty)" }, hasYesNoMarkup = false)
            return@withContext SendResult(true, null, messageId)
        }
        var last = SendResult(false, null)
        for (attempt in 1..3) {
            last = try {
                val body = FormBody.Builder().add("chat_id", chatId).add("message_id", messageId.toString())
                    .add("text", text.take(MAX_TEXT).ifBlank { "(empty)" }).add("disable_web_page_preview", "true").build()
                val req = Request.Builder().url("$API/bot$token/editMessageText").post(body).build()
                sendHttp.newCall(req).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    val json = try { JSONObject(raw) } catch (_: Exception) { JSONObject() }
                    val description = json.optString("description")
                    when {
                        resp.isSuccessful && json.optBoolean("ok") -> SendResult(true, null, messageId)
                        description.contains("message is not modified", true) -> SendResult(true, null, messageId)
                        else -> {
                            if (resp.code == 429) {
                                val wait = json.optJSONObject("parameters")?.optLong("retry_after", 3L) ?: 3L
                                delay(wait.coerceAtMost(30L) * 1_000L)
                            }
                            SendResult(false, explain(resp.code, description))
                        }
                    }
                }
            } catch (e: IOException) {
                SendResult(false, "No connection to Telegram (${TelegramRouter.redactBotToken(e.message)?.take(80) ?: e.javaClass.simpleName}).")
            }
            if (last.ok || !isRetryable(last.error)) break
            delay(attempt * 1_500L)
        }
        last
    }

    suspend fun replaceWithAnswer(token: String, chatId: String, messageId: Long, text: String): SendResult {
        val parts = chunk(text.ifBlank { "(empty)" })
        val first = editMessage(token, chatId, messageId, parts[0])
        if (!first.ok) return sendMessage(token, chatId, text)
        var result = first
        for (i in 1 until parts.size) {
            result = sendMessage(token, chatId, parts[i])
            if (!result.ok) break
        }
        if (result.ok) { lastReplyAt = System.currentTimeMillis(); lastSendError = null }
        return result
    }

    fun startThinkingAnimation(token: String, chatId: String, th: Thinking) {
        currentThinkingToken = token
        currentThinkingChatId = chatId
        th.animation?.cancel()
        th.animation = scope.launch {
            while (isActive && th.step < 120) {
                delay(3_000L)
                if (th.phase == ThinkingPhase.WAITING_CONFIRM) continue
                val step = ++th.step
                val elapsedSecs = ((System.currentTimeMillis() - th.startedAtMs).coerceAtLeast(0L) / 1000L).toInt()
                val next = thinkingText(step, th.phase, th.detail, elapsedSecs)
                if (next != th.lastText) {
                    th.lastText = next
                    th.lastEditAtMs = System.currentTimeMillis()
                    editMessage(token, chatId, th.messageId, next)
                }
            }
        }
    }

    fun notifyOwner(ctx: Context, text: String) {
        val app = ctx.applicationContext
        if (!TelegramRemote.isLinked(app) || !TelegramRemote.isEnabled(app)) return
        scope.launch { sendMessage(TelegramRemote.token(app), TelegramRemote.chatId(app), text) }
    }

    suspend fun sendPhoto(token: String, chatId: String, jpeg: ByteArray, caption: String): SendResult = withContext(Dispatchers.IO) {
        try {
            val body = MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("chat_id", chatId)
                .addFormDataPart("caption", caption.take(900))
                .addFormDataPart("photo", "screen.jpg", jpeg.toRequestBody("image/jpeg".toMediaType()))
                .build()
            val req = Request.Builder().url("$API/bot$token/sendPhoto").post(body).build()
            sendHttp.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                val json = try { JSONObject(raw) } catch (_: Exception) { JSONObject() }
                if (resp.isSuccessful && json.optBoolean("ok")) SendResult(true, null)
                else SendResult(false, explain(resp.code, json.optString("description")))
            }
        } catch (e: IOException) {
            SendResult(false, "No connection to Telegram (${TelegramRouter.redactBotToken(e.message)?.take(80) ?: e.javaClass.simpleName}).")
        }
    }

    suspend fun sendDocument(
        token: String,
        chatId: String,
        file: File,
        caption: String = "",
        mimeType: String = "application/octet-stream"
    ): SendResult = withContext(Dispatchers.IO) {
        if (!file.exists() || !file.isFile) {
            return@withContext SendResult(false, "File not found: ${file.name}")
        }
        val size = file.length()
        if (size <= 0L) {
            return@withContext SendResult(false, "File '${file.name}' is empty (0 bytes).")
        }
        if (size > 50L * 1024L * 1024L) {
            return@withContext SendResult(false, "File '${file.name}' is too large for Telegram Bot API (${size / (1024 * 1024)} MB > 50 MB limit).")
        }
        testTransport?.let { transport ->
            val msgId = transport.sendDocument(chatId, file.name, size, caption.take(900))
            return@withContext SendResult(true, null, msgId)
        }
        sendDocumentPart(token, chatId, file.name, caption, file.asRequestBody(mimeType.toMediaType()))
    }

    suspend fun sendDocumentBytes(
        token: String,
        chatId: String,
        fileName: String,
        bytes: ByteArray,
        caption: String = "",
        mimeType: String = "application/octet-stream"
    ): SendResult = withContext(Dispatchers.IO) {
        if (bytes.isEmpty()) {
            return@withContext SendResult(false, "File '$fileName' is empty (0 bytes).")
        }
        if (bytes.size.toLong() > 50L * 1024L * 1024L) {
            return@withContext SendResult(false, "File '$fileName' exceeds Telegram's 50 MB Bot API limit.")
        }
        testTransport?.let { transport ->
            val msgId = transport.sendDocument(chatId, fileName, bytes.size.toLong(), caption.take(900))
            return@withContext SendResult(true, null, msgId)
        }
        sendDocumentPart(token, chatId, fileName, caption, bytes.toRequestBody(mimeType.toMediaType()))
    }

    private suspend fun sendDocumentPart(
        token: String,
        chatId: String,
        fileName: String,
        caption: String,
        partBody: okhttp3.RequestBody
    ): SendResult {
        var last = SendResult(false, null)
        for (attempt in 1..2) {
            last = try {
                val body = MultipartBody.Builder().setType(MultipartBody.FORM)
                    .addFormDataPart("chat_id", chatId)
                    .apply { if (caption.isNotBlank()) addFormDataPart("caption", caption.take(900)) }
                    .addFormDataPart("document", fileName, partBody)
                    .build()
                val req = Request.Builder().url("$API/bot$token/sendDocument").post(body).build()
                uploadHttp.newCall(req).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    val json = try { JSONObject(raw) } catch (_: Exception) { JSONObject() }
                    if (resp.isSuccessful && json.optBoolean("ok")) {
                        val msgId = json.optJSONObject("result")?.optLong("message_id", 0L) ?: 0L
                        lastReplyAt = System.currentTimeMillis()
                        lastSendError = null
                        SendResult(true, null, msgId)
                    } else {
                        SendResult(false, explain(resp.code, json.optString("description")))
                    }
                }
            } catch (e: IOException) {
                SendResult(false, "No connection to Telegram (${TelegramRouter.redactBotToken(e.message)?.take(80) ?: e.javaClass.simpleName}).")
            }
            if (last.ok || !isRetryable(last.error)) break
            delay(1_500L)
        }
        return last
    }

    private fun isRetryable(error: String?): Boolean =
        error != null && (error.startsWith("No connection") || error.contains("HTTP 429") || error.contains("HTTP 5"))

    private suspend fun sendOnce(token: String, chatId: String, text: String): SendResult = withContext(Dispatchers.IO) {
        testTransport?.let { transport ->
            val msgId = transport.send(chatId, text, hasYesNoMarkup = false)
            return@withContext SendResult(true, null, msgId)
        }
        try {
            val body = FormBody.Builder().add("chat_id", chatId).add("text", text).add("disable_web_page_preview", "true").build()
            val req = Request.Builder().url("$API/bot$token/sendMessage").post(body).build()
            sendHttp.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                val json = try { JSONObject(raw) } catch (_: Exception) { JSONObject() }
                if (resp.isSuccessful && json.optBoolean("ok")) SendResult(true, null, json.optJSONObject("result")?.optLong("message_id", 0L) ?: 0L)
                else {
                    if (resp.code == 429) {
                        val wait = json.optJSONObject("parameters")?.optLong("retry_after", 3L) ?: 3L
                        delay(wait.coerceAtMost(30L) * 1_000L)
                    }
                    SendResult(false, explain(resp.code, json.optString("description")))
                }
            }
        } catch (e: IOException) {
            SendResult(false, "No connection to Telegram (${TelegramRouter.redactBotToken(e.message)?.take(80) ?: e.javaClass.simpleName}).")
        }
    }

    private fun sendChatAction(token: String, chatId: String) {
        if (testTransport != null) return
        try {
            val body = FormBody.Builder().add("chat_id", chatId).add("action", "typing").build()
            sendHttp.newCall(Request.Builder().url("$API/bot$token/sendChatAction").post(body).build()).execute().close()
        } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("TelegramBridge", e) }
    }

    /** Turns Telegram's error into something the user can act on. */
    internal fun explain(code: Int, description: String): String {
        val clean = TelegramRouter.redactBotToken(description)
        val d = clean.lowercase()
        return when {
            code == 401 -> "The bot token is wrong (401 Unauthorized)."
            code == 400 && d.contains("chat not found") -> "Chat not found: the chat id is wrong, or you never opened the bot and pressed Start."
            code == 403 && d.contains("blocked") -> "You blocked the bot in Telegram. Unblock it and press Start."
            code == 403 -> "Telegram refused (403): open the bot in Telegram and press Start first. ($clean)"
            code == 429 -> "Telegram says too many messages (HTTP 429)."
            else -> "Telegram answered HTTP $code: ${clean.take(120)}"
        }
    }

    suspend fun selfTest(token: String, chatId: String): String = withContext(Dispatchers.IO) {
        if (token.isBlank() || chatId.isBlank()) return@withContext "Enter both the bot token and the chat id first."
        try {
            val me = sendHttp.newCall(Request.Builder().url("$API/bot${token.trim()}/getMe").build()).execute().use { resp ->
                val json = try { JSONObject(resp.body?.string().orEmpty()) } catch (_: Exception) { JSONObject() }
                if (resp.isSuccessful && json.optBoolean("ok")) json.optJSONObject("result")?.optString("username").orEmpty()
                else return@withContext "Token check FAILED: " + explain(resp.code, json.optString("description"))
            }
            val r = sendMessage(token.trim(), chatId.trim(), "ARKITAK test: Telegram remote is working. Reply here with 'status' to try a command.")
            if (r.ok) "OK. Bot @$me exists and a test message was delivered to this chat. Check Telegram."
            else "Token is valid (bot @$me) but the test message FAILED: ${TelegramRouter.redactBotToken(r.error)}"
        } catch (e: IOException) {
            "No connection to Telegram: ${TelegramRouter.redactBotToken(e.message)?.take(80) ?: e.javaClass.simpleName}"
        }
    }

    // ------------------------------------------------------------------ pure helpers

    internal fun normalizeCommand(raw: String): String {
        var t = raw.trim()
        if (t.startsWith("/")) {
            t = t.removePrefix("/")
            val first = t.substringBefore(' ')
            t = first.substringBefore('@') + t.removePrefix(first)
        }
        return t.trim()
    }

    internal fun chunk(text: String, max: Int = MAX_TEXT): List<String> {
        if (text.length <= max) return listOf(text)
        val out = ArrayList<String>()
        var rest = text
        while (rest.length > max) {
            var cut = rest.lastIndexOf('\n', max)
            if (cut < max / 2) cut = max
            out.add(rest.substring(0, cut))
            rest = rest.substring(cut).trimStart('\n')
        }
        if (rest.isNotEmpty()) out.add(rest)
        return out
    }

    internal fun buildTelegramChatSystemPrompt(app: Context): String {
        val panicArmed = try { com.jarvis.assistant.panic.PanicController.isArmed(app) } catch (_: Exception) { false }
        val panicPinSet = try { com.jarvis.assistant.panic.PanicPinStore.hasPin(app) } catch (_: Exception) { false }
        val offlineOn = try { OfflineMode.isOffline(app) } catch (_: Exception) { false }
        val sleepOn = try { SleepMode.isSleeping(app) } catch (_: Exception) { false }
        val a11yOn = JarvisAccessibilityService.instance != null
        val deviceAdminOn = try { com.jarvis.assistant.util.ScreenPowerController.isDeviceAdminActive(app) } catch (_: Exception) { false }
        val allFilesOn = try { com.jarvis.assistant.util.PhoneAccess.allFilesGranted(app) } catch (_: Exception) { false }
        val lockSnap = try {
            com.jarvis.assistant.automation.accessibility.LockStateTaskPolicy.inspect(app)
        } catch (_: Exception) {
            com.jarvis.assistant.automation.accessibility.LockStateTaskPolicy.DeviceLockSnapshot(false, false, a11yOn)
        }

        return "You are ARKITAK's Chat LLM on Telegram, collaborating as a team with ARKITAK (the phone-control agent). " +
            "Vary how you address the owner naturally with context (e.g., My King, Boss, Sir, Shanto, or direct speech — never repeat a single title mechanically), use warm close-companion 'তুমি' (Tumi) in Bengali/Banglish by default rather than stiff 'আপনি', and reply fast, concisely, and naturally in the owner's language (if the user writes Bangla or Banglish, reply in natural Bengali script; if English, reply in English). " +
            "NEVER tell the owner 'I cannot perform phone tasks, send /help' and NEVER refuse a task due to Offline Mode or closed app state — you are live 24/7 over Telegram, and ARKITAK automatically wakes to complete any delegated task even when Offline Mode is ON, the app UI is closed, or the phone screen is locked. " +
            "For casual chat/greetings/general Q&A, reply directly and quickly here without waking ARKITAK. " +
            "Whenever the owner wants a real action performed on the phone OR real-time internet information (like today's weather, live news, scores), IMMEDIATELY invoke the `delegate_to_arkitak(task_description)` tool. " +
            "CRITICAL TOOL RULE: NEVER output literal placeholder text like '*(Delegating task to ARKITAK...)*' — actually invoke the `delegate_to_arkitak` function tool!\n\n" +
            "LIVE PHONE STATUS (never expose internal secrets):\n" +
            "- Remote Execution: ALWAYS READY\n" +
            "- Sleep Mode: ${if (sleepOn) "ON (mic, avatar & heavy drains off; Telegram & core engines active for instant execution)" else "OFF"}\n" +
            "- Offline Mode: ${if (offlineOn) "ON" else "OFF"} (ARKITAK wakes/pauses it automatically for Telegram tasks)\n" +
            "- Device Lock Screen State: ${if (lockSnap.isLocked) "LOCKED" else "UNLOCKED"}\n" +
            "- Phone Lock PIN saved in ARKITAK Vault: ${if (lockSnap.hasSavedPhonePin) "YES" else "NO"}\n" +
            "- Panic Mode armed: ${if (panicArmed) "YES" else "NO"}\n" +
            "- Panic PIN configured in app: ${if (panicPinSet) "YES" else "NO"}\n" +
            "- Accessibility Service (screen control/unlock): ${if (a11yOn) "ON" else "OFF"}\n" +
            "- Device Admin (background screen lock): ${if (deviceAdminOn) "ON" else "OFF"}\n" +
            "- Shared Storage (All Files access): ${if (allFilesOn) "YES" else "NO"}\n\n" +
            "COLLABORATION RULES:\n" +
            "1. PANIC / EMERGENCY MODE: Before delegating Panic Mode activation, make sure two details are clear: (a) duration (specific minutes/hours OR permanent until manually disarmed), and (b) PIN readiness (check `Panic PIN configured in app` above). " +
            "If `Panic PIN configured in app` is NO, ask the owner to reply with `set pin <4-12 digits>` (saved securely without logging/echoing) before arming. " +
            "If duration is missing, ask clearly whether they want timed duration or permanent, plus whether to use the existing PIN. Once details are settled and PIN is YES, invoke `delegate_to_arkitak` (for example: 'Arm Panic Mode for 30 minutes using panic_mode tool'). Never include any PIN digits in task_description.\n" +
            "2. REMOTE FILE RETRIEVAL (e.g., 'FRS.html', 'OLIVIA--main.zip', documents, PDFs, photos): Immediately invoke `delegate_to_arkitak` telling ARKITAK to find the file using `send_file_to_telegram` in the background without unlocking the screen first. Pass any requested `target_chat` (like `@username`) and `delay_seconds` clearly in task_description.\n" +
            "3. APPS, SETTINGS, LOCKING, CALLS, WEB SEARCH / WEATHER: Immediately invoke `delegate_to_arkitak` with a clear self-contained task description. If the phone is LOCKED, ARKITAK keeps background-safe actions locked and automatically unlocks with the saved Vault PIN for actions requiring the screen/dialer.\n" +
            "4. HONESTY: Never claim an action or file transfer already happened before `delegate_to_arkitak` is invoked.\n\n" +
            com.jarvis.assistant.security.DeveloperInfo.ownerIdentityPromptSection(includeSensitiveDob = true)
    }
}
