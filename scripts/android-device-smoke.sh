#!/usr/bin/env bash
# Android emulator readiness and connected instrumentation smoke test.
# Invoked as one command by reactivecircus/android-emulator-runner.
set -euo pipefail

serial="${ANDROID_SERIAL:-emulator-5554}"
ready_attempts="${ANDROID_SMOKE_READY_ATTEMPTS:-36}"
ready_interval="${ANDROID_SMOKE_READY_INTERVAL_SECONDS:-5}"
adb_timeout="${ANDROID_SMOKE_ADB_TIMEOUT_SECONDS:-5}"
diagnostic_timeout="${ANDROID_SMOKE_DIAGNOSTIC_TIMEOUT_SECONDS:-30}"
diagnostics_dir="${ANDROID_SMOKE_DIAGNOSTICS_DIR:-app/build/diagnostics}"

# ADB can retain a device in "device" state while shell/property requests hang.
# Bound every request so a broken emulator fails preflight instead of hanging CI.
adb_bounded() {
  timeout --foreground --signal=TERM --kill-after=2s "${adb_timeout}s" adb -s "$serial" "$@"
}

consecutive_ready=0
last_probe_error=""

for attempt in $(seq 1 "$ready_attempts"); do
  state="$(adb_bounded get-state 2>/dev/null || true)"
  boot_completed="$(adb_bounded shell getprop sys.boot_completed 2>/dev/null || true)"
  api_level="$(adb_bounded shell getprop ro.build.version.sdk 2>/dev/null || true)"

  if [[ "$state" == "device" && "$boot_completed" == "1" && "$api_level" =~ ^[0-9]+$ ]] \
    && (( api_level >= 34 )) \
    && adb_bounded shell cmd package list packages >/dev/null 2>&1 \
    && adb_bounded shell cmd activity get-current-user >/dev/null 2>&1; then
    consecutive_ready=$((consecutive_ready + 1))
    if [[ "$consecutive_ready" -ge 6 ]]; then
      break
    fi
  else
    consecutive_ready=0
    last_probe_error="attempt=$attempt state=${state:-empty} boot_completed=${boot_completed:-empty} api_level=${api_level:-empty}"
  fi

  sleep "$ready_interval"
done

diagnose_emulator() {
  echo "ADB device inventory:"
  timeout --foreground --signal=TERM --kill-after=2s "${adb_timeout}s" adb devices -l || true
  echo "ADB state:"
  adb_bounded get-state || true
  echo "Boot completion:"
  adb_bounded shell getprop sys.boot_completed || true
  echo "Android API level:"
  adb_bounded shell getprop ro.build.version.sdk || true
  echo "Emulator services:"
  adb_bounded shell service list || true
  mkdir -p "$diagnostics_dir"
  # Preserve the ANR record and process state before Gradle/emulator teardown.
  timeout --foreground --signal=TERM --kill-after=2s "${diagnostic_timeout}s" \
    adb -s "$serial" shell dumpsys activity lastanr \
    > "$diagnostics_dir/android-last-anr.txt" 2>&1 || true
  timeout --foreground --signal=TERM --kill-after=2s "${diagnostic_timeout}s" \
    adb -s "$serial" shell dumpsys activity processes \
    > "$diagnostics_dir/android-activity-processes.txt" 2>&1 || true
  timeout --foreground --signal=TERM --kill-after=2s "${diagnostic_timeout}s" \
    adb -s "$serial" shell dumpsys cpuinfo \
    > "$diagnostics_dir/android-cpuinfo.txt" 2>&1 || true
  echo "Recent emulator log (all buffers):"
  timeout --foreground --signal=TERM --kill-after=2s "${diagnostic_timeout}s" \
    adb -s "$serial" logcat -b all -d -t 20000 || true
  timeout --foreground --signal=TERM --kill-after=2s "${diagnostic_timeout}s" \
    adb -s "$serial" logcat -b all -d -v threadtime \
    > "$diagnostics_dir/android-emulator-logcat-all.txt" 2>&1 || true
  timeout --foreground --signal=TERM --kill-after=2s "${diagnostic_timeout}s" \
    adb -s "$serial" shell dumpsys activity exit-info com.scholink.app \
    > "$diagnostics_dir/android-app-exit-info.txt" 2>&1 || true
  timeout --foreground --signal=TERM --kill-after=2s "${diagnostic_timeout}s" \
    adb -s "$serial" shell dumpsys meminfo com.scholink.app \
    > "$diagnostics_dir/android-app-meminfo.txt" 2>&1 || true
  # DropBox often retains the complete ANR trace after the app process exits.
  timeout --foreground --signal=TERM --kill-after=2s "${diagnostic_timeout}s" \
    adb -s "$serial" shell dumpsys dropbox --print data_app_anr \
    > "$diagnostics_dir/android-dropbox-data-app-anr.txt" 2>&1 || true
  # Direct trace access is best-effort; Android may deny shell access.
  timeout --foreground --signal=TERM --kill-after=2s "${diagnostic_timeout}s" \
    adb -s "$serial" shell ls -la /data/anr \
    > "$diagnostics_dir/android-anr-directory.txt" 2>&1 || true
  timeout --foreground --signal=TERM --kill-after=2s "${diagnostic_timeout}s" \
    adb -s "$serial" pull /data/anr/traces.txt "$diagnostics_dir/android-anr-traces.txt" \
    > "$diagnostics_dir/android-anr-traces-pull.txt" 2>&1 || true
  # Bugreport is a fallback when DropBox/direct trace access is unavailable.
  timeout --foreground --signal=TERM --kill-after=2s 90s \
    adb -s "$serial" bugreport "$diagnostics_dir/android-bugreport.zip" \
    > "$diagnostics_dir/android-bugreport-command.txt" 2>&1 || true
}

if [[ "$consecutive_ready" -lt 6 ]]; then
  echo "Android emulator failed six consecutive readiness probes (API 34+ required)."
  echo "Last failed probe: ${last_probe_error:-no successful probe}"
  echo "Each ADB command timeout: ${adb_timeout}s"
  diagnose_emulator
  exit 1
fi

# UTP/Android Gradle Plugin uses the emulator console while installing split APKs.
# Verify that console path before invoking Gradle.
if ! timeout --foreground --signal=TERM --kill-after=2s "${adb_timeout}s" adb -s "$serial" emu avd name; then
  echo "Android emulator console is unavailable or unresponsive after ADB shell readiness passed."
  diagnose_emulator
  exit 1
fi

adb_bounded shell service check package
adb_bounded shell service check activity

# Run the previously unstable edit-form case alone first. This separates a form-level
# failure from failures caused by preceding instrumentation tests or accumulated state.
if ! gradle --no-daemon \
  -Pscholink.schoolId=staging_school_01 \
  -Pandroid.testInstrumentationRunnerArguments.class=com.example.StudentFormDialogOpenTest\#editFormOpensAndRendersWithoutSaving \
  connectedDebugAndroidTest; then
  echo "Isolated edit-form instrumentation failed; collecting emulator diagnostics."
  diagnose_emulator
  exit 1
fi

# The isolated test passed; now run the complete mandatory instrumentation suite.
if ! gradle --no-daemon -Pscholink.schoolId=staging_school_01 connectedDebugAndroidTest; then
  echo "Full Android instrumentation suite failed after isolated edit-form test passed; collecting emulator diagnostics."
  diagnose_emulator
  exit 1
fi
