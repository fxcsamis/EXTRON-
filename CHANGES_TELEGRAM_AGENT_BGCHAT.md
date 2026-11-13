# Telegram full agent + background chat (second LLM)

## 1. Telegram now controls the FULL agent
- Free text in your linked Telegram chat is a task for the real agent (Gemini Live brain, all tools). Works with the
  ARKITAK screen closed; the phone stays silent (`speak on` to hear it); every answer comes back to Telegram.
- Commands: `sh`, `sh!`, `task`, `stop`, `status`, `shot`, `speak on/off`, `chat`, `unread`, `chats`, `chatstart`,
  `chatstop`, `llm`, `mirror` (see `remote/TelegramAgent.kt`, send `help`).
- Slow work runs on a worker, so `stop` / `status` answer instantly (old loop blocked while a task ran).
- A task sent while snoozed or in standby wakes ARKITAK (counts as a deliberate action).
- Files: `remote/TelegramAgent.kt` (new), `remote/TelegramBridge.kt`, `background/JarvisConversationService.kt`
  (ACTION_REMOTE_TASK, silent window, turn forwarding).

## 2. Background chat with a second LLM
- `chat/ChatLlm.kt`: LLM #2, own provider (Gemini or any OpenAI-compatible API), key, model; settings screen
  `chat/ChatLlmSettingsActivity.kt` (tool: `chat_proxy action=open_llm_settings`).
- `longmem/ChatProxy.kt`: many people at once (max 8), any chat app with a quick-reply notification, up to 24 h,
  saved across restarts, replies several new messages at once, mirrors chats to Telegram, tells you when someone
  needs you. Rules kept: always says it is an AI, never decides/promises, no groups, audit log.
- Honest limit: the very first message needs an open notification of that person; otherwise use the normal send tool
  (opens the app once). After that everything is in the background.

## Not compiled here
No Android SDK in the authoring sandbox. Let GitHub Actions build it and send the first error if any.

## Cleanup round (v3)
- Volume duck release rewritten (watcher + focus-loss listener) in `JarvisConversationService.kt`.
- SMS "PIN" is now a PASSWORD (letters+digits, 6+ chars, case-insensitive, e.g. `akt705645`), stored with PBKDF2.
  Old digit PINs keep working until you set a new password: chat window `sms on akt705645`.
- SMS lock is per sender (5 wrong -> that sender 10 min) + a global guard (20 wrong in an hour -> 30 min).
- Optional owner number: chat window `sms owner +8801XXXXXXXXX` -> SMS from any other number is ignored.
- 145 empty `catch {}` now call `Swallow.log` (logcat tag "Swallowed", stripped from release builds).
- 22 dead `Build.VERSION.SDK_INT >= O/N/M` checks removed (minSdk is 26).
- CI: separate `unit-tests` job runs `testDebugUnitTest` on every push (does not block the APK build).
- `_backup_original/` deleted; README TEST-bubble line corrected.

## Owner voice lock (v4)
Holes found and closed (see `audio/OwnerVoiceManager.kt`, `background/JarvisConversationService.kt`):
- Stranger accepted at distance < threshold x 1.35 (= 0.945 at the default 0.70): removed; one `decide()` rule now.
- 120 s "lease": anybody speaking within 2 minutes after the owner was accepted, tools included. Now 20 s, and only for
  audio that is too short or too borderline to judge; a clearly different voice is never let through.
- The model's spoken answer to a stranger was not gated (only flushed once). Now dropped for the whole turn.
- Wake word: one short noisy vector decided everything and "no vector" locked the owner out. Now only a CLEARLY different
  voice is turned away; a doubtful wake starts but commands still need verification.
- Threshold is calibrated from your own enrolment samples (leave-one-out); Strict/Balanced/Relaxed move it +-0.08.
- Borderline audio: up to 3 two-second windows are scored (median). Profile learns from very confident matches (max 16 samples,
  enrolment samples never replaced).
- Stranger answer: clearly another person -> "You are not my owner" (Bangla if the phone has a Bangla voice); borderline ->
  "please say it again". Never while a video/music plays, for noises under 1 s, or more than once per 30 s.
- Telegram `voice` shows the last 20 checks (verdict, distance, threshold) so the thresholds can be tuned with real numbers.
- Old profiles are calibrated automatically; re-recording the 5 enrolment phrases gives the best result.

## Public APIs (v5)
- New tool `public_api` (`apis/PublicApis.kt`): search the catalog, run 23 ready recipes (weather, currency, Wikipedia, countries,
  prayer times, holidays, crypto, books ...), call https URLs of listed APIs, store keys per host (encrypted). Returns the real
  HTTP result; failures are reported, never faked.
- The uploaded `public-apis-master.zip` has NO README.md (the list itself): only scripts. Put the repo's README.md next to this
  project and run `python3 tools/gen_api_catalog.py README.md` to fill `assets/public_apis.json` (currently `[]`).
- Safety: https only, GET only, no private/local addresses, only hosts of listed APIs/recipes, size and time limits.

## Telegram "Thinking" message (v6)
- Every normal Telegram command first gets "Thinking 💭" at once, so a slow phone/network never looks dead. It animates
  ("Thinking 💭..  20s", every 5 s) and is then EDITED into the real answer (long answers continue in new messages).
- Agent tasks no longer print "Task sent to ARKITAK ...": the Thinking message becomes the agent's first answer; later answers
  arrive as normal messages. After 2 minutes without an answer, or on `stop`, the Thinking message is edited to say so.
- Instant commands (stop, status, help, start, voice, chats ...) answer directly without a placeholder.

## Call assistant (v7)
- `call/` package: when a call is not picked up for N seconds (default 5) ARKITAK answers it (SIM: Android telecom; WhatsApp /
  Messenger / Instagram / Telegram: the Answer button of the ringing notification), turns the loudspeaker on and talks with the
  second LLM (`ChatLlm.chatAudio`: Gemini listens to the speech directly) and the phone's text-to-speech.
- CALLER mode (everybody): talk only. No phone control at all (no tools, prompt forbids it). It gives only the "briefing", takes a
  message, alerts the owner (Telegram + notification) and, if the caller wants him and a call-back number is set, rings the owner and tells him.
- OWNER mode: the owner's voice must be confirmed (2 matching utterances, or 1 when the call comes from one of his own numbers);
  then his words go to the full agent and the answers are spoken into the call. Any different voice switches it off immediately.
- Tool `call_assistant`; Telegram: `callassist on|off|status`, `callbrief`, `callowner`, `callback`, `calls`; `voice` also shows call checks.
- Honest limit: Android cannot inject audio into a call or record the other side; this is an acoustic bridge (loudspeaker + mic).
  Some phones give apps a silent mic during calls: ARKITAK then says it cannot hear, alerts the owner and hangs up. Test with a call
  from another phone first.
