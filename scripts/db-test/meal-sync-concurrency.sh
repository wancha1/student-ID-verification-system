#!/usr/bin/env bash
set -euo pipefail

DB_HOST="${PGHOST:-localhost}"
DB_PORT="${PGPORT:-5432}"
DB_NAME="${PGDATABASE:-scholink_test}"
DB_USER="${PGUSER:-postgres}"
FIRST_OUTPUT="$(mktemp)"
LEGACY_OUTPUT=""
trap 'rm -f "$FIRST_OUTPUT" "${LEGACY_OUTPUT:-}"' EXIT

# Give the synthetic student an eligible dinner before the concurrent writers start.
psql -h "$DB_HOST" -p "$DB_PORT" -U "$DB_USER" -d "$DB_NAME" -v ON_ERROR_STOP=1 -qAt -c "
SELECT set_config('request.jwt.claim.sub', '00000000-0000-4000-8000-000000000002', false);
SELECT set_config('test.staff_authorized', 'true', false);
SELECT set_config('test.staff_role', 'ADMIN', false);
SELECT set_config('test.staff_school_id', 'ltc_school_01', false);
SET ROLE authenticated;
SELECT public.scholink_set_meal_eligibility(
  'ltc_school_01', ARRAY['reg-card-approved']::text[], 'DINNER', true,
  private.scholink_local_date(), NULL
);
"

# The first transaction reserves an event ID with a durable business rejection
# and holds the event lock. A concurrent valid payload reusing that ID must
# wait, then receive DUPLICATE_CONFLICT rather than insert an accepted meal.
psql -h "$DB_HOST" -p "$DB_PORT" -U "$DB_USER" -d "$DB_NAME" -v ON_ERROR_STOP=1 -qAt -c "
SELECT set_config('request.jwt.claim.sub', '00000000-0000-4000-8000-000000000002', false);
SELECT set_config('test.staff_authorized', 'true', false);
SELECT set_config('test.staff_role', 'ADMIN', false);
SELECT set_config('test.staff_school_id', 'ltc_school_01', false);
SET ROLE authenticated;
BEGIN;
SELECT public.scholink_insert_meal_with_receipt(jsonb_build_object(
  'school_id', 'ltc_school_01',
  'id', 'meal-receipt-concurrent-event-001',
  'student_id', 'reg-card-approved',
  'meal_type', 'BREAKFAST',
  'meal_date', private.scholink_local_date()::text,
  'status', 'SERVED',
  'serving_station', 'Concurrency Test A',
  'timestamp_ms', 1700000000100
))->>'status';
SELECT pg_sleep(2);
COMMIT;
" >"$FIRST_OUTPUT" 2>&1 &
FIRST_PID=$!

for _ in $(seq 1 50); do
  if grep -q '^REJECTED_BY_SERVER$' "$FIRST_OUTPUT"; then break; fi
  if ! kill -0 "$FIRST_PID" 2>/dev/null; then
    cat "$FIRST_OUTPUT"
    wait "$FIRST_PID"
    exit 1
  fi
  sleep 0.1
done
if ! grep -q '^REJECTED_BY_SERVER$' "$FIRST_OUTPUT"; then
  echo "First writer did not create its rejection receipt in time."
  cat "$FIRST_OUTPUT"
  kill "$FIRST_PID" 2>/dev/null || true
  wait "$FIRST_PID" || true
  exit 1
fi

# In parallel, exercise the legacy RPC. Its insert trigger must take the
# same event lock, wait for the receipt transaction, then reject the insert.
LEGACY_OUTPUT="$(mktemp)"
psql -h "$DB_HOST" -p "$DB_PORT" -U "$DB_USER" -d "$DB_NAME" -v ON_ERROR_STOP=1 -v VERBOSITY=verbose -qAt -c "
SELECT set_config('request.jwt.claim.sub', '00000000-0000-4000-8000-000000000002', false);
SELECT set_config('test.staff_authorized', 'true', false);
SELECT set_config('test.staff_role', 'ADMIN', false);
SELECT set_config('test.staff_school_id', 'ltc_school_01', false);
SET ROLE authenticated;
SELECT public.scholink_insert_meal_once(jsonb_build_object(
  'school_id', 'ltc_school_01',
  'id', 'meal-receipt-concurrent-event-001',
  'student_id', 'reg-card-approved',
  'meal_type', 'DINNER',
  'meal_date', private.scholink_local_date()::text,
  'status', 'SERVED',
  'serving_station', 'Legacy Concurrency Test',
  'timestamp_ms', 1700000000102
));
" >"$LEGACY_OUTPUT" 2>&1 &
LEGACY_PID=$!

SECOND_RESULT="$(psql -h "$DB_HOST" -p "$DB_PORT" -U "$DB_USER" -d "$DB_NAME" -v ON_ERROR_STOP=1 -qAt -c "
SELECT set_config('request.jwt.claim.sub', '00000000-0000-4000-8000-000000000002', false);
SELECT set_config('test.staff_authorized', 'true', false);
SELECT set_config('test.staff_role', 'ADMIN', false);
SELECT set_config('test.staff_school_id', 'ltc_school_01', false);
SET ROLE authenticated;
SELECT public.scholink_insert_meal_with_receipt(jsonb_build_object(
  'school_id', 'ltc_school_01',
  'id', 'meal-receipt-concurrent-event-001',
  'student_id', 'reg-card-approved',
  'meal_type', 'LUNCH',
  'meal_date', private.scholink_local_date()::text,
  'status', 'SERVED',
  'serving_station', 'Concurrency Test B',
  'timestamp_ms', 1700000000101
))->>'status';
" | tail -n 1)"

wait "$FIRST_PID"
if wait "$LEGACY_PID"; then
  echo "Legacy meal RPC unexpectedly inserted an event reserved by a rejection receipt."
  cat "$LEGACY_OUTPUT"
  exit 1
fi
if ! grep -q '23505' "$LEGACY_OUTPUT"; then
  echo "Legacy RPC failed for an unexpected reason; expected SQLSTATE 23505."
  cat "$LEGACY_OUTPUT"
  exit 1
fi
if [[ "$SECOND_RESULT" != "DUPLICATE_CONFLICT" ]]; then
  echo "Expected concurrent same-event request to receive DUPLICATE_CONFLICT; got: $SECOND_RESULT"
  cat "$FIRST_OUTPUT"
  exit 1
fi

RECEIPT_COUNT="$(psql -h "$DB_HOST" -p "$DB_PORT" -U "$DB_USER" -d "$DB_NAME" -v ON_ERROR_STOP=1 -qAt -c "
SELECT count(*) FROM public.meal_sync_rejection_receipts
WHERE school_id='ltc_school_01' AND meal_event_id='meal-receipt-concurrent-event-001';
")"
if [[ "$RECEIPT_COUNT" != "1" ]]; then
  echo "Expected exactly one rejection receipt; found $RECEIPT_COUNT"
  exit 1
fi

MEAL_COUNT="$(psql -h "$DB_HOST" -p "$DB_PORT" -U "$DB_USER" -d "$DB_NAME" -v ON_ERROR_STOP=1 -qAt -c "
SELECT count(*) FROM public.meals
WHERE school_id='ltc_school_01' AND id='meal-receipt-concurrent-event-001';
")"
if [[ "$MEAL_COUNT" != "0" ]]; then
  echo "Rejected event unexpectedly persisted as a meal; count=$MEAL_COUNT"
  exit 1
fi

echo "PASS: receipt-aware and legacy concurrent submissions were serialized; one rejection receipt and no meal."
