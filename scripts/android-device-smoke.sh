#!/usr/bin/env bash
# Android emulator readiness and connected instrumentation smoke test.
# Invoked as one command by reactivecircus/android-emulator-runner.
set -euo pipefail

serial="${ANDROID_SERIAL:-emulator-5554}"
ready_attempts="${ANDROID_SMOKE_READY_ATTEMPTS:-36}"
ready_interval="${ANDROID_SMOKE_READY_INTERVAL_SECONDS:-5}"

consecutive_ready=0
for attempt in $(seq 1 "$ready_attempts"); do
  state="$(adb -s "$serial" get-state 2>/dev/null || true)"
  boot_completed="$(adb -s "$serial" shell getprop sys.boot_completed 2>/dev/null || true)"
  api_level="$(adb -s "$serial" shell getprop ro.build.version.sdk 2>/dev/null || true)"

  if [[ "$state" == "device" && "$boot_completed" == "1" && "$api_level" =~ ^[0-9]+$ ]] \
    && (( api_level >= 34 )) \
    && adb -s "$serial" shell cmd package list packages >/dev/null 2>&1 \
    && adb -s "$serial" shell cmd activity get-current-user >/dev/null 2>&1; then
    consecutive_ready=$((consecutive_ready + 1))
    if [[ "$consecutive_ready" -ge 6 ]]; then
      break
    fi
  else
    consecutive_ready=0
  fi

  sleep "$ready_interval"
done

diagnose_emulator() {
  echo "ADB device inventory:"
  adb devices -l || true
  echo "ADB state:"
  adb -s "$serial" get-state || true
  echo "Boot completion:"
  adb -s "$serial" shell getprop sys.boot_completed || true
  echo "Android API level:"
  adb -s "$serial" shell getprop ro.build.version.sdk || true
  echo "Emulator services:"
  adb -s "$serial" shell service list || true
  echo "Recent emulator log:"
  adb -s "$serial" logcat -d -t 1000 || true
  mkdir -p app/build/diagnostics
  adb -s "$serial" logcat -d -v threadtime > app/build/diagnostics/android-emulator-logcat.txt 2>&1 || true
}

if [[ "$consecutive_ready" -lt 6 ]]; then
  echo "Android emulator did not remain online, fully booted, and API 34+ for six consecutive probes."
  diagnose_emulator
  exit 1
fi

# UTP/Android Gradle Plugin uses the emulator console while installing split APKs.
# Verify that console path before invoking Gradle, so an offline console cannot
# produce a misleading API-level-1 installation error or a zero-test result.
if ! adb -s "$serial" emu avd name; then
  echo "Android emulator console is unavailable although ADB shell probes passed."
  diagnose_emulator
  exit 1
fi

adb -s "$serial" shell service check package
adb -s "$serial" shell service check activity
if ! gradle --no-daemon -Pscholink.schoolId=staging_school_01 connectedDebugAndroidTest; then
  echo "Connected Android instrumentation tests failed; collecting emulator diagnostics."
  diagnose_emulator
  exit 1
fi
