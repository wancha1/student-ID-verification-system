-- Synthetic-only tests for Admin-managed Lunch/Dinner entitlement and serving.
\set ON_ERROR_STOP on

SELECT set_config('test.use_membership_auth', 'true', false);
SELECT set_config('request.jwt.claim.sub', '00000000-0000-0000-0000-000000000701', false);
SELECT set_config('test.staff_authorized', 'true', false);
SELECT set_config('test.staff_role', 'ADMIN', false);
SET ROLE authenticated;

-- Admin explicitly grants Lunch to one selected student.
SELECT public.scholink_set_meal_eligibility(
  'school-test', ARRAY['student-test-1']::text[], 'LUNCH', true, current_date, NULL
);

DO $$
BEGIN
  IF NOT EXISTS (
    SELECT 1 FROM public.meal_entitlements
    WHERE school_id = 'school-test' AND student_id = 'student-test-1'
      AND meal_type = 'LUNCH' AND is_eligible = true
  ) THEN
    RAISE EXCEPTION 'Admin Lunch entitlement was not saved';
  END IF;
  IF EXISTS (
    SELECT 1 FROM public.meal_entitlements
    WHERE school_id = 'school-test' AND student_id = 'student-test-1'
      AND meal_type = 'DINNER' AND is_eligible = true
  ) THEN
    RAISE EXCEPTION 'Lunch assignment must not implicitly grant Dinner';
  END IF;
  IF (SELECT count(*) FROM public.meal_entitlement_events
      WHERE school_id = 'school-test' AND student_id = 'student-test-1'
        AND meal_type = 'LUNCH' AND is_eligible = true) <> 1 THEN
    RAISE EXCEPTION 'Admin entitlement change must append exactly one audit event';
  END IF;
END $$;

-- Direct client writes are forbidden even for an Admin.
DO $$
BEGIN
  BEGIN
    INSERT INTO public.meal_entitlements
      (school_id, student_id, meal_type, is_eligible, updated_by)
    VALUES ('school-test', 'student-test-1', 'DINNER', true, auth.uid());
    RAISE EXCEPTION 'Direct entitlement INSERT unexpectedly succeeded';
  EXCEPTION WHEN insufficient_privilege THEN
    NULL;
  END;
END $$;

RESET ROLE;
SELECT set_config('request.jwt.claim.sub', '00000000-0000-0000-0000-000000000706', false);
SELECT set_config('test.staff_authorized', 'true', false);
SELECT set_config('test.staff_role', 'MEAL_STAFF', false);
SET ROLE authenticated;

DO $roster_read$
BEGIN
  IF NOT private.is_active_staff('school-test', NULL::text[]) THEN
    RAISE EXCEPTION 'Synthetic Meal Staff authorization fixture is not active';
  END IF;
  IF NOT EXISTS (
    SELECT 1 FROM public.students
    WHERE school_id = 'school-test' AND id = 'student-test-1' AND is_deleted = false
  ) THEN
    RAISE EXCEPTION 'Meal Staff cannot read the synthetic canonical student roster row';
  END IF;
END $roster_read$;

-- Meal Staff may record an eligible serving. The RPC returns an explicit per-event result.
DO $first_insert$
DECLARE result_status text;
BEGIN
  result_status := public.scholink_insert_meal_once(
    jsonb_build_object(
      'school_id', 'school-test',
      'id', 'meal-eligible-lunch-001',
      'student_id', 'student-test-1',
      'student_number', 'FORGED-999',
      'student_name', 'Forged Student Name',
      'grade_class', 'Forged Class',
      'meal_type', 'LUNCH',
      'meal_date', current_date::text,
      'status', 'SERVED',
      'notes', '',
      'serving_station', 'Test Kitchen',
      'timestamp_ms', 1700000000000
    )
  );
  IF result_status <> 'INSERTED' THEN
    RAISE EXCEPTION 'Expected INSERTED, received %', result_status;
  END IF;
  IF NOT EXISTS (
    SELECT 1 FROM public.meals
    WHERE school_id = 'school-test'
      AND id = 'meal-eligible-lunch-001'
      AND student_number = 'SYN-001-UPDATED'
      AND student_name = 'Canonical Synthetic Student'
      AND grade_class = 'Senior 1-A'
      AND status = 'SERVED'
  ) THEN
    RAISE EXCEPTION 'Meal RPC trusted forged client student identity instead of canonical roster values';
  END IF;
END $first_insert$;

DO $same_event_retry$
DECLARE result_status text;
BEGIN
  result_status := public.scholink_insert_meal_once(
    jsonb_build_object(
      'school_id', 'school-test',
      'id', 'meal-eligible-lunch-001',
      'student_id', 'student-test-1',
      'student_number', 'SYN-001',
      'student_name', 'Synthetic Student',
      'grade_class', 'Senior 1-A',
      'meal_type', 'LUNCH',
      'meal_date', current_date::text,
      'status', 'SERVED',
      'notes', '',
      'serving_station', 'Test Kitchen',
      'timestamp_ms', 1700000000000
    )
  );
  IF result_status <> 'ALREADY_ACCEPTED' THEN
    RAISE EXCEPTION 'Expected ALREADY_ACCEPTED for same event ID, received %', result_status;
  END IF;
END $same_event_retry$;

DO $different_event_conflict$
DECLARE result_status text;
BEGIN
  result_status := public.scholink_insert_meal_once(
    jsonb_build_object(
      'school_id', 'school-test',
      'id', 'meal-eligible-lunch-from-second-device',
      'student_id', 'student-test-1',
      'student_number', 'SYN-001',
      'student_name', 'Synthetic Student',
      'grade_class', 'Senior 1-A',
      'meal_type', 'LUNCH',
      'meal_date', current_date::text,
      'status', 'SERVED',
      'notes', '',
      'serving_station', 'Second Device',
      'timestamp_ms', 1700000000001
    )
  );
  IF result_status <> 'DUPLICATE_CONFLICT' THEN
    RAISE EXCEPTION 'Expected DUPLICATE_CONFLICT, received %', result_status;
  END IF;
  IF (SELECT count(*) FROM public.meals
      WHERE school_id = 'school-test' AND student_id = 'student-test-1'
        AND meal_type = 'LUNCH' AND meal_date = current_date::text) <> 1 THEN
    RAISE EXCEPTION 'Duplicate handling must retain exactly one canonical serving';
  END IF;
END $different_event_conflict$;

-- Dinner is not granted by the Lunch decision and must be denied server-side.
DO $$
BEGIN
  BEGIN
    PERFORM public.scholink_insert_meal_once(
      jsonb_build_object(
        'school_id', 'school-test',
        'id', 'meal-ineligible-dinner-001',
        'student_id', 'student-test-1',
        'student_number', 'SYN-001',
        'student_name', 'Synthetic Student',
        'grade_class', 'Senior 1-A',
        'meal_type', 'DINNER',
        'meal_date', current_date::text,
        'status', 'SERVED',
        'notes', '',
        'serving_station', 'Test Kitchen',
        'timestamp_ms', 1700000000002
      )
    );
    RAISE EXCEPTION 'Ineligible Dinner serving unexpectedly succeeded';
  EXCEPTION WHEN insufficient_privilege THEN
    NULL;
  END;
END $$;

RESET ROLE;
SELECT set_config('request.jwt.claim.sub', '00000000-0000-0000-0000-000000000701', false);
SELECT set_config('test.staff_authorized', 'true', false);
SELECT set_config('test.staff_role', 'ADMIN', false);
SET ROLE authenticated;

-- Admin can revoke Dinner explicitly; the audit trail records the revocation.
SELECT public.scholink_set_meal_eligibility(
  'school-test', ARRAY['student-test-1']::text[], 'DINNER', true, current_date, NULL
);
SELECT public.scholink_set_meal_eligibility(
  'school-test', ARRAY['student-test-1']::text[], 'DINNER', false, current_date, NULL
);
SELECT public.scholink_set_meal_eligibility(
  'school-test', ARRAY['student-test-1']::text[], 'LUNCH', false, current_date, NULL
);

RESET ROLE;
SELECT set_config('request.jwt.claim.sub', '00000000-0000-0000-0000-000000000706', false);
SELECT set_config('test.staff_authorized', 'true', false);
SELECT set_config('test.staff_role', 'MEAL_STAFF', false);
SET ROLE authenticated;
DO $retry$
DECLARE duplicate_retry text;
BEGIN
  duplicate_retry := public.scholink_insert_meal_once(
    jsonb_build_object(
      'school_id', 'school-test',
      'id', 'meal-eligible-lunch-001',
      'student_id', 'student-test-1',
      'student_number', 'SYN-001',
      'student_name', 'Synthetic Student',
      'grade_class', 'Senior 1-A',
      'meal_type', 'LUNCH',
      'meal_date', current_date::text,
      'status', 'SERVED',
      'notes', '',
      'serving_station', 'Test Kitchen',
      'timestamp_ms', 1700000000000
    )
  );
  IF duplicate_retry <> 'ALREADY_ACCEPTED' THEN
    RAISE EXCEPTION 'Previously accepted serving retry after revocation must remain idempotent; received %', duplicate_retry;
  END IF;
END $retry$;
DO $revoked$
BEGIN
  BEGIN
    PERFORM public.scholink_insert_meal_once(
      jsonb_build_object(
        'school_id', 'school-test',
        'id', 'meal-revoked-dinner-001',
        'student_id', 'student-test-1',
        'student_number', 'SYN-001',
        'student_name', 'Synthetic Student',
        'grade_class', 'Senior 1-A',
        'meal_type', 'DINNER',
        'meal_date', current_date::text,
        'status', 'SERVED',
        'notes', '',
        'serving_station', 'Test Kitchen',
        'timestamp_ms', 1700000000003
      )
    );
    RAISE EXCEPTION 'Revoked Dinner serving unexpectedly succeeded';
  EXCEPTION WHEN insufficient_privilege THEN
    NULL;
  END;
END $revoked$;

RESET ROLE;
SELECT set_config('request.jwt.claim.sub', '00000000-0000-0000-0000-000000000705', false);
SELECT set_config('test.staff_authorized', 'true', false);
SELECT set_config('test.staff_role', 'HEAD_TEACHER', false);
SET ROLE authenticated;
DO $$
BEGIN
  BEGIN
    PERFORM public.scholink_set_meal_eligibility(
      'school-test', ARRAY['student-test-1']::text[], 'LUNCH', false, current_date, NULL
    );
    RAISE EXCEPTION 'Head Teacher unexpectedly changed meal eligibility';
  EXCEPTION WHEN OTHERS THEN
    IF SQLERRM = 'Head Teacher unexpectedly changed meal eligibility' THEN
      RAISE;
    END IF;
  END;
END $$;

RESET ROLE;
SELECT set_config('request.jwt.claim.sub', '00000000-0000-0000-0000-000000000703', false);
SELECT set_config('test.staff_authorized', 'true', false);
SELECT set_config('test.staff_role', 'GATE_OFFICER', false);
SET ROLE authenticated;
DO $$
BEGIN
  BEGIN
    PERFORM public.scholink_set_meal_eligibility(
      'school-test', ARRAY['student-test-1']::text[], 'LUNCH', false, current_date, NULL
    );
    RAISE EXCEPTION 'Gate Officer unexpectedly changed meal eligibility';
  EXCEPTION WHEN OTHERS THEN
    IF SQLERRM = 'Gate Officer unexpectedly changed meal eligibility' THEN
      RAISE;
    END IF;
  END;
END $$;
RESET ROLE;

-- Immutable audit events cannot be rewritten or deleted.
DO $$
BEGIN
  BEGIN
    UPDATE public.meal_entitlement_events
    SET is_eligible = false
    WHERE school_id = 'school-test' AND student_id = 'student-test-1';
    RAISE EXCEPTION 'Meal entitlement audit UPDATE unexpectedly succeeded';
  EXCEPTION WHEN OTHERS THEN
    IF SQLERRM = 'Meal entitlement audit UPDATE unexpectedly succeeded' THEN
      RAISE;
    END IF;
    IF position('append-only' in lower(SQLERRM)) = 0 THEN
      RAISE;
    END IF;
  END;
END $$;

SELECT 'PASS: Admin meal eligibility, role boundary, audit, and serving enforcement' AS result;

-- Meal Staff may read entitlement and record a serving, but may not grant or revoke it.
RESET ROLE;
SELECT set_config('request.jwt.claim.sub', '00000000-0000-0000-0000-000000000706', false);
SELECT set_config('test.staff_authorized', 'true', false);
SELECT set_config('test.staff_role', 'MEAL_STAFF', false);
SET ROLE authenticated;
DO $meal_staff_write$
BEGIN
  BEGIN
    PERFORM public.scholink_set_meal_eligibility(
      'school-test', ARRAY['student-test-1']::text[], 'LUNCH', true, current_date, NULL
    );
    RAISE EXCEPTION 'Meal Staff unexpectedly changed meal eligibility';
  EXCEPTION WHEN OTHERS THEN
    IF SQLERRM = 'Meal Staff unexpectedly changed meal eligibility' THEN
      RAISE;
    END IF;
    IF position('Administrator' in SQLERRM) = 0 THEN
      RAISE;
    END IF;
  END;
END $meal_staff_write$;

-- Even an Administrator cannot use their role in one school to write another school's records.
RESET ROLE;
SELECT set_config('request.jwt.claim.sub', '00000000-0000-0000-0000-000000000701', false);
SELECT set_config('test.staff_authorized', 'true', false);
SELECT set_config('test.staff_role', 'ADMIN', false);
SET ROLE authenticated;
DO $cross_school$
BEGIN
  BEGIN
    PERFORM public.scholink_set_meal_eligibility(
      'different-school', ARRAY['student-test-1']::text[], 'DINNER', true, current_date, NULL
    );
    RAISE EXCEPTION 'Cross-school meal eligibility write unexpectedly succeeded';
  EXCEPTION WHEN OTHERS THEN
    IF SQLERRM = 'Cross-school meal eligibility write unexpectedly succeeded' THEN
      RAISE;
    END IF;
    IF position('Administrator' in SQLERRM) = 0 THEN
      RAISE;
    END IF;
  END;
END $cross_school$;

SELECT 'PASS: Meal Staff write denial and cross-school isolation' AS result;

-- Leave a separate previous-day Dinner entitlement for the two-connection race test.
-- This is intentionally granted after the revocation assertions above.
RESET ROLE;
SELECT set_config('request.jwt.claim.sub', '00000000-0000-0000-0000-000000000701', false);
SELECT set_config('test.staff_authorized', 'true', false);
SELECT set_config('test.staff_role', 'ADMIN', false);
SET ROLE authenticated;
SELECT public.scholink_set_meal_eligibility(
  'school-test', ARRAY['student-test-1']::text[], 'DINNER', true, current_date - 1, NULL
);
RESET ROLE;


-- M1: two spellings of one calendar date must resolve to one serving key.
SELECT set_config('test.use_membership_auth', 'true', false);
SELECT set_config('request.jwt.claim.sub', '00000000-0000-0000-0000-000000000701', false);
SELECT set_config('test.staff_authorized', 'true', false);
SELECT set_config('test.staff_role', 'ADMIN', false);
SET ROLE authenticated;
SELECT public.scholink_set_meal_eligibility(
  'school-test', ARRAY['student-test-1']::text[], 'LUNCH', true, date '2000-01-01', NULL
);
RESET ROLE;

SELECT set_config('request.jwt.claim.sub', '00000000-0000-0000-0000-000000000706', false);
SELECT set_config('test.staff_authorized', 'true', false);
SELECT set_config('test.staff_role', 'MEAL_STAFF', false);
SET ROLE authenticated;
DO $normalized_duplicate$
DECLARE
  first_status text;
  second_status text;
BEGIN
  first_status := public.scholink_insert_meal_once(jsonb_build_object(
    'school_id', 'school-test',
    'id', 'meal-date-normalization-first',
    'student_id', 'student-test-1',
    'meal_type', 'LUNCH',
    'meal_date', '2000-1-1',
    'status', 'SERVED',
    'serving_station', 'Date Normalization Test',
    'timestamp_ms', 1700000000099
  ));
  second_status := public.scholink_insert_meal_once(jsonb_build_object(
    'school_id', 'school-test',
    'id', 'meal-date-normalization-second',
    'student_id', 'student-test-1',
    'meal_type', 'LUNCH',
    'meal_date', '2000-01-01',
    'status', 'SERVED',
    'serving_station', 'Date Normalization Test',
    'timestamp_ms', 1700000000100
  ));
  IF first_status <> 'INSERTED' OR second_status <> 'DUPLICATE_CONFLICT' THEN
    RAISE EXCEPTION 'Expected INSERTED then DUPLICATE_CONFLICT; received % then %', first_status, second_status;
  END IF;
  IF (SELECT count(*) FROM public.meals
      WHERE school_id = 'school-test' AND student_id = 'student-test-1'
        AND meal_type = 'LUNCH' AND meal_date = '2000-01-01') <> 1 THEN
    RAISE EXCEPTION 'Date normalization must persist one canonical serving';
  END IF;
END $normalized_duplicate$;
RESET ROLE;

-- The table constraint also protects writes that bypass the serving RPC.
DO $canonical_storage$
BEGIN
  BEGIN
    INSERT INTO public.meals (
      school_id, id, student_id, student_number, student_name, grade_class,
      meal_type, meal_date, status, notes, serving_station, timestamp_ms
    ) VALUES (
      'school-test', 'meal-direct-noncanonical-date', 'student-test-1',
      'SYN-001', 'Synthetic Student', 'Senior 1-A', 'DINNER',
      '2000-1-2', 'SERVED', '', 'Date Constraint Test', 1700000000101
    );
    RAISE EXCEPTION 'Non-canonical meal_date was accepted by the table constraint';
  EXCEPTION WHEN check_violation THEN
    NULL;
  END;
END $canonical_storage$;

-- M2: at 21:30 UTC, Kampala has already crossed into the next calendar day.
DO $kampala_midnight$
BEGIN
  IF (timestamptz '2026-12-02 21:30:00+00' AT TIME ZONE 'UTC')::date <> date '2026-12-02' THEN
    RAISE EXCEPTION 'UTC control date fixture is invalid';
  END IF;
  IF private.scholink_local_date(timestamptz '2026-12-02 21:30:00+00') <> date '2026-12-03' THEN
    RAISE EXCEPTION 'Kampala local date did not advance across UTC midnight boundary';
  END IF;
  IF private.scholink_local_date(timestamptz '2026-12-02 20:59:59+00') <> date '2026-12-02' THEN
    RAISE EXCEPTION 'Kampala local date advanced before local midnight';
  END IF;
END $kampala_midnight$;

SELECT 'PASS: canonical meal dates and Africa/Kampala calendar-day boundaries' AS result;
