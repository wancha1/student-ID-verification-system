-- Assertions for the additive server mutation foundation.
-- Run only against the disposable local Supabase database after full migration replay.
DO $test$
DECLARE
  v_table regclass;
  v_column text;
BEGIN
  FOREACH v_table IN ARRAY ARRAY[
    'public.students'::regclass,
    'public.student_private'::regclass,
    'public.cards'::regclass,
    'public.student_finances'::regclass
  ] LOOP
    IF NOT EXISTS (
      SELECT 1 FROM pg_attribute
      WHERE attrelid = v_table
        AND attname = 'server_revision'
        AND NOT attisdropped
        AND atttypid = 'bigint'::regtype
        AND attnotnull
    ) THEN
      RAISE EXCEPTION 'Missing non-null bigint server_revision on %', v_table;
    END IF;
  END LOOP;

  IF NOT EXISTS (
    SELECT 1 FROM pg_class c
    JOIN pg_namespace n ON n.oid = c.relnamespace
    WHERE n.nspname = 'public'
      AND c.relname = 'scholink_mutation_receipts'
      AND c.relrowsecurity
  ) THEN
    RAISE EXCEPTION 'Mutation receipt ledger is missing or RLS is disabled';
  END IF;

  IF has_table_privilege('anon', 'public.scholink_mutation_receipts', 'SELECT')
     OR has_table_privilege('authenticated', 'public.scholink_mutation_receipts', 'SELECT')
     OR has_table_privilege('service_role', 'public.scholink_mutation_receipts', 'SELECT')
     OR has_table_privilege('authenticated', 'public.scholink_mutation_receipts', 'INSERT')
     OR has_table_privilege('service_role', 'public.scholink_mutation_receipts', 'INSERT') THEN
    RAISE EXCEPTION 'Direct receipt ledger privileges must remain revoked';
  END IF;

  FOREACH v_table IN ARRAY ARRAY[
    'public.students'::regclass,
    'public.student_private'::regclass,
    'public.cards'::regclass,
    'public.student_finances'::regclass
  ] LOOP
    IF NOT EXISTS (
      SELECT 1 FROM pg_trigger
      WHERE tgrelid = v_table
        AND tgname = CASE v_table::text
          WHEN 'students' THEN 'students_server_revision_guard'
          WHEN 'student_private' THEN 'student_private_server_revision_guard'
          WHEN 'cards' THEN 'cards_server_revision_guard'
          WHEN 'student_finances' THEN 'student_finances_server_revision_guard'
        END
        AND NOT tgisinternal
        AND (tgtype & 2) = 2
        AND (tgtype & 16) = 16
    ) THEN
      RAISE EXCEPTION 'Server revision write guard is missing on %', v_table;
    END IF;
  END LOOP;

  IF NOT EXISTS (
    SELECT 1 FROM pg_trigger
    WHERE tgrelid = 'public.scholink_mutation_receipts'::regclass
      AND tgname = 'scholink_mutation_receipts_immutable'
      AND NOT tgisinternal
      AND (tgtype & 16) = 16
      AND (tgtype & 8) = 8
  ) THEN
    RAISE EXCEPTION 'Receipt immutability trigger is missing UPDATE/DELETE coverage';
  END IF;

  IF NOT EXISTS (
    SELECT 1 FROM pg_constraint
    WHERE conrelid = 'public.scholink_mutation_receipts'::regclass
      AND contype = 'p'
      AND pg_get_constraintdef(oid) LIKE '%school_id, mutation_id%'
  ) THEN
    RAISE EXCEPTION 'Receipt key must be school-scoped (school_id, mutation_id)';
  END IF;
END;
$test$;


-- Exercise the callable RPC with synthetic Auth membership in the disposable DB.
BEGIN;
INSERT INTO auth.users(id)
VALUES
 ('00000000-0000-4000-8000-0000000000a1'),
 ('00000000-0000-4000-8000-0000000000a2')
ON CONFLICT (id) DO NOTHING;

INSERT INTO public.schools(id, name, school_code, is_active)
VALUES ('mutation_foundation_test_school', 'Mutation Foundation Test', 'MUTATION-FOUNDATION-TEST', true)
ON CONFLICT (id) DO NOTHING;

INSERT INTO public.staff_memberships(
  school_id, user_id, full_name, email, role, is_active, has_finance_access
) VALUES (
  'mutation_foundation_test_school',
  '00000000-0000-4000-8000-0000000000a1',
  'Synthetic Admin', 'mutation-foundation-test@example.invalid', 'ADMIN', true, true
),
(
  'mutation_foundation_test_school',
  '00000000-0000-4000-8000-0000000000a2',
  'Synthetic Head Teacher', 'mutation-foundation-ht@example.invalid', 'HEAD_TEACHER', true, false
)
ON CONFLICT (school_id, user_id) DO UPDATE
SET role = EXCLUDED.role, is_active = true,
    has_finance_access = EXCLUDED.has_finance_access;

-- The fee-status guard checks auth.uid() even when this fixture runs as postgres.
SELECT set_config('request.jwt.claim.sub', '00000000-0000-4000-8000-0000000000a1', true);

INSERT INTO public.students(
  school_id, id, student_number, name, first_name, last_name,
  access_status, grade_class, fee_status, updated_at_ms, is_deleted
) VALUES (
  'mutation_foundation_test_school', 'mutation-student-001', 'MUT-001',
  'Synthetic Student', 'Synthetic', 'Student', 'APPROVED', 'S1', 'CLEARED',
  1, false
)
ON CONFLICT (school_id, id) DO NOTHING;

SET LOCAL ROLE authenticated;
SELECT set_config('request.jwt.claim.sub', '00000000-0000-4000-8000-0000000000a1', true);

DO $rpc_test$
DECLARE
  v_first jsonb;
  v_replay jsonb;
  v_second jsonb;
  v_failed boolean;
BEGIN
  v_first := public.scholink_apply_student_private_mutation(
    'mutation_foundation_test_school',
    'mutation-student-001',
    '10000000-0000-4000-8000-000000000001',
    0,
    1,
    '{"guardian_name":"Synthetic Guardian","guardian_phone":"0700000000","emergency_contact":null,"notes":"Initial synthetic profile"}'::jsonb
  );
  IF (v_first->>'server_revision')::bigint <> 1 THEN
    RAISE EXCEPTION 'Initial private-profile revision must be 1: %', v_first;
  END IF;

  v_replay := public.scholink_apply_student_private_mutation(
    'mutation_foundation_test_school',
    'mutation-student-001',
    '10000000-0000-4000-8000-000000000001',
    0,
    1,
    '{"guardian_name":"Synthetic Guardian","guardian_phone":"0700000000","emergency_contact":null,"notes":"Initial synthetic profile"}'::jsonb
  );
  IF v_replay IS DISTINCT FROM v_first THEN
    RAISE EXCEPTION 'Exact mutation replay must return the original receipt result';
  END IF;

  v_failed := false;
  BEGIN
    PERFORM public.scholink_apply_student_private_mutation(
      'mutation_foundation_test_school',
      'mutation-student-001',
      '10000000-0000-4000-8000-000000000001',
      0,
      1,
      '{"guardian_name":"Changed payload"}'::jsonb
    );
  EXCEPTION WHEN unique_violation THEN
    v_failed := true;
  END;
  IF NOT v_failed THEN
    RAISE EXCEPTION 'Mutation ID reuse with a different payload must be rejected';
  END IF;

  v_failed := false;
  BEGIN
    PERFORM public.scholink_apply_student_private_mutation(
      'mutation_foundation_test_school',
      'mutation-student-001',
      '10000000-0000-4000-8000-000000000002',
      9,
      1,
      '{"guardian_name":"Stale write"}'::jsonb
    );
  EXCEPTION WHEN serialization_failure THEN
    v_failed := true;
  END;
  IF NOT v_failed THEN
    RAISE EXCEPTION 'Stale private-profile revision must be rejected';
  END IF;

  v_failed := false;
  BEGIN
    UPDATE public.student_private
    SET server_revision = 99
    WHERE school_id = 'mutation_foundation_test_school'
      AND student_id = 'mutation-student-001';
  EXCEPTION WHEN insufficient_privilege THEN
    v_failed := true;
  END;
  IF NOT v_failed THEN
    RAISE EXCEPTION 'Authenticated client must not change server_revision directly';
  END IF;

  PERFORM set_config('request.jwt.claim.sub', '00000000-0000-4000-8000-0000000000a2', true);
  v_failed := false;
  BEGIN
    PERFORM public.scholink_apply_student_private_mutation(
      'mutation_foundation_test_school',
      'mutation-student-001',
      '10000000-0000-4000-8000-000000000003',
      1,
      1,
      '{"guardian_name":"Head Teacher must not overwrite private profile"}'::jsonb
    );
  EXCEPTION WHEN insufficient_privilege THEN
    v_failed := true;
  END;
  IF NOT v_failed THEN
    RAISE EXCEPTION 'Head Teacher must not call the Admin-only private-profile mutation';
  END IF;
  PERFORM set_config('request.jwt.claim.sub', '00000000-0000-4000-8000-0000000000a1', true);

  v_second := public.scholink_apply_student_private_mutation(
    'mutation_foundation_test_school',
    'mutation-student-001',
    '10000000-0000-4000-8000-000000000002',
    1,
    1,
    '{"guardian_name":"Updated Synthetic Guardian","guardian_phone":"0700000001","emergency_contact":null,"notes":"Updated synthetic profile"}'::jsonb
  );
  IF (v_second->>'server_revision')::bigint <> 2 THEN
    RAISE EXCEPTION 'Successful update must advance revision to 2: %', v_second;
  END IF;
END;
$rpc_test$;

-- Verify the immutable trigger itself, not only its catalog presence.
RESET ROLE;
DO $receipt_immutability$
DECLARE
  v_failed boolean;
BEGIN
  v_failed := false;
  BEGIN
    UPDATE public.scholink_mutation_receipts
    SET result = '{}'::jsonb
    WHERE school_id = 'mutation_foundation_test_school'
      AND mutation_id = '10000000-0000-4000-8000-000000000001';
  EXCEPTION WHEN raise_exception THEN
    v_failed := true;
  END;
  IF NOT v_failed THEN
    RAISE EXCEPTION 'Mutation receipt UPDATE must be rejected by its immutable trigger';
  END IF;

  v_failed := false;
  BEGIN
    DELETE FROM public.scholink_mutation_receipts
    WHERE school_id = 'mutation_foundation_test_school'
      AND mutation_id = '10000000-0000-4000-8000-000000000001';
  EXCEPTION WHEN raise_exception THEN
    v_failed := true;
  END;
  IF NOT v_failed THEN
    RAISE EXCEPTION 'Mutation receipt DELETE must be rejected by its immutable trigger';
  END IF;

  IF NOT EXISTS (
    SELECT 1 FROM public.scholink_mutation_receipts
    WHERE school_id = 'mutation_foundation_test_school'
      AND mutation_id = '10000000-0000-4000-8000-000000000001'
  ) THEN
    RAISE EXCEPTION 'Mutation receipt disappeared after rejected mutation attempts';
  END IF;
END;
$receipt_immutability$;
ROLLBACK;
