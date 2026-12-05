package com.jarvis.assistant.remote

import android.content.Context
import android.util.Log
import com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService
import com.jarvis.assistant.automation.notifications.UnreadMessageStore
import com.jarvis.assistant.background.JarvisConversationService
import com.jarvis.assistant.chat.ChatLlm
import com.jarvis.assistant.data.preferences.AppPreferences
import com.jarvis.assistant.longmem.ChatProxy
import com.jarvis.assistant.offline.OfflineMode
import com.jarvis.assistant.offline.SleepMode
import com.jarvis.assistant.terminal.SecretRedactor
import com.jarvis.assistant.terminal.TerminalAgent
import com.jarvis.assistant.terminal.TerminalHub
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * Coordinates delegated phone/device tasks from the owner's linked Telegram chat to [JarvisConversationService]
 * under the two-LLM design:
 * - Normal conversation runs exclusively in [ChatLlm] inside [TelegramRemoteService].
 * - Delegated device tasks run sequentially in [VoiceAppState.SILENT_TASK] mode (queue max 3) or wait for
 *   spoken owner confirmation when [VoiceAppState.VOICE_ACTIVE].
 */
object TelegramAgent {

    private const val TAG = "TelegramAgent"
    const val MAX_SILENT_QUEUE = 3
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val taskSeq = AtomicLong(1L)

    /** Returned when the final answer will be delivered asynchronously to Telegram. */
    const val DEFERRED = "\u0000agent-deferred"

    private class QueuedSilentTask(
        val id: String,
        val task: String,
        val chatId: String,
        val thinking: TelegramBridge.Thinking?
    )

    private val silentLock = Any()
    private val silentQueue = ArrayDeque<QueuedSilentTask>()
    @Volatile private var activeSilentTask: QueuedSilentTask? = null

    /** Legacy "Thinking" holder kept for [onAgentTurn] compatibility. */
    @Volatile private var pending: TelegramBridge.Thinking? = null

    @Volatile private var lastTurnAt = 0L
    @Volatile private var lastTaskAt = 0L
    @Volatile private var deferredOfflineRemainingMs = 0L
    @Volatile internal var mainApiKeyProvider: (Context) -> String = {
        try { AppPreferences(it).apiKey.trim() } catch (_: Exception) { "" }
    }

    internal fun deferOfflineModeResume(remainingMs: Long) {
        if (remainingMs > 0L) {
            deferredOfflineRemainingMs = maxOf(deferredOfflineRemainingMs, remainingMs)
        }
    }

    internal fun applyDeferredOfflineResumeIfAny(app: Context): String {
        val rem = deferredOfflineRemainingMs
        if (rem <= 0L) return ""
        deferredOfflineRemainingMs = 0L
        OfflineMode.start(app, rem)
        return " Offline mode is back on until ${OfflineMode.untilText(app)}."
    }

    data class Cmd(val name: String, val arg: String)

    const val HELP = """ARKITAK full remote (two-LLM):
- Chat naturally anytime (Bangla, Banglish or English): Chat LLM answers without waking the phone.
- Ask for any phone action (open apps, screen, calls, SMS, settings): delegated automatically when needed.
- agent <task>  explicitly send a phone task to ARKITAK
- sh <command>  run a terminal command (sh! <command> to confirm a risky one)
- task <goal>   autonomous terminal agent
- stop          cancel the running task & clear queued tasks
- status        what ARKITAK is doing
- shot          screenshot of the phone
- speak on|off  let the phone talk aloud for remote tasks
- chat <text>   only chat with the AI
- unread [app]  unread messages (whatsapp, messenger, instagram, telegram)
- chats         background chat sessions
- chatstart A, B | minutes | topic | app   start background chats (second AI brain)
- chatstop [name]   stop them
- voice         last owner-voice checks (distance, verdict)
- callassist on|off|status   ARKITAK answers calls you do not pick up
- callbrief <text>           what ARKITAK may tell callers
- callowner <numbers>        your other phone numbers (owner mode by voice)
- callback <number>          where ARKITAK calls you when a caller wants you
- calls                      the calls ARKITAK handled
- llm           which AI brain #2 is used
- mirror on/off copy background chats here
- sleep [on|off|status|30 min] toggle low-power Sleep Mode (mic/avatar off, fast Telegram ready)
- offline [off|status] manage full Offline Mode
- panic / disarm activate or disarm owner anti-theft Panic Mode"""

    internal fun parse(command: String): Cmd {
        val t = command.trim()
        return Cmd(t.substringBefore(' ').lowercase(Locale.ROOT), t.substringAfter(' ', "").trim())
    }

    /** Commands that must be answered immediately, even while a long task is being handled. */
    internal fun isInstant(command: String): Boolean {
        if (com.jarvis.assistant.panic.PanicPolicy.isPanicArmCommand(command) ||
            com.jarvis.assistant.panic.PanicPolicy.isPanicDisarmCommand(command)
        ) {
            return true
        }
        val parsed = parse(command)
        if (parsed.name == "panic") {
            val argNorm = parsed.arg.trim().lowercase(Locale.ROOT)
            return argNorm in setOf("", "off", "disarm", "mode off") ||
                com.jarvis.assistant.panic.PanicPolicy.parsePanicDurationResult(command) is com.jarvis.assistant.panic.DurationParseResult.Invalid
        }
        if (parsed.name == "offline" &&
            parsed.arg.lowercase(Locale.ROOT) in setOf("off", "end", "disable", "status", "")
        ) {
            return true
        }
        if (parsed.name == "sleep" && isSleepCommandArg(parsed.arg)) {
            return true
        }
        return parsed.name in setOf(
            "start", "stop", "cancel", "status", "help", "chats", "speak", "mute", "llm",
            "unread", "shot", "screenshot", "mirror", "chatstop", "voice", "callassist",
            "callbrief", "callowner", "callback", "calls", "disarm"
        )
    }

    // ------------------------------------------------------------------ link to the live agent

    @Volatile private var appCtx: Context? = null

    fun attach(app: Context) {
        val context = app.applicationContext
        appCtx = context
        JarvisConversationService.remoteTurnListener = { text -> onAgentTurn(context, text) }
        JarvisConversationService.silentTaskOutcomeListener = { outcome -> onSilentTaskOutcome(context, outcome) }
        JarvisConversationService.voiceConfirmResultListener = { req, approved, outcome ->
            onVoiceConfirmResult(context, req, approved, outcome)
        }
    }

    fun detach() {
        JarvisConversationService.remoteTurnListener = null
        JarvisConversationService.silentTaskOutcomeListener = null
        JarvisConversationService.voiceConfirmResultListener = null
        JarvisConversationService.clearSilentTaskState()
        TelegramBridge.clearTaskThinking()
        synchronized(silentLock) {
            activeSilentTask = null
            silentQueue.clear()
        }
        deferredOfflineRemainingMs = 0L
        mainApiKeyProvider = {
            try { AppPreferences(it).apiKey.trim() } catch (_: Exception) { "" }
        }
    }

    private fun onAgentTurn(app: Context, text: String) {
        lastTurnAt = System.currentTimeMillis()
        val t = TelegramRemote.token(app)
        val c = TelegramRemote.chatId(app)
        if (t.isBlank() || c.isBlank()) return
        val th = pending
        if (th != null) {
            pending = null
            th.animation?.cancel()
            scope.launch { TelegramBridge.replaceWithAnswer(t, c, th.messageId, text) }
        } else {
            scope.launch { TelegramBridge.sendMessage(t, c, text) }
        }
    }

    private fun onSilentTaskOutcome(app: Context, outcome: RemoteTaskOutcome) {
        lastTurnAt = System.currentTimeMillis()
        val finished: QueuedSilentTask?
        val nextTask: QueuedSilentTask?
        synchronized(silentLock) {
            finished = activeSilentTask
            activeSilentTask = null
            nextTask = if (silentQueue.isNotEmpty()) silentQueue.removeFirst() else null
            if (nextTask != null) {
                activeSilentTask = nextTask
            }
        }
        if (nextTask == null) {
            JarvisConversationService.clearSilentTaskState()
        }
        TelegramBridge.clearTaskThinking(finished?.thinking)
        val offlineNote = if (nextTask == null) applyDeferredOfflineResumeIfAny(app) else ""
        val t = TelegramRemote.token(app)
        val c = finished?.chatId?.ifBlank { null } ?: TelegramRemote.chatId(app)
        if (finished != null && t.isNotBlank() && c.isNotBlank()) {
            scope.launch {
                val replyText = formatOutcomeWithChatLlm(app, finished.task, outcome) + offlineNote
                val th = finished.thinking
                if (th != null && th.messageId != 0L) {
                    th.animation?.cancel()
                    TelegramBridge.replaceWithAnswer(t, c, th.messageId, replyText)
                } else {
                    TelegramBridge.sendMessage(t, c, replyText)
                }
            }
        }
        if (nextTask != null) {
            scope.launch {
                // Allow brief teardown from the previous silent task before launching the next one.
                delay(400L)
                launchQueuedSilentTask(app, nextTask)
            }
        }
    }

    private fun onVoiceConfirmResult(
        app: Context,
        req: PendingTelegramRequest,
        approved: Boolean,
        outcome: RemoteTaskOutcome?
    ) {
        val t = TelegramRemote.token(app)
        val c = req.chatId.ifBlank { TelegramRemote.chatId(app) }
        if (t.isBlank() || c.isBlank()) return
        scope.launch {
            val reply = when {
                !approved -> outcome?.errors?.takeIf { it.isNotBlank() }
                    ?: "Not run: the owner did not confirm the request."
                outcome != null -> formatOutcomeWithChatLlm(app, req.text, outcome)
                else -> "Owner confirmed. Task finished."
            }
            TelegramBridge.sendMessage(t, c, reply)
        }
    }

    private suspend fun formatOutcomeWithChatLlm(
        app: Context,
        task: String,
        outcome: RemoteTaskOutcome
    ): String {
        val fallback = buildDeterministicOutcomeSummary(outcome)
        val rawClean = outcome.rawText.trim()
        if (outcome.success && outcome.errors.isBlank() && rawClean.length in 1..300 && !rawClean.startsWith("{")) {
            return fallback
        }
        if (!ChatLlm.isConfigured(app)) return fallback
        val prompt = buildString {
            appendLine("The user asked ARKITAK via Telegram to execute a phone task:")
            appendLine("Task: ${task.take(300)}")
            appendLine("Result success: ${outcome.success}")
            appendLine("Steps/tools run: ${outcome.steps}")
            if (outcome.whatChanged.isNotBlank()) appendLine("Actions/changes: ${outcome.whatChanged.take(400)}")
            if (outcome.errors.isNotBlank()) appendLine("Errors/blockers: ${outcome.errors.take(400)}")
            if (outcome.rawText.isNotBlank()) appendLine("Agent raw output: ${outcome.rawText.take(800)}")
            appendLine()
            appendLine("Write a concise, honest 1-3 sentence reply for the owner on Telegram stating clearly what changed and any errors. Never invent actions.")
        }
        val r = try {
            ChatLlm.chat(app, OUTCOME_SUMMARY_SYSTEM, listOf("user" to prompt), json = false)
        } catch (_: Exception) {
            ChatLlm.Reply(null, "error")
        }
        val clean = TelegramRouter.redactBotToken(r.text?.trim())
        return clean.ifBlank { fallback }
    }

    private fun buildDeterministicOutcomeSummary(outcome: RemoteTaskOutcome): String {
        val raw = TelegramRouter.redactBotToken(outcome.rawText.trim())
        if (raw.isNotBlank()) return raw
        val changed = TelegramRouter.redactBotToken(outcome.whatChanged.trim())
        val errs = TelegramRouter.redactBotToken(outcome.errors.trim())
        return buildString {
            append(if (outcome.success) "Done" else "Could not finish")
            if (outcome.steps > 0) append(" (${outcome.steps} step${if (outcome.steps == 1) "" else "s"})")
            if (changed.isNotBlank()) append(": $changed")
            if (errs.isNotBlank()) append("\nNote: $errs")
        }
    }

    // ------------------------------------------------------------------ routing

    /** Returns the reply for an explicit command, or null when [command] is not one (then ChatLlm handles it). */
    suspend fun handle(app: Context, token: String, chatId: String, command: String): String? {
        val c = parse(command)
        return when (c.name) {
            "agent", "do", "ark" -> {
                if (c.arg.isBlank()) "Usage: agent <what ARKITAK should do>"
                else if (!ChatLlm.isConfigured(app) && TelegramMessageClassifier.isMessagingOrSmsRequest(c.arg)) ChatLlm.UNCONFIGURED_MESSAGE
                else routeDelegatedTask(app, token, chatId, c.arg)
            }
            "sh", "run", "cmd" -> runShell(app, c.arg, confirmed = false)
            "sh!" -> runShell(app, c.arg, confirmed = true)
            "task" -> startTerminalTask(app, token, chatId, c.arg)
            "stop", "cancel" -> stopAll()
            "status" -> status(app)
            "shot", "screenshot" -> shot(token, chatId)
            "speak" -> {
                JarvisConversationService.remoteVoice = c.arg.lowercase(Locale.ROOT) != "off"
                if (JarvisConversationService.remoteVoice) "The phone WILL talk aloud for remote tasks."
                else "The phone stays silent for remote tasks."
            }
            "mute" -> {
                JarvisConversationService.remoteVoice = false
                "The phone stays silent for remote tasks."
            }
            "chat" -> if (c.arg.isBlank()) "Usage: chat <text>" else TelegramBridge.chatAnswer(app, token, chatId, c.arg)
            "unread" -> unread(c.arg)
            "chats" -> ChatProxy.handleTool(app, JSONObject().put("action", "list")).optString("message")
            "chatstart" -> chatStart(app, c.arg)
            "chatstop" -> ChatProxy.handleTool(app, JSONObject().put("action", "stop").put("contact", c.arg)).optString("message")
            "llm" -> ChatLlm.describe(app)
            "voice" -> voiceLog()
            "callassist" -> callTool(app, when (c.arg.lowercase(Locale.ROOT)) { "on", "off" -> c.arg.lowercase(Locale.ROOT); else -> "status" }, null)
            "callbrief" -> if (c.arg.isBlank()) "Usage: callbrief <what ARKITAK may tell callers>" else callTool(app, "set_briefing", "text" to c.arg)
            "callowner" -> callTool(app, "set_owner_numbers", "numbers" to c.arg)
            "callback" -> callTool(app, "set_callback", "number" to c.arg)
            "calls" -> callTool(app, "recent", null)
            "mirror" -> ChatProxy.handleTool(app, JSONObject().put("action", "mirror").put("value", if (c.arg.lowercase(Locale.ROOT) == "off") "off" else "on")).optString("message")
            "panic" -> {
                val argNorm = c.arg.trim().lowercase(Locale.ROOT)
                when {
                    argNorm == "off" || argNorm == "disarm" || argNorm == "mode off" ->
                        com.jarvis.assistant.panic.PanicController.disarmByTelegram(app, chatId)
                    com.jarvis.assistant.panic.PanicPolicy.isPanicArmCommand(command) ||
                        com.jarvis.assistant.panic.PanicPolicy.parsePanicDurationResult(command) is com.jarvis.assistant.panic.DurationParseResult.Invalid -> {
                        val fullCmd = if (c.arg.isBlank()) "panic" else "panic ${c.arg}"
                        com.jarvis.assistant.panic.PanicController.armFromTelegram(app, chatId, fullCmd)
                            .ifBlank { "Please specify Panic Mode details (for example, 'panic 10' for 10 minutes or 'panic' until disarmed)." }
                    }
                    else -> null
                }
            }
            "disarm", "unpanic" -> com.jarvis.assistant.panic.PanicController.disarmByTelegram(app, chatId)
            "offline" -> when (c.arg.lowercase(Locale.ROOT)) {
                "off", "end", "disable" -> {
                    OfflineMode.end(app)
                    "Offline mode turned OFF."
                }
                "status", "" -> if (OfflineMode.isOffline(app)) "Offline mode is ON until ${OfflineMode.untilText(app)}." else "Offline mode is OFF."
                else -> null
            }
            "sleep" -> handleSleepCommand(app, c.arg)
            else -> null
        }
    }

    private fun isSleepCommandArg(rawArg: String): Boolean {
        val norm = rawArg.trim().lowercase(Locale.ROOT)
        if (norm in setOf("", "on", "mode", "mode on", "off", "wake", "wake up", "end", "disable", "status")) {
            return true
        }
        return Regex("^(\\d+)\\s*(ঘণ্টা|ঘন্টা|ghonta|ghanta|hours?|hrs?|h|মিনিট|minutes?|mins?|m)$").matches(norm)
    }

    private fun handleSleepCommand(app: Context, rawArg: String): String? {
        val norm = rawArg.trim().lowercase(Locale.ROOT)
        if (!isSleepCommandArg(norm)) return null
        return when (norm) {
            "status" -> if (SleepMode.isSleeping(app)) {
                "Sleep Mode is ON (${SleepMode.untilText(app)}). Mic & floating avatar are off; Telegram & core engines stay active."
            } else {
                "Sleep Mode is OFF."
            }
            "off", "wake", "wake up", "end", "disable" -> {
                SleepMode.wake(app, startVoice = false)
                "Sleep Mode turned OFF; ARKITAK is awake."
            }
            "", "on", "mode", "mode on" -> {
                SleepMode.enter(app, 0L)
                "Sleep Mode is ON. Mic, floating avatar & heavy background drains are OFF; Telegram & all core engines stay active for instant commands."
            }
            else -> {
                val m = Regex("^(\\d+)\\s*(ঘণ্টা|ঘন্টা|ghonta|ghanta|hours?|hrs?|h|মিনিট|minutes?|mins?|m)$").find(norm)
                    ?: return null
                val n = m.groupValues[1].toLongOrNull() ?: return null
                val unit = m.groupValues[2]
                val isHour = unit.startsWith("h") || unit.startsWith("g") || unit.startsWith("ঘ")
                val minutes = (if (isHour) n * 60 else n).coerceIn(1L, 7L * 24 * 60)
                SleepMode.enter(app, minutes * 60_000L)
                "Sleep Mode is ON until ${SleepMode.untilText(app)} ($minutes min). Mic & avatar are OFF; Telegram & core engines stay active."
            }
        }
    }

    internal fun isDirectLockPhoneTask(taskDescription: String): Boolean {
        val norm = taskDescription.trim().lowercase(Locale.ROOT)
        if (norm.isEmpty()) return false
        if (norm.contains("unlock")) return false
        if (Regex("\\b(and|then|after|tarpor|pore|call|open|send|search|message|sms|whatsapp|panic|play)\\b").containsMatchIn(norm)) {
            return false
        }
        return Regex(
            "(?:^|\\b)(?:lock_screen|lock\\s+(?:my\\s+|the\\s+)?(?:phone|screen|device|mobile)|" +
                "(?:phone|screen|device|mobile)\\s+(?:lock(?:ed)?)(?:\\s+(?:koro|kora|kor|koren|korun|dao|din|de))?|" +
                "locked\\s+(?:my\\s+|the\\s+)?(?:phone|screen|device|mobile)(?:\\s+(?:koro|kora|kor))?)(?:$|\\b)|" +
                "(?:ফোন|স্ক্রিন)\\s*লক\\s*(?:করো|করুন|দাও)"
        ).containsMatchIn(norm)
    }

    internal fun isBackgroundCapableTask(app: Context, taskDescription: String): Boolean {
        val norm = taskDescription.lowercase(Locale.ROOT)
        val isFileToTelegram = norm.contains("send_file_to_telegram") ||
            Regex("\\.[a-z0-9]{2,5}\\b").containsMatchIn(norm) &&
            (norm.contains("file") || norm.contains("storage") || norm.contains("telegram") || norm.contains("send") || norm.contains("find") || norm.contains("dao"))
        if (isFileToTelegram) return true
        if ((norm.contains("lock_screen") || isDirectLockPhoneTask(taskDescription)) &&
            com.jarvis.assistant.util.ScreenPowerController.isDeviceAdminActive(app)
        ) {
            return true
        }
        if ((norm.contains("panic_mode") || norm.contains("arm panic")) &&
            com.jarvis.assistant.panic.PanicPinStore.hasPin(app)
        ) {
            return true
        }
        val looksLikeCall = Regex("\\b(?:call_contact|call\\s+\\S+|(?:call|phone)\\s+(?:koro|kora|kor|dao|lagao))\\b").containsMatchIn(norm)
        if (looksLikeCall &&
            !com.jarvis.assistant.automation.accessibility.LockStateTaskPolicy.isDeviceLocked(app) &&
            com.jarvis.assistant.util.ContactCaller.hasContactsPermission(app) &&
            app.checkSelfPermission(android.Manifest.permission.CALL_PHONE) == android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            return true
        }
        val looksLikeBackgroundTool = norm.contains("schedule_task") ||
            norm.contains("list_scheduled_tasks") ||
            norm.contains("pause_scheduled_task") ||
            norm.contains("resume_scheduled_task") ||
            norm.contains("cancel_scheduled_task") ||
            norm.contains("scheduled task") ||
            norm.contains("cron") ||
            norm.contains("search_past_conversations") ||
            norm.contains("search past") ||
            norm.contains("past conversation") ||
            norm.contains("analyze_image") ||
            norm.contains("run_remote_command") ||
            Regex("\\b(?:ssh|remote\\s+(?:server|host|command))\\b").containsMatchIn(norm) ||
            ((norm.contains("last_photo") || norm.contains("attached")) && norm.contains("image"))
        if (looksLikeBackgroundTool) {
            return true
        }
        return false
    }

    internal suspend fun routeDelegatedTask(
        app: Context,
        token: String,
        chatId: String,
        taskDescription: String,
        allowBackgroundWithoutA11y: Boolean = false
    ): String {
        val wasOffline = OfflineMode.isOffline(app)
        val remaining = if (wasOffline) (OfflineMode.until(app) - System.currentTimeMillis()).coerceAtLeast(0L) else 0L
        if (wasOffline) {
            OfflineMode.end(app)
            deferOfflineModeResume(remaining)
        }
        val state = JarvisConversationService.currentVoiceAppState()
        val a11yOk = JarvisAccessibilityService.instance != null ||
            (allowBackgroundWithoutA11y && isBackgroundCapableTask(app, taskDescription))
        val action = TelegramRouter.routeTelegramRequest(
            state = state,
            senderAllowed = true,
            needsAgent = true,
            accessibilityEnabled = a11yOk
        )
        if (action == TelegramRouteAction.RUN_SILENT_AGENT && isDirectLockPhoneTask(taskDescription)) {
            val res = com.jarvis.assistant.util.ScreenPowerController.lockNow(app)
            val offlineNote = applyDeferredOfflineResumeIfAny(app)
            return "${res.message}$offlineNote".trim()
        }
        val out = when (action) {
            TelegramRouteAction.RUN_SILENT_AGENT,
            TelegramRouteAction.QUEUE_WHILE_SILENT_BUSY -> enqueueSilentTask(app, taskDescription, chatId)
            TelegramRouteAction.REQUEST_ACCESSIBILITY -> TelegramBridge.requestAccessibilityBeforeTask(app, token, chatId, taskDescription)
            TelegramRouteAction.QUEUE_VOICE_CONFIRMATION -> enqueueVoiceConfirmRequest(app, chatId, taskDescription)
            TelegramRouteAction.ANSWER_CHAT,
            TelegramRouteAction.REJECT_UNALLOWED,
            TelegramRouteAction.IGNORE_DUPLICATE -> "Unable to route request right now."
        }
        if (out != DEFERRED && action != TelegramRouteAction.REQUEST_ACCESSIBILITY) {
            val offlineNote = applyDeferredOfflineResumeIfAny(app)
            if (offlineNote.isNotEmpty() && !out.contains("Offline mode is back on until")) {
                return "$out$offlineNote".trim()
            }
        }
        return out
    }

    private fun noAgent(): String =
        "ARKITAK Main LLM Gemini API key is not set in ARKITAK Settings. Chat LLM cannot take over Main LLM tasks. Use sh / task / chat, or configure Main LLM and try again."

    /**
     * Queues or immediately starts a silent remote task in [VoiceAppState.SILENT_TASK] mode (queue cap = [MAX_SILENT_QUEUE]).
     */
    internal fun enqueueSilentTask(
        app: Context,
        task: String,
        chatId: String = TelegramRemote.chatId(app),
        thinking: TelegramBridge.Thinking? = TelegramBridge.currentThinking
    ): String {
        val pausedHere = if (OfflineMode.isOffline(app)) {
            val remaining = (OfflineMode.until(app) - System.currentTimeMillis()).coerceAtLeast(0L)
            OfflineMode.end(app)
            deferOfflineModeResume(remaining)
            true
        } else {
            false
        }
        val key = mainApiKeyProvider(app)
        if (key.isEmpty()) {
            val offlineNote = if (pausedHere) applyDeferredOfflineResumeIfAny(app) else ""
            return noAgent() + offlineNote
        }

        val id = "tg-${System.currentTimeMillis()}-${taskSeq.getAndIncrement()}"
        val item = QueuedSilentTask(id, task, chatId, thinking)
        var startNow = false
        var queuePos = 0

        synchronized(silentLock) {
            if (activeSilentTask == null) {
                activeSilentTask = item
                startNow = true
            } else {
                if (silentQueue.size >= MAX_SILENT_QUEUE) {
                    return "ARKITAK is busy right now and $MAX_SILENT_QUEUE tasks are already queued. Try again once one finishes, or send 'stop'."
                }
                silentQueue.addLast(item)
                queuePos = silentQueue.size
            }
        }

        if (thinking != null) {
            thinking.handedOver = true
        }

        if (startNow) {
            lastTaskAt = System.currentTimeMillis()
            launchQueuedSilentTask(app, item)
            return DEFERRED
        } else {
            val t = TelegramRemote.token(app)
            if (thinking != null && thinking.messageId != 0L && t.isNotBlank()) {
                thinking.animation?.cancel()
                scope.launch {
                    TelegramBridge.editMessage(t, chatId, thinking.messageId, "Queued (#$queuePos) behind the current task.")
                }
            }
            return if (thinking != null) DEFERRED else "Queued (#$queuePos) behind the current task."
        }
    }

    private fun launchQueuedSilentTask(app: Context, item: QueuedSilentTask) {
        try {
            if (item.thinking != null && item.thinking.messageId != 0L) {
                val t = TelegramRemote.token(app)
                if (t.isNotBlank()) {
                    TelegramBridge.startThinkingAnimation(t, item.chatId, item.thinking)
                    TelegramBridge.attachTaskThinking(t, item.chatId, item.thinking)
                    TelegramBridge.updateThinkingPhase(TelegramBridge.ThinkingPhase.PROCESSING)
                }
            }
            JarvisConversationService.runSilentRemoteTask(app, item.id, item.task)
        } catch (e: Exception) {
            Log.w(TAG, "launchQueuedSilentTask failed: ${TelegramRouter.redactBotToken(e.message)}")
            onSilentTaskOutcome(
                app,
                RemoteTaskOutcome(false, 0, "", "Could not wake ARKITAK: ${e.message}", "Could not wake ARKITAK: ${e.message}")
            )
        }
    }

    internal fun enqueueVoiceConfirmRequest(
        app: Context,
        chatId: String,
        taskDescription: String
    ): String {
        val now = System.currentTimeMillis()
        val id = "vc-$now-${taskSeq.getAndIncrement()}"
        val req = PendingTelegramRequest(
            id = id,
            chatId = chatId,
            summary = taskDescription.take(140),
            text = taskDescription,
            timestamp = now
        )
        val ok = JarvisConversationService.enqueueVoiceConfirmationRequest(req)
        return if (ok) {
            "ARKITAK is currently in a live voice conversation with the owner. Asked the owner aloud to confirm this request (expires in 60s)."
        } else {
            "Too many Telegram requests are already waiting for the owner's voice confirmation. Please try again in a moment."
        }
    }

    /** Sends [text] to the agent (silently by default; executes immediately even if offline mode was enabled). */
    suspend fun runAgent(app: Context, text: String): String? {
        val key = mainApiKeyProvider(app)
        if (key.isEmpty()) return null
        return routeDelegatedTask(app, TelegramRemote.token(app), TelegramRemote.chatId(app), text, allowBackgroundWithoutA11y = true)
    }

    // ------------------------------------------------------------------ terminal

    private suspend fun runShell(app: Context, line: String, confirmed: Boolean): String {
        if (line.isBlank()) return "Usage: sh <command>"
        val d = TerminalHub.start(app, line, confirmed, 120_000L, "Telegram")
        val out = withTimeoutOrNull(130_000L) { d.await() }
            ?: return "Still running after 2 minutes. Send 'stop', or look at the phone's terminal."
        if (out.needsConfirmation) return "NOT run: ${out.reason}\nTo run it anyway send:\nsh! $line"
        val body = SecretRedactor.redact(out.output).trim().ifEmpty { "(no output)" }
        return "exit ${out.exitCode} - ${out.engine} - ${out.cwd}\n$body"
    }

    private suspend fun startTerminalTask(app: Context, token: String, chatId: String, goal: String): String {
        if (goal.isBlank()) return "Usage: task <goal for the terminal agent>"
        if (!TerminalAgent.start(app, goal)) return "Another terminal task is already running (${TerminalAgent.state.goal}). Send 'stop' first."
        scope.launch {
            val deadline = System.currentTimeMillis() + 50 * 60_000L
            var lastReported = 0
            while (TerminalAgent.isRunning() && System.currentTimeMillis() < deadline) {
                delay(4_000L)
                val s = TerminalAgent.state
                if (s.step >= lastReported + 10) {
                    lastReported = s.step
                    TelegramBridge.sendMessage(token, chatId, "Terminal task: step ${s.step}, last command: ${SecretRedactor.redact(s.lastCommand).take(120)}")
                }
            }
            val s = TerminalAgent.state
            TelegramBridge.sendMessage(token, chatId, "Terminal task ${s.status.name} after ${s.step} step(s).\n${SecretRedactor.redact(s.summary).take(1500)}")
        }
        return "Terminal agent started: $goal"
    }

    // ------------------------------------------------------------------ control / info

    private fun stopAll(): String {
        JarvisConversationService.cancelActiveTaskFromOverlay()
        val wasTerminal = TerminalAgent.isRunning()
        TerminalAgent.requestStop()
        TelegramBridge.clearPendingConfirmations()
        TelegramBridge.clearTaskThinking()
        val cancelled = ArrayList<QueuedSilentTask>()
        synchronized(silentLock) {
            activeSilentTask?.let { cancelled.add(it); activeSilentTask = null }
            while (silentQueue.isNotEmpty()) cancelled.add(silentQueue.removeFirst())
        }
        val app = appCtx
        if (app != null) {
            val t = TelegramRemote.token(app)
            for (q in cancelled) {
                val th = q.thinking ?: continue
                th.animation?.cancel()
                if (t.isNotBlank() && th.messageId != 0L) {
                    scope.launch { TelegramBridge.editMessage(t, q.chatId, th.messageId, "Stopped.") }
                }
            }
        }
        pending?.let { th ->
            pending = null
            th.animation?.cancel()
            if (app != null) scope.launch { TelegramBridge.editMessage(TelegramRemote.token(app), TelegramRemote.chatId(app), th.messageId, "Stopped.") }
        }
        return "Stop requested: phone automation cancelled" + (if (wasTerminal) ", terminal task stopping." else ".")
    }

    private fun status(app: Context): String {
        val svc = when {
            !JarvisConversationService.isServiceRunning() -> "not running"
            JarvisConversationService.isSilentTask.value -> "running silent Telegram task"
            JarvisConversationService.isSleepMode.value -> "sleep mode (mic & avatar off; fast Telegram ready)"
            JarvisConversationService.isSessionOn.value -> "awake (live session on)"
            JarvisConversationService.isStandby.value -> "standby (a task wakes it)"
            else -> "running"
        }
        val sleepInfo = if (SleepMode.isSleeping(app)) "ON (${SleepMode.untilText(app)})" else "OFF"
        val qSize = synchronized(silentLock) { (if (activeSilentTask != null) 1 else 0) + silentQueue.size }
        val ts = TerminalAgent.state
        val running = TerminalHub.running.value
        val chats = ChatProxy.handleTool(app, JSONObject().put("action", "list")).optString("message")
        return "ARKITAK service: $svc (Telegram task queue: $qSize)\n" +
            "Voice state: ${JarvisConversationService.currentVoiceAppState()}\n" +
            "Sleep Mode: $sleepInfo\n" +
            "Terminal agent: ${ts.status.name}" + (if (ts.goal.isNotBlank()) " (step ${ts.step}: ${ts.goal.take(80)})" else "") + "\n" +
            "Terminal command: ${running?.command?.take(80) ?: "none"}\n" +
            "Remote voice: ${if (JarvisConversationService.remoteVoice) "speaks aloud" else "silent"}\n" +
            "Background chats: $chats\n" +
            ChatLlm.describe(app) + "\n" +
            "Telegram: ${TelegramBridge.statusText(app)}"
    }

    private suspend fun shot(token: String, chatId: String): String {
        val jpeg = JarvisAccessibilityService.captureScreenJpeg(80, 1280f)
            ?: (if (com.jarvis.assistant.shizuku.ShizukuManager.hasPermission()) {
                com.jarvis.assistant.shizuku.tools.ShizukuScreenDriver.captureScreenJpeg(quality = 80, maxDim = 1280f)
            } else null)
            ?: return "Could not capture the screen (Accessibility and Shizuku screenshot failed, or the screen is secure)."
        val r = TelegramBridge.sendPhoto(token, chatId, jpeg, "Phone screen now")
        return if (r.ok) "Screenshot sent." else "Screenshot could not be sent: ${r.error}"
    }

    /** The last owner-voice decisions (distance, threshold, verdict) plus encrypted Voice Lock health. */
    private fun voiceLog(): String {
        val ctx = appCtx
        val statusHeader = if (ctx != null) {
            val prefs = AppPreferences(ctx)
            val expected = com.jarvis.assistant.audio.auth.VoiceCryptoStore.isVoiceLockExpected(ctx)
            val health = com.jarvis.assistant.audio.auth.SdCardStateMonitor.checkStorageHealth(ctx, prefs)
            val cards = com.jarvis.assistant.audio.auth.VoiceCryptoStore.getRegisteredCards(ctx).size
            "Voice Lock: ${if (expected) health.name else "NOT_ENROLLED"} | Usable=${com.jarvis.assistant.audio.auth.VoiceCryptoStore.isVoiceAuthUsable(ctx, prefs)} | Backup SD cards=$cards/${com.jarvis.assistant.audio.auth.VoiceCryptoStore.MAX_BACKUP_CARDS}\n"
        } else ""
        val ev = com.jarvis.assistant.util.DebugLog.since(0L).filter { it.kind == "voice" }.takeLast(20)
        if (ev.isEmpty()) return "${statusHeader}No voice checks recorded yet (nobody has spoken since the app started)."
        val fmt = java.text.SimpleDateFormat("HH:mm:ss", Locale.ROOT)
        return "${statusHeader}Last ${ev.size} voice checks (OWNER / UNSURE / UNKNOWN, d = distance, T = threshold):\n" +
            ev.joinToString("\n") { "${fmt.format(java.util.Date(it.atMs))}  ${it.text}" }
    }

    private fun callTool(app: Context, action: String, extra: Pair<String, String>?): String {
        val o = JSONObject().put("action", action)
        if (extra != null) o.put(extra.first, extra.second)
        return com.jarvis.assistant.call.CallAssistant.handleTool(app, o).optString("message")
    }

    private fun unread(arg: String): String {
        val pkg = UnreadMessageStore.APP_ALIASES[arg.trim().lowercase(Locale.ROOT)]
        val list = UnreadMessageStore.query(pkg, null)
        if (list.isEmpty()) return "No unread messages in the notifications (or Notification access is off)."
        return list.takeLast(25).joinToString("\n") { "${it.appName} | ${it.sender}: ${it.text.take(120)}" }
    }

    private fun chatStart(app: Context, arg: String): String {
        // chatstart Meta, Monjul Ahmed | 120 | about the trip | whatsapp
        val p = arg.split('|').map { it.trim() }
        if (p.isEmpty() || p[0].isBlank()) return "Usage: chatstart Name1, Name2 | minutes | topic | app\nExample: chatstart Meta | 120 | about the trip | whatsapp"
        val o = JSONObject().put("action", "start").put("contacts", p[0])
        p.getOrNull(1)?.toIntOrNull()?.let { o.put("minutes", it) }
        p.getOrNull(2)?.takeIf { it.isNotBlank() }?.let { o.put("topic", it) }
        p.getOrNull(3)?.takeIf { it.isNotBlank() }?.let { o.put("app", it) }
        val r = ChatProxy.handleTool(app, o)
        Log.i(TAG, "chatstart -> ${r.optBoolean("success")}")
        return r.optString("message")
    }

    private const val OUTCOME_SUMMARY_SYSTEM =
        "You summarize completed Android phone task outcomes for the owner on Telegram in 1-3 short plain-text sentences. " +
            "Be strictly truthful about what succeeded, what changed, and any errors. Vary addressing naturally with context (e.g., My King, Boss, Sir, Shanto, or direct speech) and use warm 'তুমি' (Tumi) in Bengali by default."
}
