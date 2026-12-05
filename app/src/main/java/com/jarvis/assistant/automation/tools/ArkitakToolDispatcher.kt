package com.jarvis.assistant.automation.tools

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.apis.PublicApis
import com.jarvis.assistant.audio.auth.SdCardStateMonitor
import com.jarvis.assistant.audio.auth.VoiceCryptoStore
import com.jarvis.assistant.audio.auth.VoiceSecurityNotifier
import com.jarvis.assistant.audio.auth.VoiceTrainingSessionManager
import com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService
import com.jarvis.assistant.automation.accessibility.UnlockEngine
import com.jarvis.assistant.automation.agent.AgentTaskEngine
import com.jarvis.assistant.automation.agent.AutonomousIntelligenceEngine
import com.jarvis.assistant.automation.agent.AutonomousToolPlanner
import com.jarvis.assistant.automation.agent.DelegatedPlanOutcome
import com.jarvis.assistant.automation.agent.SubTaskPlanOrchestrator
import com.jarvis.assistant.automation.browser.BrowserAutomationEngine
import com.jarvis.assistant.automation.learn.LearnRecorder
import com.jarvis.assistant.automation.music.MusicAppController
import com.jarvis.assistant.automation.nickname.NicknameFinder
import com.jarvis.assistant.automation.notifications.ArkitakNotificationListenerService
import com.jarvis.assistant.automation.notifications.UnreadMessageStore
import com.jarvis.assistant.automation.scheduler.CronJobTools
import com.jarvis.assistant.automation.social.SocialAppScanner
import com.jarvis.assistant.automation.youtube.YouTubeController
import com.jarvis.assistant.background.KeepAlive
import com.jarvis.assistant.call.CallAssistant
import com.jarvis.assistant.chat.ChatLlm
import com.jarvis.assistant.data.memory.SdCardMemory
import com.jarvis.assistant.data.model.GeminiConstants
import com.jarvis.assistant.data.preferences.AppPreferences
import com.arkitak.guardian.agent.GuardianToolRegistry
import com.jarvis.assistant.gaming.GamingTools
import com.jarvis.assistant.lifemonitor.LifeMonitorTools
import com.jarvis.assistant.longmem.ChatProxy
import com.jarvis.assistant.longmem.LongMemory
import com.jarvis.assistant.longmem.LongMemoryTools
import com.jarvis.assistant.offline.ChatWindowActivity
import com.jarvis.assistant.offline.OfflineMode
import com.jarvis.assistant.offline.SleepMode
import com.jarvis.assistant.panic.PanicController
import com.jarvis.assistant.powerguard.PowerGuard
import com.jarvis.assistant.remote.TelegramRemote
import com.jarvis.assistant.selfimprove.SelfImprove
import com.jarvis.assistant.shizuku.ShizukuPermissionManager
import com.jarvis.assistant.shizuku.ShizukuTool
import com.jarvis.assistant.shizuku.tools.ShizukuSkillTools
import com.jarvis.assistant.terminal.TerminalActivity
import com.jarvis.assistant.terminal.TerminalAgent
import com.jarvis.assistant.terminal.TerminalHub
import com.jarvis.assistant.terminal.ssh.SshCommandRunner
import com.jarvis.assistant.thermal.ThermalGuard
import com.jarvis.assistant.ui.camera.CameraLook
import com.jarvis.assistant.ui.camera.VisionAnalyzeTool
import com.jarvis.assistant.util.ActivityLauncherHelper
import com.jarvis.assistant.util.AppLauncher
import com.jarvis.assistant.util.BuiltInChromeEngine
import com.jarvis.assistant.util.ContactCaller
import com.jarvis.assistant.util.DebugLog
import com.jarvis.assistant.util.DeviceControl
import com.jarvis.assistant.util.DeviceLocation
import com.jarvis.assistant.util.DeviceTools
import com.jarvis.assistant.util.ErrorLog
import com.jarvis.assistant.util.FeatureHealth
import com.jarvis.assistant.util.LearnedTasks
import com.jarvis.assistant.util.PhoneAccess
import com.jarvis.assistant.util.PowerSettings
import com.jarvis.assistant.util.ScreenPowerController
import com.jarvis.assistant.util.TelegramOpener
import com.jarvis.assistant.util.WebDirectResolver
import com.jarvis.assistant.util.WhatsAppMessenger
import com.jarvis.assistant.vision.ScreenMonitorTool
import com.jarvis.assistant.vision.ScreenVision
import com.jarvis.assistant.vision.UiGroundingEngine
import com.jarvis.assistant.vision.VisualTaskOrchestrator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Shared autonomous tool execution engine for ARKITAK.
 *
 * Ensures EVERY declared tool in [ArkitakToolCatalog] is genuinely usable across:
 * - Gemini Live voice/session (`JarvisConversationService`)
 * - REST text chat fallback (`GeminiText.chatWithTools`)
 * - Fullscreen App Blocker / Guardian Pause (`GuardianBlockActivity`)
 * - Android Text Selection "Ask ARKITAK" (`ProcessTextAskActivity`)
 * - Autonomous planners, batch execution, and background agents
 */
object ArkitakToolDispatcher {

    private const val TAG = "ArkitakToolDispatcher"

    enum class Origin {
        LIVE_VOICE,
        REST_CHAT,
        BLOCKER_CHAT,
        PROCESS_TEXT,
        AUTONOMOUS_AGENT,
        REMOTE_BRIDGE
    }

    interface ServiceHooks {
        fun flushAudioPlayback() {}
        fun abandonAudioDuckFocus() {}
        fun scheduleDelayedRestart(delayMs: Long) {}
        fun scheduleDelayedFullStop(delayMs: Long) {}
        fun scheduleDelayedEnterSleep(delayMs: Long, durationMs: Long = 0L) {}
        fun minimizeToHomeAndStandby(): Boolean = false
        fun currentTurnUserText(): String = ""
        fun isAutonomousTaskRunning(): Boolean = false
        fun isSilentTask(): Boolean = false
        fun autonomousTaskGoal(): String = ""
        fun expectedPackageForTask(goal: String): String? = null
        fun onDelegatedPlanOutcome(outcome: DelegatedPlanOutcome) {}
    }

    private val defaultHooks = object : ServiceHooks {}
    private val dispatcherScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val STRICT_VOICE_ONLY_TOOLS = setOf("unlock_phone", "unlock_app", "vault_list", "open_vault")
    private val STRICT_SENSITIVE_TOOLS = setOf(
        "send_sms", "read_sms", "read_call_log", "add_contact", "call_control",
        "file_manager", "send_file_to_telegram", "permission_center", "unlock_phone", "unlock_app",
        "vault_list", "open_vault", "shizuku", "grant_shizuku_access", "deny_shizuku_access",
        "shizuku_system_control", "shizuku_app_intelligence", "shizuku_permissions_audit",
        "shizuku_hardware_battery", "shizuku_storage_network", "shizuku_diagnostics_ui_media",
        "shizuku_automation", "run_remote_command", "gaming_app_freeze", "gaming_command_center",
        "guardian_unblock_app", "guardian_end_focus", "guardian_remove_website_rule"
    )
    private val TRAINING_ALLOWED_TOOLS = setOf("voice_auth_status", "read_error_log", "tool_registry")

    /**
     * Full standalone execution path for headless / REST / Blocker / ProcessText / Autonomous turns.
     * Supports 100% of [ArkitakToolCatalog.allDeclarations].
     */
    suspend fun execute(
        ctx: Context,
        name: String,
        args: JSONObject = JSONObject(),
        origin: Origin = Origin.REST_CHAT,
        ownerVerified: Boolean = true,
        hooks: ServiceHooks = defaultHooks,
        depth: Int = 0
    ): JSONObject {
        val appCtx = ctx.applicationContext
        val app = (appCtx as? JarvisApp)?.also { runCatching { it.ensureInit() } }
        val prefs = app?.preferences ?: AppPreferences(appCtx)

        if (VoiceTrainingSessionManager.isTrainingActive(appCtx) && name !in TRAINING_ALLOWED_TOOLS) {
            return JSONObject().apply {
                put("success", false)
                put("training_active", true)
                put("message", "Voice Training mode is currently active. Complete ('Voice training done') or cancel training before running other tools.")
            }
        }

        if (!ownerVerified && name in STRICT_SENSITIVE_TOOLS) {
            return JSONObject().apply {
                put("success", false)
                put("verified", false)
                put("blocked_by_owner_gate", true)
                put("message", "This sensitive action requires owner verification before executing.")
            }
        }

        if (origin == Origin.LIVE_VOICE && !hooks.isSilentTask() && name in STRICT_VOICE_ONLY_TOOLS &&
            prefs.isOwnerVoiceEnabled && prefs.hasOwnerVoiceProfile() && !ownerVerified
        ) {
            return JSONObject().apply {
                put("success", false)
                put("message", "Unlocking needs the owner's voice to be verified first. Nothing was done. Ask the owner to say it again.")
            }
        }

        val result = executeStandaloneCore(
            appCtx = appCtx,
            app = app,
            prefs = prefs,
            name = name,
            args = args,
            origin = origin,
            ownerVerified = ownerVerified,
            hooks = hooks,
            depth = depth
        )

        val ok = result.optBoolean("success", true) && !result.has("error")
        runCatching {
            DebugLog.add("tool_result", "$name: ${result.optString("message", "").take(120)}", ok = ok)
        }
        runCatching {
            SelfImprove.onTool(appCtx, name, ok, result.optString("message", ""))
        }
        if (name in LongMemory.AUDITED_TOOLS) {
            runCatching {
                LongMemory.audit(appCtx, name, ok, result.optString("message", ""))
            }
        }
        return result
    }

    /**
     * Executes any non-Live-stateful standalone tool without adding duplicate audit entries
     * (used by [com.jarvis.assistant.background.JarvisConversationService] which does its own tail logging).
     */
    internal suspend fun executeStandaloneForService(
        appCtx: Context,
        app: JarvisApp?,
        prefs: AppPreferences,
        name: String,
        args: JSONObject,
        ownerVerified: Boolean,
        isSilentTask: Boolean,
        hooks: ServiceHooks
    ): JSONObject {
        if (!isSilentTask && name in STRICT_VOICE_ONLY_TOOLS &&
            prefs.isOwnerVoiceEnabled && prefs.hasOwnerVoiceProfile() && !ownerVerified
        ) {
            return JSONObject().apply {
                put("success", false)
                put("message", "Unlocking needs the owner's voice to be verified first. Nothing was done. Ask the owner to say it again.")
            }
        }
        return executeStandaloneCore(
            appCtx = appCtx,
            app = app,
            prefs = prefs,
            name = name,
            args = args,
            origin = Origin.LIVE_VOICE,
            ownerVerified = ownerVerified,
            hooks = hooks,
            depth = 0
        )
    }

    private suspend fun executeStandaloneCore(
        appCtx: Context,
        app: JarvisApp?,
        prefs: AppPreferences,
        name: String,
        args: JSONObject,
        origin: Origin,
        ownerVerified: Boolean,
        hooks: ServiceHooks,
        depth: Int
    ): JSONObject {
        val result = JSONObject()

        when (name) {
            // ── App Launching & Navigation ─────────────────────────────────
            "open_app" -> {
                val appName = args.optString("app_name", "").trim()
                val appNumber = if (args.has("app_number")) args.optInt("app_number", 1) else null
                val directWebUrl = runCatching { app?.phoneControlManager?.parseTargetUrl(appName) }.getOrNull()
                if (directWebUrl != null && app != null) {
                    val ok = AgentTaskEngine.executeUiMutation("open-url:$directWebUrl") {
                        app.phoneControlManager.openUrlsInChromeTabs(listOf(directWebUrl))
                    }
                    result.put("success", ok)
                    result.put("verified", ok)
                    result.put("message", if (ok) "Opened $directWebUrl in Chrome." else "Could not open $directWebUrl.")
                } else {
                    val launched = AgentTaskEngine.executeUiMutation("open-app:$appName") {
                        AppLauncher.launchApp(appCtx, appName, appNumber)
                    }
                    result.put("success", launched)
                    result.put("verified", launched)
                    result.put("message", if (launched) "Opened $appName app." else "Could not find or open $appName.")
                    if (launched) {
                        val summary = runCatching { VisualTaskOrchestrator.getInstance().inspectScreen(waitForContent = false) }.getOrDefault("")
                        if (summary.isNotBlank()) result.put("current_screen_elements", summary)
                    }
                }
            }

            "open_chat_window" -> {
                try {
                    ChatWindowActivity.open(appCtx)
                    result.put("success", true)
                    result.put("message", "Text chat window opened on screen.")
                } catch (e: Exception) {
                    result.put("success", false)
                    result.put("message", "Could not open the chat window: ${e.message}")
                }
            }

            "go_offline_mode" -> {
                val minutes = args.optInt("minutes", 0).coerceIn(0, 7 * 24 * 60)
                if (minutes <= 0) {
                    result.put("success", false)
                    result.put("message", "Ask the user how long ARKITAK should stay offline (hours or minutes).")
                } else {
                    val until = OfflineMode.start(appCtx, minutes * 60_000L)
                    val at = SimpleDateFormat("hh:mm a", Locale.getDefault()).format(Date(until))
                    result.put("success", true)
                    result.put("message", "Offline text-only mode active until $at ($minutes minutes). Voice switches off briefly.")
                    hooks.scheduleDelayedFullStop(7_000L)
                }
            }

            "sleep_mode" -> {
                val act = args.optString("action", "on").trim().lowercase(Locale.ROOT)
                when (act) {
                    "off", "wake", "disable" -> {
                        val wakeToVoice = origin == Origin.LIVE_VOICE && !hooks.isSilentTask()
                        SleepMode.wake(appCtx, startVoice = wakeToVoice)
                        result.put("success", true)
                        result.put("sleeping", false)
                        result.put("message", "Sleep Mode turned OFF; ARKITAK is awake.")
                    }
                    "status" -> {
                        val on = SleepMode.isSleeping(appCtx)
                        result.put("success", true)
                        result.put("sleeping", on)
                        result.put(
                            "message",
                            if (on) "Sleep Mode is ON (${SleepMode.untilText(appCtx)}). Mic & avatar off; Telegram & core engines active."
                            else "Sleep Mode is OFF."
                        )
                    }
                    else -> {
                        val minutes = args.optInt("minutes", 0).coerceIn(0, 7 * 24 * 60)
                        val durMs = if (minutes > 0) minutes * 60_000L else 0L
                        val until = SleepMode.markSleepState(appCtx, durMs)
                        val untilLabel = if (until > 0L) {
                            SimpleDateFormat("hh:mm a", Locale.getDefault()).format(Date(until))
                        } else {
                            "manually woken"
                        }
                        if (origin == Origin.LIVE_VOICE) {
                            hooks.scheduleDelayedEnterSleep(
                                delayMs = if (hooks.isSilentTask()) 200L else 4_500L,
                                durationMs = durMs
                            )
                        } else {
                            SleepMode.enter(appCtx, durMs)
                        }
                        result.put("success", true)
                        result.put("sleeping", true)
                        result.put(
                            "message",
                            "Sleep Mode active ($untilLabel). Mic, floating avatar & heavy background drains are OFF; Telegram remote & core engines remain running for instant tasks."
                        )
                    }
                }
            }

            "change_voice" -> {
                val raw = args.optString("voice", "").trim()
                val map = GeminiConstants.ARKITAK_VOICES
                val nick = mapOf("royal" to "Algenib", "commander" to "Orus", "friendly" to "Schedar", "teacher" to "Kore")
                val picked = map.keys.firstOrNull { it.equals(raw, ignoreCase = true) }
                    ?: nick[raw.lowercase(Locale.ROOT).removeSuffix(" voice").trim()]
                    ?: map.keys.firstOrNull { raw.lowercase(Locale.ROOT).startsWith(it.lowercase(Locale.ROOT)) }
                if (picked == null) {
                    result.put("success", false)
                    result.put("message", "Unknown voice '$raw'. Available: Algenib, Orus, Schedar, Kore.")
                } else {
                    prefs.voice = picked
                    result.put("success", true)
                    result.put("voice", picked)
                    result.put("message", "Voice saved as $picked (${map[picked]}).")
                    hooks.scheduleDelayedRestart(6_000L)
                }
            }

            "open_website" -> {
                val targetUrls = mutableListOf<String>()
                val jsonUrls = args.optJSONArray("urls")
                if (jsonUrls != null) {
                    for (i in 0 until jsonUrls.length()) {
                        val u = jsonUrls.optString(i).trim()
                        if (u.isNotEmpty()) targetUrls.add(u)
                    }
                }
                val query = args.optString("query", "").trim()
                if (query.isNotEmpty()) {
                    app?.phoneControlManager?.extractUrlsFromText(query)?.forEach { u ->
                        if (!targetUrls.contains(u)) targetUrls.add(u)
                    }
                    if (targetUrls.isEmpty()) {
                        app?.phoneControlManager?.parseTargetUrl(query)?.let { targetUrls.add(it) }
                    }
                }
                if (targetUrls.isEmpty() && query.isNotBlank()) {
                    val direct = WebDirectResolver.firstResultUrl(query)
                    targetUrls.add(direct ?: "https://www.google.com/search?q=${Uri.encode(query)}")
                }
                val ok = if (targetUrls.isEmpty()) {
                    false
                } else if (app != null) {
                    app.phoneControlManager.openUrlsInChromeTabs(targetUrls)
                } else {
                    runCatching {
                        val i = Intent(Intent.ACTION_VIEW, Uri.parse(targetUrls.first())).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        ActivityLauncherHelper.startActivitySafely(appCtx, i)
                    }.getOrDefault(false)
                }
                result.put("success", ok)
                result.put("message", if (ok) "Opened ${targetUrls.joinToString(", ")} in Chrome." else "Could not open requested websites.")
            }

            "search_in_chrome" -> {
                val query = args.optString("query", "").trim()
                val extracted = app?.phoneControlManager?.extractUrlsFromText(query).orEmpty()
                val urls = if (extracted.isNotEmpty()) {
                    extracted
                } else {
                    val target = app?.phoneControlManager?.parseTargetUrl(query) ?: WebDirectResolver.firstResultUrl(query)
                    listOf(target ?: "https://www.google.com/search?q=${Uri.encode(query)}")
                }
                val ok = if (app != null) {
                    app.phoneControlManager.openUrlsInChromeTabs(urls)
                } else {
                    runCatching {
                        ActivityLauncherHelper.startActivitySafely(
                            appCtx,
                            Intent(Intent.ACTION_VIEW, Uri.parse(urls.first())).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }.getOrDefault(false)
                }
                result.put("success", ok)
                result.put("message", if (ok) "Opened ${urls.joinToString(", ")} in Chrome." else "Could not open search in Chrome.")
            }

            "search_and_play_youtube" -> {
                hooks.flushAudioPlayback()
                val rawQuery = args.optString("query", "").trim()
                val apiKey = runCatching { app?.youTubePreferences?.youtubeApiKey }.getOrNull().orEmpty()
                val effectiveQuery = if (rawQuery.isBlank() || rawQuery.lowercase(Locale.ROOT) in setOf("video", "song", "a song", "songs")) {
                    "my favorite song"
                } else rawQuery
                val resolvedSong = runCatching {
                    app?.memoryManager?.resolveSongQuery(effectiveQuery)
                }.getOrNull()?.takeIf { it.isNotBlank() } ?: effectiveQuery
                runCatching { app?.memoryManager?.trackSongPlay(resolvedSong) }
                val playResult = YouTubeController.searchAndPlay(appCtx, resolvedSong, apiKey)
                result.put("success", playResult.success)
                result.put("message", playResult.message ?: if (playResult.success) "Playing $resolvedSong on YouTube." else "Could not play on YouTube.")
            }

            "search_youtube" -> {
                val query = args.optString("query", "").trim()
                val lower = query.lowercase(Locale.ROOT)
                val isPlayIntent = lower.startsWith("play ") || lower in setOf("play", "video", "play video", "a video", "song", "play song", "a song", "music") ||
                    lower.contains(" chalao") || lower.contains(" bajao")
                if (isPlayIntent) {
                    hooks.flushAudioPlayback()
                    val apiKey = runCatching { app?.youTubePreferences?.youtubeApiKey }.getOrNull().orEmpty()
                    val effectiveQuery = if (query.isBlank() || lower in setOf("video", "play video", "song", "play song", "a song", "songs")) {
                        "my favorite song"
                    } else {
                        query.replace(Regex("(?i)^play\\s+"), "")
                    }
                    val resolvedSong = runCatching {
                        app?.memoryManager?.resolveSongQuery(effectiveQuery)
                    }.getOrNull()?.takeIf { it.isNotBlank() } ?: effectiveQuery
                    runCatching { app?.memoryManager?.trackSongPlay(resolvedSong) }
                    val playResult = YouTubeController.searchAndPlay(appCtx, resolvedSong, apiKey)
                    result.put("success", playResult.success)
                    result.put("message", playResult.message ?: if (playResult.success) "Playing $resolvedSong on YouTube." else "Could not play on YouTube.")
                } else {
                    val searchResult = YouTubeController.searchYouTube(appCtx, query)
                    result.put("success", searchResult.success)
                    result.put("message", searchResult.message ?: "Opened YouTube search results.")
                }
            }

            "youtube_accessibility_action" -> {
                val action = args.optString("action", "").trim()
                val a11y = JarvisAccessibilityService.instance
                if (a11y != null) {
                    val actionOk = when (action) {
                        "skip_ad" -> a11y.skipAd()
                        "like" -> a11y.likeVideo()
                        "subscribe" -> a11y.subscribeChannel()
                        "open_channel" -> a11y.openChannel()
                        "fullscreen" -> a11y.toggleFullscreen()
                        "click_first" -> a11y.clickFirstVideoResult()
                        else -> false
                    }
                    result.put("success", actionOk)
                    result.put("message", if (actionOk) "Action '$action' executed." else "Could not perform action '$action'.")
                } else {
                    result.put("success", false)
                    result.put("message", "Accessibility service is not enabled.")
                }
            }

            "media_playback_control" -> {
                val action = args.optString("action", "").trim()
                val ok = YouTubeController.sendMediaKey(appCtx, action)
                result.put("success", ok)
                result.put("message", "Media action '$action' performed.")
            }

            "send_whatsapp_message" -> {
                if (!ChatLlm.isConfigured(appCtx)) {
                    result.put("sent", false)
                    result.put("success", false)
                    result.put("status", "Chat LLM Not Configured")
                    result.put("message", ChatLlm.UNCONFIGURED_MESSAGE)
                } else {
                    val recipient = args.optString("recipient_name", "").trim()
                    val message = args.optString("message", "").trim()
                    val appNumber = if (args.has("app_number")) args.optInt("app_number", 1) else null
                    val confirmed = args.optBoolean("confirmed", true)
                    hooks.flushAudioPlayback()
                    val waResult = WhatsAppMessenger.sendMessage(appCtx, recipient, message, appNumber, confirmed, autoSend = false)
                    result.put("sent", false)
                    when (waResult) {
                        is WhatsAppMessenger.SendResult.Success -> {
                            val a11y = JarvisAccessibilityService.instance
                            if (a11y == null) {
                                result.put("success", false)
                                result.put("status", "Awaiting User Action")
                                result.put("message", "WhatsApp opened for ${waResult.contactName} with draft typed, but Accessibility is off so Send was not tapped.")
                            } else {
                                val o = a11y.sendWhatsAppDraftAndVerify(message)
                                result.put("success", o.confirmedSent)
                                result.put("sent", o.confirmedSent)
                                result.put("delivered", o.status == "Delivered" || o.status == "Read")
                                result.put("status", o.status)
                                result.put("message", "WhatsApp message to ${waResult.contactName}: ${o.status}. ${o.detail}")
                            }
                        }
                        is WhatsAppMessenger.SendResult.RequiresConfirmation -> {
                            result.put("success", false)
                            result.put("status", "Awaiting User Action")
                            result.put("requires_confirmation", true)
                            result.put("message", "Not sent yet. Please confirm sending WhatsApp message to ${waResult.contactName}.")
                        }
                        is WhatsAppMessenger.SendResult.MultipleAppsFound -> {
                            result.put("success", false)
                            result.put("status", "Awaiting User Action")
                            result.put("message", "Multiple WhatsApp apps found. Specify WhatsApp 1 or 2.")
                        }
                        is WhatsAppMessenger.SendResult.ContactNotFound -> {
                            result.put("success", false)
                            result.put("status", "Failed")
                            result.put("message", "Not sent: '${waResult.name}' is not a saved phone contact.")
                        }
                        is WhatsAppMessenger.SendResult.MultipleContactsFound -> {
                            result.put("success", false)
                            result.put("status", "Awaiting User Action")
                            result.put("message", "Multiple contacts matched ${waResult.name}: ${waResult.matches.joinToString("; ")}.")
                        }
                        is WhatsAppMessenger.SendResult.MissingPermission -> {
                            result.put("success", false)
                            result.put("status", "Permission Required")
                            result.put("message", "Contacts permission is not granted.")
                        }
                        is WhatsAppMessenger.SendResult.Error -> {
                            result.put("success", false)
                            result.put("status", "Failed")
                            result.put("message", "Not sent: ${waResult.reason}")
                        }
                    }
                }
            }

            "whatsapp_call" -> {
                val recipient = args.optString("recipient_name", "").trim()
                val callType = args.optString("call_type", "voice").trim()
                val appNumber = if (args.has("app_number")) args.optInt("app_number", 1) else null
                val confirmed = args.optBoolean("confirmed", true)
                hooks.flushAudioPlayback()
                val callResult = WhatsAppMessenger.placeCall(appCtx, recipient, callType, appNumber, confirmed)
                val (ok, msg) = when (callResult) {
                    is WhatsAppMessenger.CallResult.Success -> true to "Calling ${callResult.contactName} on WhatsApp."
                    is WhatsAppMessenger.CallResult.RequiresConfirmation -> true to "Please confirm WhatsApp call to ${callResult.contactName}."
                    is WhatsAppMessenger.CallResult.MultipleAppsFound -> false to "Multiple WhatsApp apps found. Specify 1 or 2."
                    is WhatsAppMessenger.CallResult.ContactNotFound -> false to "Could not find contact ${callResult.name}."
                    is WhatsAppMessenger.CallResult.MultipleContactsFound -> false to "Multiple contacts found for ${callResult.name}."
                    is WhatsAppMessenger.CallResult.MissingPermission -> false to "Contacts permission not granted."
                    is WhatsAppMessenger.CallResult.Error -> false to callResult.reason
                }
                result.put("success", ok)
                result.put("message", msg)
            }

            "call_contact" -> {
                val contact = args.optString("contact_name", "").trim()
                hooks.flushAudioPlayback()
                val callResult = ContactCaller.callContact(appCtx, contact)
                val (ok, msg) = when (callResult) {
                    is ContactCaller.CallResult.Success -> true to "Calling ${callResult.contact.name}."
                    is ContactCaller.CallResult.NoMatch -> false to "Could not find contact $contact."
                    is ContactCaller.CallResult.MultipleMatches -> false to "Multiple contacts found for $contact."
                    is ContactCaller.CallResult.MissingContactsPermission -> false to "Contacts permission is not granted."
                    is ContactCaller.CallResult.MissingCallPermission -> false to "Phone call permission is not granted."
                    is ContactCaller.CallResult.CallFailed -> false to "Could not place phone call."
                }
                result.put("success", ok)
                result.put("message", msg)
            }

            "set_volume" -> {
                val action = args.optString("action", "").trim()
                val pct = if (args.has("percentage")) args.optInt("percentage", 50) else null
                val pm = app?.phoneControlManager
                if (pm == null) {
                    result.put("success", false)
                    result.put("message", "Audio controller unavailable in this context.")
                } else {
                    val msg = when {
                        action == "set" && pct != null -> pm.setVolumePercent(pct)
                        action == "increase" -> pm.adjustVolume(true)
                        action == "decrease" -> pm.adjustVolume(false)
                        else -> "Volume unchanged."
                    }
                    if (action != "decrease") hooks.abandonAudioDuckFocus()
                    result.put("success", true)
                    result.put("message", msg)
                }
            }

            "set_brightness" -> {
                val action = args.optString("action", "").trim()
                val pct = if (args.has("percentage")) args.optInt("percentage", 50) else null
                val pm = app?.phoneControlManager
                if (pm == null) {
                    result.put("success", false)
                    result.put("message", "Display controller unavailable in this context.")
                } else {
                    val msg = when {
                        action == "set" && pct != null -> pm.setBrightnessPercent(pct)
                        action == "increase" -> pm.adjustBrightness(true)
                        action == "decrease" -> pm.adjustBrightness(false)
                        else -> "Brightness unchanged."
                    }
                    result.put("success", true)
                    result.put("message", msg)
                }
            }

            "builtin_chrome_search" -> {
                val query = args.optString("query", "").trim()
                val searchExtracted = BuiltInChromeEngine.searchAndExtract(query)
                result.put("success", searchExtracted.isNotBlank())
                result.put("result", searchExtracted)
                result.put("message", if (searchExtracted.isNotBlank()) "Web lookup returned findings." else "No readable web snippet found for '$query'.")
            }

            "terminal_run" -> {
                val o = TerminalHub.runForAi(
                    appCtx,
                    args.optString("command", ""),
                    args.optBoolean("confirmed", false),
                    args.optInt("timeout_seconds", 300).coerceIn(5, 1800) * 1000L
                )
                result.put("success", o.finished && o.exitCode == 0 && !o.needsConfirmation)
                result.put("exit_code", o.exitCode)
                result.put("still_running", !o.finished)
                result.put("needs_confirmation", o.needsConfirmation)
                result.put("folder", o.cwd)
                result.put("engine", o.engine)
                result.put("output", o.output)
                result.put(
                    "message",
                    when {
                        o.needsConfirmation -> "NOT RUN: risky (${o.reason}). Confirm with user and pass confirmed=true."
                        !o.finished -> "Still running in background."
                        o.exitCode == 0 -> "Finished."
                        else -> "Failed with exit code ${o.exitCode}."
                    }
                )
            }

            "terminal_answer_prompt" -> {
                val ok = TerminalHub.sendInput(appCtx, args.optString("text", ""))
                result.put("success", ok)
                result.put("message", if (ok) "Sent." else "Nothing is waiting for input right now.")
            }

            "terminal_output" -> {
                result.put("success", true)
                result.put("busy", TerminalHub.isBusy())
                result.put("output", TerminalHub.latestOutput(args.optInt("chars", 2000)))
                result.put("message", "Latest terminal output.")
            }

            "open_terminal" -> {
                val opened = ActivityLauncherHelper.startActivitySafely(
                    appCtx,
                    Intent(appCtx, TerminalActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
                result.put("success", opened)
                result.put("message", if (opened) "Terminal screen opened." else "Could not open terminal screen.")
            }

            "ask_claude_code" -> {
                val prompt = args.optString("prompt", "").trim()
                if (prompt.isEmpty()) {
                    result.put("success", false)
                    result.put("message", "No prompt was given.")
                } else {
                    val cmd = TerminalHub.claudeCommand(prompt, args.optString("project_dir", "").ifBlank { null })
                    val o = TerminalHub.runForAi(appCtx, cmd, true, 30 * 60_000L)
                    result.put("success", o.finished && o.exitCode == 0 && !o.needsConfirmation)
                    result.put("exit_code", o.exitCode)
                    result.put("still_running", !o.finished)
                    result.put("needs_confirmation", o.needsConfirmation)
                    result.put("folder", o.cwd)
                    result.put("engine", o.engine)
                    result.put("output", o.output)
                    result.put(
                        "message",
                        when {
                            !o.finished -> "Claude Code is working in the background."
                            o.exitCode == 127 -> "Claude Code is not available. Run: setup claude in Terminal."
                            o.exitCode == 0 -> "Claude Code finished."
                            else -> "Claude Code failed with exit code ${o.exitCode}."
                        }
                    )
                }
            }

            "terminal_task" -> {
                val goal = args.optString("goal", "").trim()
                if (goal.isEmpty()) {
                    result.put("success", false)
                    result.put("message", "No goal was given.")
                } else {
                    val started = TerminalAgent.start(appCtx, goal)
                    result.put("success", started)
                    result.put(
                        "message",
                        if (started) "Task started in background."
                        else "Another terminal task is running (${TerminalAgent.state.goal})."
                    )
                }
            }

            "terminal_task_status" -> {
                val s = TerminalAgent.state
                result.put("success", true)
                result.put("status", s.status.name)
                result.put("step", s.step)
                result.put("goal", s.goal)
                result.put("last_command", s.lastCommand)
                result.put("summary", s.summary)
                result.put("message", s.summary.ifBlank { "Terminal task status: ${s.status.name} (step ${s.step})." })
            }

            "terminal_task_stop" -> {
                val wasRunning = TerminalAgent.isRunning()
                TerminalAgent.requestStop()
                result.put("success", true)
                result.put("message", if (wasRunning) "Stopping the terminal task now." else "No terminal task was running.")
            }

            "read_unread_messages" -> {
                if (!ChatLlm.isConfigured(appCtx)) {
                    result.put("success", false)
                    result.put("message", ChatLlm.UNCONFIGURED_MESSAGE)
                } else if (!ArkitakNotificationListenerService.isEnabled(appCtx)) {
                    result.put("success", false)
                    result.put("message", "Notification access is not turned on for ARKITAK yet.")
                } else {
                    val appArg = args.optString("app", "").trim().lowercase(Locale.ROOT)
                    val pkg = UnreadMessageStore.APP_ALIASES[appArg] ?: appArg.ifBlank { null }
                    val contact = args.optString("contact", "").trim()
                    val list = UnreadMessageStore.query(pkg, contact.ifBlank { null })
                    val arr = JSONArray()
                    list.forEach { m ->
                        arr.put(JSONObject().apply {
                            put("app", m.appName)
                            put("sender", m.sender)
                            put("text", m.text)
                            put("time", UnreadMessageStore.formatTime(m.whenMs))
                        })
                    }
                    result.put("success", true)
                    result.put("count", list.size)
                    result.put("messages", arr)
                    result.put("message", if (list.isEmpty()) "No matching unseen messages right now." else "Found ${list.size} unseen messages.")
                }
            }

            "read_error_log" -> {
                val text = ErrorLog.peek(appCtx, 3000)
                result.put("success", true)
                result.put("log", text)
                result.put("message", "Recent ARKITAK error log fetched.")
            }

            "open_facebook_story" -> {
                val storyText = args.optString("text", "").trim().ifBlank { null }
                val publish = args.optBoolean("publish", false)
                val r = SocialAppScanner.openFacebookStory(appCtx, storyText, publish)
                result.put("success", r.success)
                result.put("message", r.message)
                withContext(Dispatchers.Main) {
                    if (!r.success) FeatureHealth.showOutcome(appCtx, "FACEBOOK STORY", false, r.message, r.rows, r.fix)
                }
            }

            "check_messenger_unread" -> {
                if (!ChatLlm.isConfigured(appCtx)) {
                    result.put("success", false)
                    result.put("message", ChatLlm.UNCONFIGURED_MESSAGE)
                } else {
                    val r = SocialAppScanner.scanMessengerUnread(appCtx)
                    result.put("success", r.success)
                    result.put("message", r.message)
                    result.put("rows", JSONArray(r.rows))
                    withContext(Dispatchers.Main) {
                        FeatureHealth.showOutcome(appCtx, "MESSENGER: UNREAD", r.success, r.message, r.rows, r.fix)
                    }
                }
            }

            "run_feature_check" -> {
                withContext(Dispatchers.Main) { FeatureHealth.run(appCtx) }
                result.put("success", true)
                result.put("message", FeatureHealth.summary(appCtx))
            }

            "lock_screen" -> {
                val r = ScreenPowerController.lockNow(appCtx)
                result.put("success", r.success)
                result.put("message", r.message)
            }

            "wake_screen" -> {
                val r = ScreenPowerController.wakeScreen(appCtx)
                result.put("success", r.success)
                result.put("message", r.message)
            }

            "cooling_decision" -> {
                val summary = ThermalGuard.applyDecision(
                    appCtx,
                    args.optString("decision", ""),
                    args.optString("keep_app", "").ifBlank { null }
                )
                result.put("success", true)
                result.put("message", summary)
            }

            "snooze_arkitak" -> {
                val minutes = args.optInt("minutes", 0).coerceIn(0, 7 * 24 * 60)
                if (minutes <= 0) {
                    result.put("success", false)
                    result.put("message", "Ask how many minutes ARKITAK should stay off.")
                } else {
                    val until = KeepAlive.startSnooze(appCtx, minutes * 60_000L)
                    val at = SimpleDateFormat("hh:mm a", Locale.getDefault()).format(Date(until))
                    result.put("success", true)
                    result.put("message", "ARKITAK will switch off now and wake up at $at (in $minutes minutes).")
                    hooks.scheduleDelayedFullStop(7_000L)
                }
            }

            "open_telegram_chat" -> {
                val tg = TelegramOpener.open(
                    appCtx,
                    args.optString("username", ""),
                    args.optString("start_param", "").ifBlank { null }
                )
                result.put("success", tg.success)
                result.put("sent", false)
                result.put("status", if (tg.success) "Awaiting User Action" else "Failed")
                result.put("message", tg.message)
            }

            "set_music_app" -> {
                val label = MusicAppController.setApp(appCtx, args.optString("app_name", ""))
                result.put("success", label != null)
                result.put("message", if (label != null) "Music app set to $label." else "No installed app matches that name.")
            }

            "play_music" -> {
                hooks.flushAudioPlayback()
                val query = args.optString("query", "").trim()
                val rawQuery = if (query.isBlank() || query.equals("song", true) || query.equals("songs", true)) "my favorite song" else query
                val resolved = runCatching { app?.memoryManager?.resolveSongQuery(rawQuery) }.getOrNull()
                    ?.takeIf { it.isNotBlank() } ?: rawQuery
                runCatching { app?.memoryManager?.trackSongPlay(resolved) }
                val localPlay = try { NicknameFinder.tryPlayLocal(appCtx, resolved) } catch (_: Exception) { null }
                if (localPlay != null) {
                    result.put("success", true)
                    result.put("direct_play", true)
                    result.put("verified", false)
                    result.put("message", "Playing \"$localPlay\" from the phone's own storage.")
                } else {
                    val mr = MusicAppController.play(appCtx, resolved.ifBlank { "music" })
                    result.put("success", mr.success)
                    result.put("direct_play", mr.directPlay)
                    result.put("verified", false)
                    result.put("message", mr.message)
                }
            }

            "go_to_background" -> {
                val moved = hooks.minimizeToHomeAndStandby()
                if (!moved) {
                    val back = app?.moveAppToBack() ?: false
                    result.put("success", back)
                    result.put("message", if (back) "Moved ARKITAK to background." else "Could not minimize ARKITAK from current context.")
                } else {
                    result.put("success", true)
                    result.put("message", "Sent ARKITAK to background standby mode.")
                }
            }

            "set_flashlight" -> {
                val enabled = args.optBoolean("enabled", true)
                val pm = app?.phoneControlManager
                if (pm != null) {
                    val msg = pm.setFlashlight(enabled)
                    result.put("success", true)
                    result.put("message", msg)
                } else {
                    result.put("success", false)
                    result.put("message", "Flashlight controller unavailable in this test context.")
                }
            }

            "control_device_setting" -> {
                val rep = DeviceControl.apply(appCtx, args.optString("setting", ""), args.optBoolean("enabled", true))
                copyJsonInto(rep, result)
            }

            "remember_fact" -> {
                val text = args.optString("text", "").trim()
                if (text.isEmpty()) {
                    result.put("success", false)
                    result.put("message", "Nothing to remember: text was empty.")
                } else if (app != null) {
                    val msg = app.memoryManager.rememberFact(text)
                    result.put("success", true)
                    result.put("message", msg)
                } else {
                    val res = LongMemory.add(
                        appCtx,
                        com.jarvis.assistant.longmem.Mem(cat = "personal", text = text, importance = 4, source = "user_said", verified = true),
                        approved = true
                    )
                    result.put("success", res !is LongMemory.AddResult.Refused)
                    result.put("message", "Remembered: $text")
                }
            }

            "forget_fact" -> {
                val query = args.optString("query", "")
                val msg = app?.memoryManager?.forgetFact(query) ?: run {
                    if (query.isNotBlank()) {
                        val hits = LongMemory.search(appCtx, query, null, 5)
                        hits.forEach { LongMemory.delete(appCtx, it.id) }
                        "Forgot ${hits.size} matching memory(ies)."
                    } else {
                        "Nothing specified to forget."
                    }
                }
                result.put("success", true)
                result.put("message", msg)
            }

            "start_learning_mode" -> {
                val svc = JarvisAccessibilityService.instance
                if (svc == null) {
                    result.put("success", false)
                    result.put("message", "Accessibility service is not enabled.")
                } else {
                    LearnRecorder.start(svc, args.optString("task_name", ""))
                    result.put("success", true)
                    result.put("message", "Learn mode is ON.")
                }
            }

            "stop_learning_mode" -> {
                val recorded = LearnRecorder.stop()
                result.put("success", recorded.isNotEmpty())
                result.put("steps", JSONArray(recorded))
                result.put("message", if (recorded.isEmpty()) "No steps recorded." else "Recorded ${recorded.size} steps.")
            }

            "save_learned_task" -> {
                val stepsArr = args.optJSONArray("steps")
                val steps = mutableListOf<String>()
                if (stepsArr != null) for (i in 0 until stepsArr.length()) steps.add(stepsArr.optString(i))
                val ok = LearnedTasks.save(appCtx, args.optString("name", ""), steps)
                result.put("success", ok)
                result.put("message", if (ok) "Task saved." else "Need a name and at least one step.")
            }

            "forget_learned_task" -> {
                val ok = LearnedTasks.delete(appCtx, args.optString("name", ""))
                result.put("success", ok)
                result.put("message", if (ok) "Learned task deleted." else "No learned task with that name.")
            }

            "get_current_location" -> {
                copyJsonInto(DeviceLocation.currentLocationReport(appCtx), result)
            }

            // ── Screen Automation (headless support for REST / Blocker / Batch) ──
            "click_ui_element" -> {
                val targetName = args.optString("target_name", "")
                val elementId = if (args.has("element_id")) args.optInt("element_id") else null
                val isToggle = args.optBoolean("is_toggle", false)
                val desc = args.optString("description", "")
                val x = if (args.has("x")) args.optInt("x") else null
                val y = if (args.has("y")) args.optInt("y") else null
                val res = VisualTaskOrchestrator.getInstance().handleClick(
                    targetName, elementId, desc, isToggle, x, y,
                    taskGoal = hooks.autonomousTaskGoal()
                )
                result.put("success", res.success)
                result.put("message", res.message)
                res.verified?.let { result.put("verified", it) }
                if (res.currentStateSummary.isNotBlank()) result.put("current_screen_elements", res.currentStateSummary)
                if (res.requiresUserConfirmation) result.put("requires_confirmation", true)
            }

            "type_text" -> {
                val text = args.optString("text", "")
                val targetInput = args.optString("target_input_name", "")
                val submit = args.optBoolean("submit", false)
                val x = if (args.has("x")) args.optInt("x") else null
                val y = if (args.has("y")) args.optInt("y") else null
                val res = VisualTaskOrchestrator.getInstance().handleType(text, targetInput.takeIf { it.isNotBlank() }, submit, x, y)
                result.put("success", res.success)
                result.put("message", res.message)
                res.verified?.let { result.put("verified", it) }
                if (res.currentStateSummary.isNotBlank()) result.put("current_screen_elements", res.currentStateSummary)
            }

            "scroll_screen" -> {
                val res = VisualTaskOrchestrator.getInstance().handleScroll(
                    args.optString("direction", "down"),
                    args.optString("distance", "small")
                )
                result.put("success", res.success)
                result.put("message", res.message)
                res.verified?.let { result.put("verified", it) }
                if (res.currentStateSummary.isNotBlank()) result.put("current_screen_elements", res.currentStateSummary)
            }

            "press_key" -> {
                val res = VisualTaskOrchestrator.getInstance().handleKey(args.optString("key", "back"))
                result.put("success", res.success)
                result.put("message", res.message)
            }

            "task_completed" -> {
                val summary = args.optString("summary", "Task completed.")
                result.put("success", true)
                result.put("message", summary)
            }

            "inspect_screen" -> {
                val orchestrator = VisualTaskOrchestrator.getInstance()
                val summary = orchestrator.inspectScreen(waitForContent = true)
                result.put("success", true)
                result.put("screen_summary", summary)
                result.put("message", "Screen inspected.")
                val readable = UiGroundingEngine().scanScreen(JarvisAccessibilityService.instance?.getActiveRootNode()).size
                if (readable <= 3) result.put("hint", "Only $readable readable element(s). Call look_at_screen to view visually.")
            }

            "look_at_screen" -> {
                val look = ScreenVision.look(appCtx, args.optString("question", ""))
                result.put("success", look.ok)
                result.put("message", if (look.ok) "Screen looked at." else look.text)
                if (look.ok) result.put("screen_description", look.text)
            }

            // ── Phone Access & Device Tools ────────────────────────────────
            in PhoneAccess.TOOL_NAMES -> copyJsonInto(PhoneAccess.handle(name, appCtx, args), result)
            in DeviceTools.TOOL_NAMES -> copyJsonInto(DeviceTools.handle(name, appCtx, args), result)

            // ── Unlock & Vault ─────────────────────────────────────────────
            "unlock_phone", "unlock_app", "vault_list", "open_vault" -> {
                if (name == "vault_list") {
                    copyJsonInto(UnlockEngine.vaultList(appCtx), result)
                } else {
                    val r = when (name) {
                        "unlock_phone" -> UnlockEngine.unlockPhone(appCtx)
                        "unlock_app" -> UnlockEngine.unlockApp(appCtx, args.optString("app_name", ""))
                        else -> UnlockEngine.openVault(appCtx)
                    }
                    result.put("success", r.ok)
                    result.put("message", r.message)
                }
            }

            // ── Camera & Vision ────────────────────────────────────────────
            "camera_look" -> copyJsonInto(CameraLook.look(appCtx, args), result)
            "camera_window" -> copyJsonInto(CameraLook.window(appCtx, args), result)
            "analyze_image" -> copyJsonInto(VisionAnalyzeTool.analyze(appCtx, args), result)

            // ── Memory, Self-Improve, Social/Web/Call/Guard ────────────────
            in LongMemoryTools.TOOL_NAMES -> copyJsonInto(LongMemoryTools.handle(name, appCtx, args), result)
            in setOf("self_review", "feedback_note", "improvement_lessons", "self_improve_settings") ->
                copyJsonInto(SelfImprove.handle(name, appCtx, args), result)

            "telegram_remote" -> copyJsonInto(TelegramRemote.handleTool(appCtx, args), result)
            "chat_proxy" -> {
                val act = args.optString("action", "status").lowercase(Locale.ROOT)
                if (act == "start" && !ChatLlm.isConfigured(appCtx)) {
                    result.put("success", false)
                    result.put("message", ChatLlm.UNCONFIGURED_MESSAGE)
                } else {
                    copyJsonInto(ChatProxy.handleTool(appCtx, args), result)
                }
            }
            "public_api" -> copyJsonInto(PublicApis.handle(appCtx, args), result)
            "call_assistant" -> copyJsonInto(CallAssistant.handleTool(appCtx, args), result)
            "power_settings" -> copyJsonInto(PowerSettings.handle(appCtx, args), result)
            "power_guard" -> copyJsonInto(PowerGuard.handleTool(appCtx, args), result)
            "panic_mode" -> copyJsonInto(PanicController.handleVoiceTool(appCtx, args), result)
            "screen_monitor" -> copyJsonInto(ScreenMonitorTool.handle(appCtx, args), result)

            "voice_auth_status" -> {
                when (args.optString("action", "status").lowercase(Locale.ROOT)) {
                    "start_training" -> {
                        val msg = VoiceTrainingSessionManager.startTraining(appCtx)
                        result.put("success", true).put("training_active", true).put("message", msg)
                    }
                    "complete_training" -> {
                        val comp = VoiceTrainingSessionManager.completeTraining(appCtx, prefs)
                        result.put("success", comp.completed).put("completed", comp.completed)
                            .put("owner_samples", comp.ownerSampleCount)
                            .put("isolated_other_speakers", comp.separatedSpeakerCount)
                            .put("message", comp.announcement)
                    }
                    "cancel_training" -> {
                        val msg = VoiceTrainingSessionManager.cancelTraining(appCtx)
                        result.put("success", true).put("training_active", false).put("message", msg)
                    }
                    else -> {
                        val expected = VoiceCryptoStore.isVoiceLockExpected(appCtx)
                        val health = SdCardStateMonitor.checkStorageHealth(appCtx, prefs)
                        val usable = VoiceCryptoStore.isVoiceAuthUsable(appCtx, prefs)
                        val cards = VoiceCryptoStore.getRegisteredCards(appCtx).size
                        val trainingActive = VoiceTrainingSessionManager.isTrainingActive(appCtx)
                        val samples = VoiceTrainingSessionManager.ownerSampleCount(appCtx)
                        result.put("success", true)
                            .put("voice_lock_expected", expected)
                            .put("voice_auth_usable", usable)
                            .put("storage_health", health.name)
                            .put("backup_cards_registered", cards)
                            .put("training_active", trainingActive)
                            .put("training_owner_samples", samples)
                            .put("message", if (expected && !usable) VoiceSecurityNotifier.MSG_PROFILE_UNAVAILABLE else "Voice Lock state: ${health.name}, cards=$cards/3")
                    }
                }
            }

            // ── Shizuku & System Skills ────────────────────────────────────
            "shizuku" -> copyJsonInto(ShizukuTool.handle(appCtx, args), result)
            "grant_shizuku_access" -> {
                val appName = args.optString("app_name", "").ifBlank { args.optString("name", "") }.trim()
                copyJsonInto(ShizukuPermissionManager.grantPendingByVoice(appCtx, appName), result)
            }
            "deny_shizuku_access" -> {
                val appName = args.optString("app_name", "").ifBlank { args.optString("name", "") }.trim()
                copyJsonInto(ShizukuPermissionManager.denyPendingByVoice(appCtx, appName), result)
            }
            in ShizukuSkillTools.ALL_TOOL_NAMES -> copyJsonInto(ShizukuSkillTools.handle(name, appCtx, args), result)

            "nickname_finder" -> {
                hooks.flushAudioPlayback()
                copyJsonInto(NicknameFinder.handle(appCtx, args), result)
            }

            "memory_storage" -> {
                val repo = app?.memoryRepository
                if (repo != null) {
                    copyJsonInto(SdCardMemory.handle(appCtx, args, repo), result)
                } else {
                    result.put("success", false)
                    result.put("message", "Memory repository is still initializing.")
                }
            }

            // ── Registry, Planner, Life Monitor, Gaming, Cron, Intel ──────
            "tool_registry" -> copyJsonInto(PersistentToolRegistry.handleToolCommand(appCtx, args), result)
            "companion_preferences" -> copyJsonInto(
                com.jarvis.assistant.data.preferences.CommanderProfile.handleToolCommand(appCtx, args),
                result
            )
            "special_popup" -> copyJsonInto(
                com.jarvis.assistant.ui.popup.SpecialPopupEngine.handleToolCommand(appCtx, args),
                result
            )
            "plan_autonomous_task" -> copyJsonInto(AutonomousToolPlanner.handleToolCommand(appCtx, args), result)
            in LifeMonitorTools.TOOL_NAMES -> copyJsonInto(LifeMonitorTools.handle(name, appCtx, args), result)
            in GuardianToolRegistry.TOOL_NAMES -> copyJsonInto(GuardianToolRegistry.handle(name, appCtx, args), result)
            in GamingTools.TOOL_NAMES -> copyJsonInto(GamingTools.handle(name, appCtx, args), result)
            in CronJobTools.TOOL_NAMES -> copyJsonInto(CronJobTools.handle(name, appCtx, args), result)
            "autonomous_intelligence" -> copyJsonInto(AutonomousIntelligenceEngine.handleToolCommand(appCtx, args), result)

            "browse_and_extract" -> {
                val outcome = BrowserAutomationEngine.browseAndExtract(
                    context = appCtx,
                    rawUrl = args.optString("url", "").trim(),
                    goal = args.optString("goal", "").trim(),
                    orchestrator = VisualTaskOrchestrator.getInstance(),
                    launcher = { intent -> ActivityLauncherHelper.startActivitySafely(appCtx, intent) }
                )
                copyJsonInto(outcome.toJson(), result)
            }

            "run_remote_command" -> {
                val outcome = SshCommandRunner.runOnStoredHost(
                    context = appCtx,
                    hostAlias = args.optString("host_alias", "").trim(),
                    command = args.optString("command", ""),
                    confirmed = args.optBoolean("confirmed", false),
                    timeoutSeconds = args.optInt("timeout_seconds", 30).coerceIn(5, 120)
                )
                copyJsonInto(outcome.toJson(), result)
            }

            "execute_tool_batch" -> {
                if (depth >= 2) {
                    result.put("success", false).put("message", "Nested batch execution depth exceeded.")
                } else {
                    val parsed = ToolBatchExecutor.parseCallsFromArgs(args)
                    if (parsed.isFailure) {
                        result.put("success", false).put("message", parsed.exceptionOrNull()?.message ?: "Invalid batch arguments.")
                    } else {
                        val batchReport = ToolBatchExecutor.executeBatch(
                            calls = parsed.getOrThrow(),
                            strictOwnerTools = STRICT_SENSITIVE_TOOLS,
                            strictOwnerCheck = { ownerVerified },
                            callExecutor = { inner ->
                                execute(appCtx, inner.name, inner.args, origin, ownerVerified, hooks, depth + 1)
                            }
                        )
                        copyJsonInto(batchReport.toJson(), result)
                    }
                }
            }

            "plan_and_execute" -> {
                if (depth >= 2) {
                    result.put("success", false).put("message", "Nested plan execution depth exceeded.")
                } else {
                    val goal = args.optString("goal", "").ifBlank { hooks.currentTurnUserText().trim() }
                    val subTasksJson = args.optJSONArray("subtasks")
                    val channel = when (origin) {
                        Origin.REMOTE_BRIDGE -> "telegram"
                        Origin.LIVE_VOICE -> "voice"
                        Origin.BLOCKER_CHAT -> "blocker_chat"
                        Origin.PROCESS_TEXT -> "process_text"
                        Origin.REST_CHAT -> "chat"
                        Origin.AUTONOMOUS_AGENT -> "autonomous"
                    }
                    val delegatedOutcome = SubTaskPlanOrchestrator.execute(
                        goal = goal,
                        explicitSubTasks = subTasksJson,
                        channel = channel,
                        strictOwnerTools = STRICT_SENSITIVE_TOOLS,
                        strictOwnerCheck = { ownerVerified },
                        engineScopePrefix = "dispatcher-plan",
                        subTaskExecutor = { subTask ->
                            SubTaskPlanOrchestrator.executeWithAutonomousFallback(
                                ctx = appCtx,
                                subTask = subTask,
                                strictOwnerTools = STRICT_SENSITIVE_TOOLS,
                                strictOwnerCheck = { ownerVerified },
                                singleToolRunner = { resolvedTool, resolvedArgs ->
                                    execute(appCtx, resolvedTool, resolvedArgs, origin, ownerVerified, hooks, depth + 1)
                                }
                            )
                        }
                    )
                    hooks.onDelegatedPlanOutcome(delegatedOutcome)
                    copyJsonInto(delegatedOutcome.toJson(), result)
                }
            }

            else -> {
                Log.w(TAG, "Unknown toolCall name: $name")
                result.put("success", false)
                result.put("message", "Unknown tool: $name")
            }
        }

        return result
    }

    private fun copyJsonInto(src: JSONObject, dst: JSONObject) {
        val ks = src.keys()
        while (ks.hasNext()) {
            val k = ks.next()
            dst.put(k, src.get(k))
        }
    }

    internal fun scheduleBackground(block: suspend () -> Unit) {
        dispatcherScope.launch { block() }
    }
}
