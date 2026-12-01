#!/usr/bin/env bash
# Android emulator readiness and connected instrumentation smoke test.
# Invoked as one command by reactivecircus/android-emulator-runner.
set -euo pipefail

adb wait-for-device
consecutive_ready=0
for attempt in $(seq 1 36); do
  if adb shell cmd package list packages >/dev/null 2>&1 \
    && adb shell cmd activity get-current-user >/dev/null 2>&1; then
    consecutive_ready=$((consecutive_ready + 1))
    if [[ "$consecutive_ready" -ge 6 ]]; then
      break
    fi
  else
    consecutive_ready=0
  fi
  sleep 5
done

if [[ "$consecutive_ready" -lt 6 ]]; then
  echo "Android package/activity services did not stay healthy for 30 seconds after boot."
  adb shell getprop sys.boot_completed || true
  adb shell service list || true
  adb logcat -d -t 1000 || true
  exit 1
fi

adb shell service check package
adb shell service check activity
gradle --no-daemon connectedDebugAndroidTest
