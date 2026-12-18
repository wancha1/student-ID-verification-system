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
