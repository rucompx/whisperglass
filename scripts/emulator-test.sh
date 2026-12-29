#!/usr/bin/env bash
# Runs AppFlowTest on the connected emulator and saves the screenshots in emulator-shots/.
# "am instrument" and not connectedAndroidTest: Gradle would uninstall the app with its screenshots.
set -uo pipefail
cd "$(dirname "$0")/../android"
app=com.whisperglass.app
out=../emulator-shots
mkdir -p "$out"

adb install -r -t app/build/outputs/apk/debug/app-debug.apk
adb install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell settings put global window_animation_scale 0
adb shell settings put global transition_animation_scale 0
adb shell settings put global hide_error_dialogs 1 # a slow launcher would cover the app
adb logcat -c
adb shell am instrument -w "$app.test/androidx.test.runner.AndroidJUnitRunner" | tee "$out/result.txt"
adb exec-out run-as "$app" tar c -C files shots | tar x -C "$out" --strip-components=1
adb logcat -d -v time > "$out/logcat.txt"
grep -q '^OK (' "$out/result.txt"
