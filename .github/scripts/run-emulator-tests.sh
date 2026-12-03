#!/usr/bin/env bash
set -u

gradle :app:installDebug --stacktrace --no-daemon
INSTALL_EXIT=$?
if [ "$INSTALL_EXIT" -ne 0 ]; then
  echo "installDebug failed with exit code $INSTALL_EXIT"
  exit "$INSTALL_EXIT"
fi

adb shell dpm set-device-owner com.arkitak.assistant/com.jarvis.assistant.admin.ArkitakDeviceAdminReceiver
DO_EXIT=$?
if [ "$DO_EXIT" -ne 0 ]; then
  echo "dpm set-device-owner failed with exit code $DO_EXIT"
  exit "$DO_EXIT"
fi

adb shell wm dismiss-keyguard 2>/dev/null || true
adb shell am broadcast -a android.intent.action.CLOSE_SYSTEM_DIALOGS 2>/dev/null || true
adb logcat -c

set +e
gradle :app:connectedDebugAndroidTest --stacktrace --no-daemon
TEST_EXIT=$?

adb pull /sdcard/Android/data/com.arkitak.assistant/files/panic_overlay_armed.png panic_overlay_armed.png 2>/dev/null || \
  adb exec-out screencap -p > panic_overlay_armed.png 2>/dev/null || true
for f in panic_wait_timeout.png panic_after_single_quick_swipe.png panic_after_slow_drag_held_partway.png panic_after_two_finger_qs_swipe.png; do
  adb pull "/sdcard/Android/data/com.arkitak.assistant/files/$f" "$f" 2>/dev/null || true
done

adb exec-out screencap -p > emulator-screen-end.png 2>/dev/null || true
adb shell dumpsys window windows > emulator-dumpsys-windows.txt 2>/dev/null || true
adb logcat -d -s PanicHardeningTest BrowserAutomationTest DeviceOwnerManager PanicController AndroidRuntime > emulator-panic-logcat.txt 2>/dev/null || true

echo "=== PART J & PART K INSTRUMENTATION EVIDENCE ==="
tail -n 150 emulator-panic-logcat.txt 2>/dev/null || true

if [ "$TEST_EXIT" -ne 0 ]; then
  echo "=== DUMPSYS WINDOW WINDOWS (SUMMARY) ==="
  grep -E "Window #|mCurrentFocus|mFocusedApp|mViewVisibility|mHasSurface|PackageName" emulator-dumpsys-windows.txt 2>/dev/null | head -n 80 || true
fi

exit "$TEST_EXIT"
