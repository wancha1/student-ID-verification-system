#!/usr/bin/env bash
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
mkdir -p "$tmp/bin"

cat > "$tmp/bin/adb" <<'ADB'
#!/usr/bin/env bash
set -euo pipefail
args="$*"
case "$args" in
  *" get-state")
    [[ "${FAKE_ADB_STATE:-device}" == "device" ]] || { echo "${FAKE_ADB_STATE:-offline}"; exit 1; }
    echo device
    ;;
  *"getprop sys.boot_completed")
    if [[ "${FAKE_ADB_HANG_PROPERTIES:-0}" == "1" ]]; then sleep 10; fi
    echo "${FAKE_BOOT_COMPLETED:-1}"
    ;;
  *"getprop ro.build.version.sdk")
    echo "${FAKE_ANDROID_SDK:-34}"
    ;;
  *"cmd package list packages")
    [[ "${FAKE_ADB_STATE:-device}" == "device" ]]
    ;;
  *"cmd activity get-current-user")
    [[ "${FAKE_ADB_STATE:-device}" == "device" ]]
    echo 0
    ;;
  *" emu avd name")
    [[ "${FAKE_EMULATOR_CONSOLE:-available}" == "available" ]] || exit 1
    echo test
    ;;
  *"shell dumpsys "* | *"shell ls -la /data/anr" | *"pull /data/anr/traces.txt" | *"bugreport "*)
    echo "synthetic diagnostic response"
    ;;
  *"service check package" | *"service check activity")
    echo "Service found"
    ;;
  *"devices -l")
    echo "List of devices attached"
    ;;
  *"logcat -d -t 1000"|"logcat -d -v threadtime"|"shell service list"|"shell getprop sys.boot_completed"|"shell getprop ro.build.version.sdk")
    ;;
  *)
    echo "Unexpected fake adb invocation: $args" >&2
    exit 2
    ;;
esac
ADB
chmod +x "$tmp/bin/adb"

cat > "$tmp/bin/gradle" <<'GRADLE'
#!/usr/bin/env bash
set -euo pipefail
echo called >> "$FAKE_GRADLE_MARKER"
GRADLE
chmod +x "$tmp/bin/gradle"

export PATH="$tmp/bin:$PATH"
export ANDROID_SERIAL="emulator-5554"
export ANDROID_SMOKE_READY_ATTEMPTS=6
export ANDROID_SMOKE_READY_INTERVAL_SECONDS=0
export ANDROID_SMOKE_ADB_TIMEOUT_SECONDS=1
export FAKE_GRADLE_MARKER="$tmp/gradle-called"
export ANDROID_SMOKE_DIAGNOSTICS_DIR="$tmp/diagnostics"

# Healthy API 34 emulator: isolated edit-form test, then the full suite.
env FAKE_ADB_STATE=device FAKE_ANDROID_SDK=34 FAKE_EMULATOR_CONSOLE=available \
  bash "$repo_root/scripts/android-device-smoke.sh" >/dev/null
test "$(wc -l < "$FAKE_GRADLE_MARKER")" -eq 2

# Offline emulator must fail before Gradle; it must not report a zero-test pass.
rm -f "$FAKE_GRADLE_MARKER"
if env FAKE_ADB_STATE=offline FAKE_ANDROID_SDK=34 FAKE_EMULATOR_CONSOLE=available \
  bash "$repo_root/scripts/android-device-smoke.sh" >/dev/null 2>&1; then
  echo "Expected offline emulator to fail readiness checks." >&2
  exit 1
fi
test ! -e "$FAKE_GRADLE_MARKER"

# API below the configured CI baseline (34) must fail before Gradle.
if env FAKE_ADB_STATE=device FAKE_ANDROID_SDK=33 FAKE_EMULATOR_CONSOLE=available \
  bash "$repo_root/scripts/android-device-smoke.sh" >/dev/null 2>&1; then
  echo "Expected API level below 34 to fail readiness checks." >&2
  exit 1
fi
test ! -e "$FAKE_GRADLE_MARKER"

# ADB shell property retrieval that hangs must time out and block Gradle.
if env FAKE_ADB_STATE=device FAKE_ADB_HANG_PROPERTIES=1 FAKE_ANDROID_SDK=34 \
  ANDROID_SMOKE_READY_ATTEMPTS=1 ANDROID_SMOKE_ADB_TIMEOUT_SECONDS=1 \
  bash "$repo_root/scripts/android-device-smoke.sh" >/dev/null 2>&1; then
  echo "Expected a hung ADB property query to fail readiness checks." >&2
  exit 1
fi
test ! -e "$FAKE_GRADLE_MARKER"

# ADB shell readiness is insufficient if the emulator console is unavailable.
if env FAKE_ADB_STATE=device FAKE_ANDROID_SDK=34 FAKE_EMULATOR_CONSOLE=offline \
  bash "$repo_root/scripts/android-device-smoke.sh" >/dev/null 2>&1; then
  echo "Expected unavailable emulator console to fail preflight." >&2
  exit 1
fi
test ! -e "$FAKE_GRADLE_MARKER"
test -d "$tmp/diagnostics"
test ! -e "$repo_root/app/build/diagnostics"

echo "PASS: API 34 readiness accepts a healthy emulator, invokes focused and full instrumentation, and blocks offline, low-API, hung-ADB, and console-unavailable devices."
