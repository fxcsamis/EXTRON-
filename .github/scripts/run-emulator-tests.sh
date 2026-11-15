#!/usr/bin/env bash
set -u

gradle :app:installDebug --stacktrace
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

adb logcat -c

set +e
gradle :app:connectedDebugAndroidTest --stacktrace
TEST_EXIT=$?
set -e

adb pull /data/local/tmp/panic_overlay_armed.png panic_overlay_armed.png || \
  adb pull /sdcard/Android/data/com.arkitak.assistant/cache/panic_overlay_armed.png panic_overlay_armed.png || \
  adb exec-out screencap -p > panic_overlay_armed.png || true
for f in panic_after_single_quick_swipe.png panic_after_slow_drag_held_partway.png panic_after_two_finger_qs_swipe.png; do
  adb pull "/data/local/tmp/$f" "$f" 2>/dev/null || \
    adb pull "/sdcard/Android/data/com.arkitak.assistant/cache/$f" "$f" 2>/dev/null || true
done

adb logcat -d -s PanicHardeningTest DeviceOwnerManager PanicController AndroidRuntime > emulator-panic-logcat.txt || true

echo "=== PART J & PART K INSTRUMENTATION EVIDENCE ==="
grep -E 'PART_F|PART_J|PART_K|PanicHardeningTest' emulator-panic-logcat.txt || true

exit "$TEST_EXIT"
