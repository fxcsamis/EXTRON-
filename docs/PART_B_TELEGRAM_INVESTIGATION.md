# PART B: Investigation Findings (Verified Code Audit)

## 1. Incoming Telegram Message Handling & Active LLM
- **Service & Poll Loop**: `TelegramRemoteService` starts `TelegramBridge.start(this)` (`TelegramRemoteService.kt:44`). `TelegramBridge.runLoop()` (`TelegramBridge.kt:165-237`) long-polls `GET /bot<token>/getUpdates` (`timeout=25`, `allowed_updates=["message"]`), persists `update_offset = update_id + 1` before handling (`line 193`), and calls `dispatch(app, u)` (`line 248`) -> `runHandler()` -> `handleUpdate()` (`line 267`).
- **Owner Check**: `handleUpdate()` enforces `chatId == savedChat.trim()` (`TelegramBridge.kt:272`). Unlinked chats only receive a rate-limited `/start` or `/id` reply (`lines 274-284`).
- **Dispatch Order inside `TelegramBridge.answer()` (`TelegramBridge.kt:337-360`)**:
  1. `start` / `help` / `commands` -> static help string (`lines 338-340`).
  2. `TelegramAgent.handle(...)` (`lines 342`, `TelegramAgent.kt:125-152`) -> explicit commands (`sh`, `task`, `stop`, `status`, `shot`, `chat <text>`, `llm`, `unread`, `chats`, etc.).
  3. `OfflineCommands.handle(...)` (`lines 345-353`) for messages `<= 3` words (`status`, `battery`, `torch`, `ring`, `open <app>`, etc.).
  4. **All other messages unconditionally go to `TelegramAgent.runAgent(app, command)` (`TelegramBridge.kt:356`)**, which invokes **`Gemini Live`** (`JarvisConversationService.runRemoteTask`).
  5. **Fallback Chat LLM**: Only when `runAgent` returns `null` (offline mode ON or main Gemini key empty) does `answer()` fall back to `TelegramBridge.chatAnswer(...)` (`line 359`), which currently calls **`GeminiText.chat(...)`** (`TelegramBridge.kt:410`), bypassing `ChatLlm.chat(...)` (`ChatLlm.kt:222`). (`ChatLlm` is currently only used for `TelegramAgent`'s `"llm"` status command, `ChatProxy`, and `CallAssistant`).

## 2. Root Cause of the Live-Voice Telegram Bug
**Observed Bug**: While the owner is in a live voice conversation (`_isSessionOn.value == true`), an incoming Telegram message injects directly into the live session and pushes the assistant's reply straight back to Telegram without ever asking the owner on the voice channel.

**Exact Code Path & Root Cause**:
1. `TelegramBridge.answer()` (`TelegramBridge.kt:355-356`) never inspects `JarvisConversationService.isSessionOn.value` or `_conversationState.value`; it unconditionally calls `TelegramAgent.runAgent(app, command)`.
2. `TelegramBridge.start()` (`line 125`) calls `TelegramAgent.attach(app)` (`TelegramAgent.kt:98-101`), assigning `JarvisConversationService.remoteTurnListener = { text -> onAgentTurn(app, text) }`.
3. `TelegramAgent.runAgent()` (`TelegramAgent.kt:168-179`) hands the `"Thinking 💭"` placeholder to `pending` and calls `JarvisConversationService.runRemoteTask(app, text)`.
4. `JarvisConversationService.runRemoteTask()` (`JarvisConversationService.kt:255-262`) opens `remoteForwardUntil = now + 5 * 60_000L` and `remoteSilentUntil = if (remoteVoice) 0L else now + 5 * 60_000L`, and starts `ACTION_REMOTE_TASK`.
5. `JarvisConversationService.handleRemoteTask()` (`JarvisConversationService.kt:4463-4475`) hits:
   ```kotlin
   if (_isSessionOn.value) {
       lastUserSpeechDetectedTime = System.currentTimeMillis()
       liveWebSocket?.sendClientContent(note)
       return
   }
   ```
   injecting `[REMOTE TASK] ...` directly into the active Gemini Live WebSocket without checking with the owner.
6. When Gemini Live finishes responding, `onTurnCompleted()` (`JarvisConversationService.kt:1274-1279`) sees `System.currentTimeMillis() < remoteForwardUntil` and invokes `remoteTurnListener?.invoke(assistantTurnText)` -> `TelegramAgent.onAgentTurn()` (`TelegramAgent.kt:107-120`), pushing the reply straight to Telegram. Meanwhile `remoteSilentUntil` (`line 1088-1091`) flushes Gemini audio chunks mid-conversation.

## 3. Chat LLM Availability, Service Keep-Alive, Process Kill & Reboot
- **Availability when voice sleeps / is off**: Both `GeminiText.chat(...)` and `ChatLlm.chat(...)` perform stateless HTTPS `OkHttpClient` REST requests inside `TelegramBridge`, so the Telegram chat path stays alive when `JarvisConversationService` is in Vosk standby (`isStandby`), stopped, or snoozed (though in-memory `histories` in `TelegramBridge.kt:76` resets on process death).
- **Foreground Service Configuration (`AndroidManifest.xml:240-248`, `TelegramRemoteService.kt:26-92`)**:
  - `foregroundServiceType="specialUse"` (`PROPERTY_SPECIAL_USE_FGS_SUBTYPE`), `exported="false"`, `stopWithTask="false"`.
  - Low-priority ongoing notification (`CHANNEL = "arkitak_telegram_remote"`, `NOTIF_ID = 7351`, `IMPORTANCE_MIN`).
  - Returns `START_STICKY` (`TelegramRemoteService.kt:45`); if background FGS launch throws, `ensure()` falls back to `TelegramBridge.start(app)` (`lines 79-83`).
- **Process Kill & Reboot**:
  - `BootReceiver` (`KeepAlive.kt:247-255`) calls `TelegramRemoteService.ensure(context)` on `BOOT_COMPLETED` and `MY_PACKAGE_REPLACED`.
  - On process kill, `START_STICKY` asks Android to restart `TelegramRemoteService`, **but** `WatchdogReceiver` (`KeepAlive.kt:235-241`) currently only calls `KeepAlive.ensureRunning(context, "watchdog")` for `JarvisConversationService` and omits `TelegramRemoteService.ensure(context)`.

## 4. Shared Process, Threads & Classes
- **Same Process**: Neither `JarvisConversationService` (`AndroidManifest.xml:234-238`) nor `TelegramRemoteService` (`lines 240-248`) declares `android:process`, so both execute in the single application OS process (`com.arkitak.assistant`).
- **Shared In-Process State**: Both share `JarvisApp.instance` and JVM singletons: `TelegramBridge`, `TelegramAgent`, `TelegramRemote`, `ChatLlm`, `AgentTaskEngine`, `JarvisConversationService.Companion` (`isSessionOn`, `isStandby`, `conversationState`, `remoteTurnListener`, `remoteVoice`), `JarvisAccessibilityService.instance`, `KeepAlive`, `OfflineMode`, and `PermissionHelper`. Neither service exposes a bound `IBinder` (`onBind()` returns `null`).
- **Threads**: `TelegramBridge` runs on `CoroutineScope(SupervisorJob() + Dispatchers.IO)` with a single `Channel(UNLIMITED)` worker; `JarvisConversationService` uses `serviceScope` (`SupervisorJob() + Dispatchers.Default`), `toolExecutionMutex` on `Dispatchers.IO`, a dedicated `AudioRecord` capture thread, an `AudioPlayer` playback thread, and the Main looper for Vosk/TTS/overlays.

## 5. Audio, Mic, Wake, Effects, Overlays & WakeLock Activation Points (for SILENT mode)
1. **Microphone (`AudioRecord`)**: `JarvisConversationService.beginActiveConversation()` creates `AudioRecorder` (`JarvisConversationService.kt:1587-1884`) which allocates & starts `AudioRecord` (`AudioRecorder.kt:59`), and `ensureMicrophoneForegroundService()` (`lines 733-811`) elevates the FGS to `FOREGROUND_SERVICE_TYPE_MICROPHONE`.
2. **Wake Listener (Vosk `SpeechService`)**: `enterStandby()` (`lines 3881-3904`) -> `startWakeListening()` (`lines 3972-4013`), supervised by `startWakeHealthLoop()` (`line 3929`) and `registerSilenceWatcher()` (`line 3943`). Stopped by `exitStandbyListening()` (`line 3962`).
3. **Gemini Audio & TTS**:
   - `GeminiLiveWebSocket.sendSetupMessage()` (`GeminiLiveWebSocket.kt:243`) sets `response_modalities = ["AUDIO"]`.
   - `AudioPlayer` plays PCM in `JarvisConversationService.kt:997-1023, 1079-1120`; `requestAudioDuckFocus()` runs at `lines 1001, 1698, 4290`.
   - `TextToSpeech` is initialized in `initTts()` (`lines 686-717`) and invoked at `lines 1370, 3021, 3473` (`speakLocalLine`).
4. **Sound Effects & Vibration**: `JarvisSoundEffects.playWakeSound()` (`lines 882, 886, 4292`), `JarvisSoundEffects.playStandbySound()` (`line 3885`), `HudKit.playOpen()` / `HudKit.play()` / `HudKit.beep()` (`HudPopup.kt:98-130`, `515, 658`, `StepsGlassView.kt:125`), and `vibrateBriefly()` (`JarvisConversationService.kt:4291, 4302-4314`).
5. **HUD & Overlay Popups**: `MicAnchor.show(this)` (`lines 626, 786`), `TaskProgressOverlay.update(...)` (`lines 640, 680`), `FeatureHealth.showOutcome` (`lines 2599, 2611`), `DiagnosticsPopup.show` (`KeepAlive.kt:75`), `SystemPopupOverlay`, and `HudPopup.toast`.
6. **WakeLocks / WifiLocks / Screen-On**: `acquireWakeLock()` (`PARTIAL_WAKE_LOCK`, `lines 871, 4329-4336, 4485`), `acquireWifiLock()` (`lines 979, 4339-4351`), and `ScreenPowerController.wakeScreen()` (`SCREEN_BRIGHT_WAKE_LOCK | ACQUIRE_CAUSES_WAKEUP`, `ScreenPowerController.kt:68-88`). (Note: `PARTIAL_WAKE_LOCK` + `WifiLock` remain needed during background silent execution if the screen stays off, whereas `SCREEN_BRIGHT_WAKE_LOCK` only runs if an unlock/screen action explicitly wakes the display.)
