-- Remove exact duplicate permissive policies that add no authorization value.
-- The retained policies use identical roles and predicates; this only prevents
-- duplicate policy evaluation and removes misleading policy inventory entries.
BEGIN;

DROP POLICY IF EXISTS "admins can update school cards" ON public.cards;
DROP POLICY IF EXISTS "administrators can create private student records" ON public.student_private;
DROP POLICY IF EXISTS "administrators can update private student records" ON public.student_private;

DO $$
DECLARE
  duplicate_count integer;
BEGIN
  IF NOT EXISTS (
    SELECT 1
    FROM pg_policies
    WHERE schemaname = 'public'
      AND tablename = 'cards'
      AND policyname = 'admins can update cards'
      AND cmd = 'UPDATE'
      AND roles @> ARRAY['authenticated']::name[]
      AND qual = 'private.is_active_staff(school_id, ARRAY[''ADMIN''::text])'
      AND with_check = 'private.is_active_staff(school_id, ARRAY[''ADMIN''::text])'
  ) THEN
    RAISE EXCEPTION 'Canonical Admin card-update policy is missing or changed';
  END IF;

  IF NOT EXISTS (
    SELECT 1
    FROM pg_policies
    WHERE schemaname = 'public'
      AND tablename = 'student_private'
      AND policyname = 'admins can create private student records'
      AND cmd = 'INSERT'
      AND roles @> ARRAY['authenticated']::name[]
      AND with_check = 'private.is_active_staff(school_id, ARRAY[''ADMIN''::text])'
  ) THEN
    RAISE EXCEPTION 'Canonical Admin private-student insert policy is missing or changed';
  END IF;

  IF NOT EXISTS (
    SELECT 1
    FROM pg_policies
    WHERE schemaname = 'public'
      AND tablename = 'student_private'
      AND policyname = 'admins can update private student records'
      AND cmd = 'UPDATE'
      AND roles @> ARRAY['authenticated']::name[]
      AND qual = 'private.is_active_staff(school_id, ARRAY[''ADMIN''::text])'
      AND with_check = 'private.is_active_staff(school_id, ARRAY[''ADMIN''::text])'
  ) THEN
    RAISE EXCEPTION 'Canonical Admin private-student update policy is missing or changed';
  END IF;

  SELECT count(*) INTO duplicate_count
  FROM pg_policies
  WHERE schemaname = 'public'
    AND (
      (tablename = 'cards' AND policyname = 'admins can update school cards')
      OR (tablename = 'student_private' AND policyname IN (
        'administrators can create private student records',
        'administrators can update private student records'
      ))
    );

  IF duplicate_count <> 0 THEN
    RAISE EXCEPTION 'Duplicate Admin RLS policies remain after cleanup: %', duplicate_count;
  END IF;
END;
$$;

COMMIT;
