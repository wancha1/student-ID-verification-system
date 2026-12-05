#!/usr/bin/env bash
set -euo pipefail

DB_HOST="${PGHOST:-localhost}"
DB_PORT="${PGPORT:-5432}"
DB_NAME="${PGDATABASE:-scholink_test}"
DB_USER="${PGUSER:-postgres}"
FIRST_OUTPUT="$(mktemp)"
trap 'rm -f "$FIRST_OUTPUT"' EXIT

# Hold the first transaction open after its INSERTED response. The second
# connection must wait on the same natural-key advisory lock before deciding.
psql -h "$DB_HOST" -p "$DB_PORT" -U "$DB_USER" -d "$DB_NAME" -v ON_ERROR_STOP=1 -qAt -c "
BEGIN;
SELECT set_config('test.use_membership_auth', 'true', true);
SELECT set_config('request.jwt.claim.sub', '00000000-0000-0000-0000-000000000706', true);
SELECT set_config('test.staff_authorized', 'true', true);
SELECT set_config('test.staff_role', 'MEAL_STAFF', true);
SET LOCAL ROLE authenticated;
SELECT public.scholink_insert_meal_once(jsonb_build_object(
  'school_id', 'school-test',
  'id', 'meal-concurrent-device-a',
  'student_id', 'student-test-1',
  'student_number', 'SYN-001',
  'student_name', 'Synthetic Student',
  'grade_class', 'Senior 1-A',
  'meal_type', 'DINNER',
  'meal_date', (current_date - 1)::text,
  'status', 'SERVED',
  'notes', '',
  'serving_station', 'Concurrency Test A',
  'timestamp_ms', 1700000000100
));
SELECT pg_sleep(2);
COMMIT;
" >"$FIRST_OUTPUT" 2>&1 &
FIRST_PID=$!

# Do not start the competing writer until the first transaction has inserted
# and is holding the advisory lock.
for _ in $(seq 1 40); do
  if grep -q '^INSERTED$' "$FIRST_OUTPUT"; then
    break
  fi
  if ! kill -0 "$FIRST_PID" 2>/dev/null; then
    cat "$FIRST_OUTPUT"
    wait "$FIRST_PID"
    exit 1
  fi
  sleep 0.1
done
if ! grep -q '^INSERTED$' "$FIRST_OUTPUT"; then
  echo "First meal writer did not acquire the lock and insert in time."
  cat "$FIRST_OUTPUT"
  kill "$FIRST_PID" 2>/dev/null || true
  wait "$FIRST_PID" || true
  exit 1
fi

SECOND_RESULT="$(psql -h "$DB_HOST" -p "$DB_PORT" -U "$DB_USER" -d "$DB_NAME" -v ON_ERROR_STOP=1 -qAt -c "
SELECT set_config('test.use_membership_auth', 'true', false);
SELECT set_config('request.jwt.claim.sub', '00000000-0000-0000-0000-000000000706', false);
SELECT set_config('test.staff_authorized', 'true', false);
SELECT set_config('test.staff_role', 'MEAL_STAFF', false);
SET ROLE authenticated;
SELECT public.scholink_insert_meal_once(jsonb_build_object(
  'school_id', 'school-test',
  'id', 'meal-concurrent-device-b',
  'student_id', 'student-test-1',
  'student_number', 'SYN-001',
  'student_name', 'Synthetic Student',
  'grade_class', 'Senior 1-A',
  'meal_type', 'DINNER',
  'meal_date', (current_date - 1)::text,
  'status', 'SERVED',
  'notes', '',
  'serving_station', 'Concurrency Test B',
  'timestamp_ms', 1700000000101
));
" | tail -n 1)"

wait "$FIRST_PID"

if [[ "$SECOND_RESULT" != "DUPLICATE_CONFLICT" ]]; then
  echo "Expected second concurrent writer to receive DUPLICATE_CONFLICT; got: $SECOND_RESULT"
  cat "$FIRST_OUTPUT"
  exit 1
fi

ROW_COUNT="$(psql -h "$DB_HOST" -p "$DB_PORT" -U "$DB_USER" -d "$DB_NAME" -v ON_ERROR_STOP=1 -qAt -c "
SELECT count(*) FROM public.meals
WHERE school_id = 'school-test'
  AND student_id = 'student-test-1'
  AND meal_type = 'DINNER'
  AND meal_date = (current_date - 1)::text;
")"
if [[ "$ROW_COUNT" != "1" ]]; then
  echo "Expected exactly one canonical serving after concurrent submissions; found $ROW_COUNT"
  exit 1
fi

echo "PASS: concurrent meal submissions persisted one serving; second device received DUPLICATE_CONFLICT."
