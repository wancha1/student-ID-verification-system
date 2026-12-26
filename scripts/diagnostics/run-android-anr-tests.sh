#!/usr/bin/env bash
set +e
mkdir -p diagnostics/anr
serial="${ANDROID_SERIAL:-emulator-5554}"
collect_anr() {
  label="$1"
  adb -s "$serial" root >/dev/null 2>&1
  adb -s "$serial" shell ls -la /data/anr > "diagnostics/anr/${label}-anr-list.txt" 2>&1
  adb -s "$serial" pull /data/anr "diagnostics/anr/${label}-data-anr" > "diagnostics/anr/${label}-anr-pull.txt" 2>&1
  adb -s "$serial" shell dumpsys activity lastanr > "diagnostics/anr/${label}-lastanr.txt" 2>&1
  adb -s "$serial" logcat -d -v threadtime > "diagnostics/anr/${label}-logcat.txt" 2>&1
}
run_case() {
  label="$1"
  selector="$2"
  collect_anr "before-${label}"
  if [[ -n "$selector" ]]; then
    gradle --no-daemon -Pscholink.schoolId=staging_school_01 \
      -Pandroid.testInstrumentationRunnerArguments.class="${selector}" \
      connectedDebugAndroidTest --stacktrace > "diagnostics/${label}-test.log" 2>&1
  else
    gradle --no-daemon -Pscholink.schoolId=staging_school_01 \
      connectedDebugAndroidTest --stacktrace > "diagnostics/${label}-test.log" 2>&1
  fi
  code=$?
  echo "$code" > "diagnostics/${label}-exit-code.txt"
  collect_anr "after-${label}"
}
run_case registration-form 'com.example.StudentFormDialogOpenTest#registrationFormOpensAndRendersWithoutSaving'
run_case edit-form 'com.example.StudentFormDialogOpenTest#editFormOpensAndRendersWithoutSaving'
run_case qr-mlkit 'com.example.QrMlKitInstrumentedTest'
run_case combined ''
exit 0
