#!/usr/bin/env bash
# Boots a CI emulator and waits for Android system services before instrumentation.
set -euo pipefail

serial="${ANDROID_SERIAL:-emulator-5554}"
avd_name="scholink-api34"
system_image="system-images;android-34;google_apis;x86_64"
diagnostics_dir="app/build/diagnostics"
mkdir -p "$diagnostics_dir"

export ANDROID_SERIAL="$serial"
export ANDROID_EMULATOR_WAIT_TIME_BEFORE_KILL=30

emulator_pid=""
collect_diagnostics() {
  {
    echo "=== ADB devices ==="
    adb devices -l || true
    echo "=== Boot properties ==="
    adb -s "$serial" shell getprop sys.boot_completed || true
    adb -s "$serial" shell getprop ro.build.version.sdk || true
    echo "=== Input service ==="
    adb -s "$serial" shell service check input || true
    echo "=== Package service ==="
    adb -s "$serial" shell service check package || true
    echo "=== Recent logcat ==="
    adb -s "$serial" logcat -d -t 2500 || true
  } > "$diagnostics_dir/emulator.log" 2>&1
}

cleanup() {
  status=$?
  if [[ "$status" -ne 0 ]]; then
    collect_diagnostics
  fi
  adb -s "$serial" emu kill >/dev/null 2>&1 || true
  if [[ -n "$emulator_pid" ]]; then
    kill "$emulator_pid" >/dev/null 2>&1 || true
  fi
  exit "$status"
}
trap cleanup EXIT

# GitHub-hosted runners install the SDK tools under ANDROID_HOME, but do not
# always add sdkmanager/avdmanager to PATH.
sdkmanager_bin="$(find "$ANDROID_HOME/cmdline-tools" -type f -name sdkmanager -print -quit 2>/dev/null || true)"
avdmanager_bin="$(find "$ANDROID_HOME/cmdline-tools" -type f -name avdmanager -print -quit 2>/dev/null || true)"
if [[ -z "$sdkmanager_bin" || -z "$avdmanager_bin" ]]; then
  echo "::error::Android command-line tools are missing under ANDROID_HOME=$ANDROID_HOME"
  exit 1
fi

echo "Installing Android 14 Google APIs system image if missing."
yes | "$sdkmanager_bin" --licenses >/dev/null
"$sdkmanager_bin" --install "$system_image"
if ! "$avdmanager_bin" list avd | grep -Fq "Name: $avd_name"; then
  echo "no" | "$avdmanager_bin" create avd --force --name "$avd_name" --package "$system_image" --device pixel_2
fi

echo "Starting emulator $avd_name."
"$ANDROID_HOME/emulator/emulator" \
  -avd "$avd_name" -port "${serial#emulator-}" \
  -no-window -gpu swiftshader_indirect -no-snapshot -wipe-data \
  -noaudio -no-boot-anim -camera-back none -cores 4 -memory 4096 -accel off \
  > "$diagnostics_dir/emulator-startup.log" 2>&1 &
emulator_pid=$!

adb start-server
adb -s "$serial" wait-for-device

ready=false
for attempt in $(seq 1 180); do
  boot="$(adb -s "$serial" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r' || true)"
  api="$(adb -s "$serial" shell getprop ro.build.version.sdk 2>/dev/null | tr -d '\r' || true)"
  input="$(adb -s "$serial" shell service check input 2>/dev/null || true)"
  package="$(adb -s "$serial" shell service check package 2>/dev/null || true)"
  activity="$(adb -s "$serial" shell service check activity 2>/dev/null || true)"
  if [[ "$boot" == "1" && "$api" == "34" \
      && "$input" == *"found"* && "$package" == *"found"* && "$activity" == *"found"* ]]; then
    ready=true
    break
  fi
  sleep 5
done

if [[ "$ready" != true ]]; then
  echo "::error::Emulator booted without all required Android services becoming ready."
  exit 1
fi

# The upstream emulator action sent this immediately after boot_completed.
# Retry only after the InputManager service is confirmed available.
unlocked=false
for attempt in $(seq 1 12); do
  if adb -s "$serial" shell input keyevent 82; then
    unlocked=true
    break
  fi
  sleep 5
done
if [[ "$unlocked" != true ]]; then
  echo "::error::Android InputManager remained unavailable after readiness checks."
  exit 1
fi

# Verify package and activity services respond before Gradle starts instrumentation.
adb -s "$serial" shell cmd package list packages >/dev/null
adb -s "$serial" shell cmd activity get-current-user >/dev/null

echo "Emulator ready (API 34); running connected instrumentation tests."
gradle --no-daemon -Pscholink.schoolId=staging_school_01 connectedDebugAndroidTest
