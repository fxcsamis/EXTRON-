# ARKITAK - Social media messaging fix (scope: messaging only)

## Telegram: why the bot never replied
`remote/TelegramRemote.kt` only SAVED the bot token + chat id. Nothing in the app ever called Telegram's
`getUpdates` (read messages) or `sendMessage` (reply). Message sent to the bot = nobody listening.

### Added
- `remote/TelegramBridge.kt`   - long-polls getUpdates, accepts ONLY the saved chat id, runs offline commands
                                 (status, battery, torch, ring, open <app> ...) or the Gemini AI, replies with sendMessage
                                 and checks Telegram's answer. Real errors are kept (wrong token / chat id, user never
                                 pressed Start, blocked, webhook conflict 409, no internet).
- `remote/TelegramRemoteService.kt` - foreground service so it keeps answering in the background.
- `test/.../TelegramBridgeTest.kt`  - unit tests for the pure helpers.
### Changed (Telegram)
- `remote/TelegramRemote.kt`  - save()/on/off now start/stop the listener; status returns the REAL connection state;
                                encrypted prefs cached (was rebuilt on every read).
- `remote/TelegramSettingsActivity.kt` - "Test connection" button (getMe + real test message) and live status line.
- `AndroidManifest.xml` - FOREGROUND_SERVICE_SPECIAL_USE permission + TelegramRemoteService.
- `JarvisApp.kt` (1 line) and `background/KeepAlive.kt` BootReceiver (1 line) - start the listener on app start / reboot.

## WhatsApp: false "sent" reports
- `automation/whatsapp/WhatsAppAssistant.kt` confirmAndSend(): used to return "Sending WhatsApp message to X." no matter
  what happened (also for names that are not saved contacts, where WhatsApp only opened a share list). Now it opens
  WhatsApp, presses Send, VERIFIES on screen and returns SENT / DELIVERED / READ / PENDING / NOT SENT /
  AWAITING USER ACTION. Hard-coded +91 replaced by the SIM-based country code.
- `util/WhatsAppMessenger.kt`: the result of startActivitySafely() was ignored, so "Success" was returned even when
  WhatsApp could not open or is not installed. Now checked. (withCountryCode made `internal`.)
- `background/JarvisConversationService.kt` executeDetectedCommand() (3 lines): shows the verified status line to the user.

## Not changed (outside the messaging scope) - see the chat reply
Originals of every edited file are in `_backup_original/`.
