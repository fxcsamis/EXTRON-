 # ARKITAK

An Android voice assistant (Kotlin + Gemini Live) with offline wake word, accessibility automation,
screen sharing and live GPS location. **Made by Shanto.**

## Credits (required by the license)

ARKITAK is a customized version of the open-source **JARVIS** project by **Tech GPTx**
(https://github.com/techgptx/Playlist), used under the TAMCL v1.0 license. See [LICENSE](LICENSE).
Keep this credit and the LICENSE file in every copy or fork, as the license requires.

## Project

- Module: `app` | Application ID: `com.arkitak.assistant` | Version 2.0.0 (code 200)
- Min Android 8.0 (API 26), compile/target SDK 34
- Add your own Gemini API key in the app Settings, then grant the permissions it asks for.

## Build

```bash7
gradle :app:assembleDebug         # debug APK
gradle :app:testDebugUnitTest     # JVM & Robolectric unit tests
gradle :app:lintDebug             # Android Lint
gradle :app:assembleRelease       # release APK (requires keystore env vars)
```

Optional release signing (set as Gradle properties or environment variables, never commit them):
`ARKITAK_RELEASE_STORE_FILE`, `ARKITAK_RELEASE_STORE_PASSWORD`, `ARKITAK_RELEASE_KEY_ALIAS`, `ARKITAK_RELEASE_KEY_PASSWORD`.

## Device Owner QR Provisioning (Advanced Test-Device Feature)

- Open **Settings -> Device Owner & QR Setup** on an existing phone connected to **Wi-Fi**.
- Tap **Generate QR** to stage the app's own APK (`packageCodePath`), host it strictly at `GET /arkitak.apk` on a local NanoHTTPD server, and display the enterprise QR code with URL-safe Base64 SHA-256 checksum.
- On the **factory-reset test phone**, connect to the **same Wi-Fi network** in Android Setup Wizard before scanning the QR code.
- **Hard OS Limits:** Device Owner **cannot** block the physical power button shutdown/restart menu and **cannot** disable Settings -> Force Stop for ARKITAK itself.
- **Exiting Device Owner Mode:** Use **Exit Device Owner Mode** inside Device Owner Setup (`clearDeviceOwnerApp`) or run `adb shell dpm remove-active-admin com.arkitak.assistant/com.jarvis.assistant.admin.ArkitakDeviceAdminReceiver`.

## Location

"Where am I?" calls the `get_current_location` tool: it reads the phone's own GPS / network location
(never the IP address, so VPN or proxy does not change it), speaks the address, and never opens a map.
Weather on Home uses the same location code with timeouts, and works with approximate-only permission.

## Memory and nicknames

- Memory and learned settings are copied to the SD card / phone storage (folder `ARKITAK-Memory`, needs "All files access") and restored automatically after a reinstall.
- Song/file nicknames: say "call this song Barsat", then "Barsat play koro". See `FIXES_CHAT_LLM_CALL_VOICE.md`.

## Features added in v2

- Start-up permission screen (asks again until Microphone, Location and Notifications are allowed).
- Phone scan: hardware, Android version, installed apps and versions, root status; rescans on app install/removal.
- Control panel toggles (Wi-Fi, Bluetooth, mobile data, location): silent on rooted phones, quick-settings tiles otherwise.
- Voice-taught tasks (`save_learned_task`) that are repeated exactly later.
- Test Mode (DebugTestActivity; the red TEST bubble was removed from the main screen) runs self-tests and live prompt tests with timings and failures.
- The assistant addresses the user as "My King".

## Wake word

Say "Hey Ark it tack" (spoken as ARKITAK). The offline recognizer has no real word "arkitak", so it
listens for that sound-alike phrase; the old wake phrases still work as a fallback.
