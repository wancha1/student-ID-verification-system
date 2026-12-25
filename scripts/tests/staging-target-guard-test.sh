#!/usr/bin/env bash
set -Eeuo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

expect_rejected() {
  local label="$1"
  shift
  if "$@" >"$tmp/output" 2>&1; then
    echo "FAIL: $label was not rejected"
    cat "$tmp/output"
    exit 1
  fi
  grep -Eq 'Refusing (role-boundary smoke test|issuer E2E)' "$tmp/output" || {
    echo "FAIL: $label failed for an unexpected reason"
    cat "$tmp/output"
    exit 1
  }
  echo "PASS: $label rejected before network access"
}

bash_script="$root/scripts/supabase-real-token-smoke.sh"
node_script="$root/scripts/issuer-enrollment-staging-smoke.mjs"

common_bash=(
  env
  SUPABASE_PUBLISHABLE_KEY=sb_publishable_ci_guard_test
  TEST_SCHOOL_ID=staging_school_01
  TEST_SENTINEL_STUDENT_ID=sentinel-student
  TEST_SENTINEL_GATE_LOG_ID=sentinel-gate
  TEST_SENTINEL_MEAL_ID=sentinel-meal
  TEST_SENTINEL_ATTENDANCE_EVENT_ID=sentinel-attendance
  TEST_SENTINEL_EXAM_EVENT_ID=sentinel-exam
)
expect_rejected "bash smoke rejects non-staging project" "${common_bash[@]}" SUPABASE_URL=https://example.supabase.co bash "$bash_script"
expect_rejected "bash smoke rejects non-staging tenant" "${common_bash[@]}" SUPABASE_URL=https://jzsjdybruowhlqzfqoej.supabase.co TEST_SCHOOL_ID=ltc_school_01 bash "$bash_script"

common_node=(
  env
  SUPABASE_PUBLISHABLE_KEY=sb_publishable_ci_guard_test
  TEST_ADMIN_EMAIL=admin@example.invalid
  TEST_ADMIN_PASSWORD=not-a-real-password
  TEST_HEAD_TEACHER_EMAIL=head@example.invalid
  TEST_HEAD_TEACHER_PASSWORD=not-a-real-password
  TEST_GATE_OFFICER_EMAIL=gate@example.invalid
  TEST_GATE_OFFICER_PASSWORD=not-a-real-password
  TEST_MEAL_STAFF_EMAIL=meal@example.invalid
  TEST_MEAL_STAFF_PASSWORD=not-a-real-password
)
expect_rejected "issuer smoke rejects non-staging project" "${common_node[@]}" SUPABASE_URL=https://example.supabase.co TEST_SCHOOL_ID=staging_school_01 node "$node_script"
expect_rejected "issuer smoke rejects non-staging tenant" "${common_node[@]}" SUPABASE_URL=https://jzsjdybruowhlqzfqoej.supabase.co TEST_SCHOOL_ID=ltc_school_01 node "$node_script"
