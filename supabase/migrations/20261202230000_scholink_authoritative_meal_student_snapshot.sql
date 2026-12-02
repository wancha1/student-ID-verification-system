-- Derive meal identity fields from the authoritative school roster.
-- Client-supplied names, numbers, and class labels are display snapshots only
-- and must never become trusted server records.

CREATE OR REPLACE FUNCTION public.scholink_insert_meal_once(p_row jsonb)
RETURNS text
LANGUAGE plpgsql
SECURITY INVOKER
SET search_path = ''
AS $$
DECLARE
  v_school_id text;
  v_student_id text;
  v_meal_id text;
  v_meal_type text;
  v_meal_date date;
  v_existing_id text;
  v_inserted_id text;
  v_student_number text;
  v_student_name text;
  v_grade_class text;
  v_serving_station text;
  v_notes text;
  v_timestamp_ms bigint;
  v_status text;
BEGIN
  IF p_row IS NULL OR jsonb_typeof(p_row) <> 'object' THEN
    RAISE EXCEPTION 'A meal record is required';
  END IF;

  SELECT x.school_id, x.student_id, x.id, x.meal_type,
         NULLIF(x.meal_date, '')::date, x.status,
         NULLIF(btrim(x.serving_station), ''), coalesce(x.notes, ''),
         x.timestamp_ms
    INTO v_school_id, v_student_id, v_meal_id, v_meal_type,
         v_meal_date, v_status, v_serving_station, v_notes,
         v_timestamp_ms
  FROM jsonb_to_record(p_row) AS x(
    school_id text, student_id text, id text, meal_type text,
    meal_date text, status text, serving_station text, notes text,
    timestamp_ms bigint
  );

  IF v_school_id IS NULL OR v_student_id IS NULL OR v_meal_id IS NULL
     OR length(btrim(v_meal_id)) = 0 OR v_meal_date IS NULL
     OR v_meal_type IS NULL OR v_meal_type NOT IN ('LUNCH', 'DINNER') THEN
    RAISE EXCEPTION 'Meal record has invalid school, student, event ID, date, or meal type';
  END IF;
  IF v_meal_date > current_date THEN
    RAISE EXCEPTION 'Future meal dates are not allowed';
  END IF;
  IF v_status IS DISTINCT FROM 'SERVED' THEN
    RAISE EXCEPTION 'Only completed meal servings can be synchronized';
  END IF;
  IF v_serving_station IS NULL OR v_timestamp_ms IS NULL THEN
    RAISE EXCEPTION 'Meal record is missing its serving station or timestamp';
  END IF;
  IF NOT private.is_active_staff(v_school_id, ARRAY['ADMIN','MEAL_STAFF']::text[]) THEN
    RAISE EXCEPTION 'Only active school Meal Staff or Administrators can record meals'
      USING ERRCODE = '42501';
  END IF;

  -- Serialize all submissions for the same natural serving key.
  PERFORM pg_advisory_xact_lock(
    hashtextextended(
      v_school_id || '|' || v_student_id || '|' || v_meal_type || '|' || v_meal_date::text,
      0
    )
  );

  -- Resolve canonical details through the roster's ordinary SELECT policy.
  -- Meal Staff are intentionally read-only on student records; do not request
  -- a row lock that would require the UPDATE policy they must not receive.
  SELECT s.student_number, s.name, s.grade_class
    INTO v_student_number, v_student_name, v_grade_class
  FROM public.students s
  WHERE s.school_id = v_school_id
    AND s.id = v_student_id
    AND s.is_deleted = false;

  IF NOT FOUND THEN
    RAISE EXCEPTION 'Student does not exist, is deleted, or belongs to another school'
      USING ERRCODE = '23503';
  END IF;

  -- Exact event replay remains idempotent, even after later entitlement revocation.
  -- A different event ID for the same natural key is a terminal conflict.
  SELECT m.id INTO v_existing_id
  FROM public.meals m
  WHERE m.school_id = v_school_id
    AND m.student_id = v_student_id
    AND m.meal_type = v_meal_type
    AND m.meal_date = v_meal_date::text
  LIMIT 1;

  IF FOUND THEN
    IF v_existing_id = v_meal_id THEN
      RETURN 'ALREADY_ACCEPTED';
    END IF;
    RETURN 'DUPLICATE_CONFLICT';
  END IF;

  IF NOT EXISTS (
    SELECT 1
    FROM public.meal_entitlements e
    WHERE e.school_id = v_school_id
      AND e.student_id = v_student_id
      AND e.meal_type = v_meal_type
      AND e.is_eligible = true
      AND e.effective_from <= v_meal_date
      AND (e.effective_until IS NULL OR e.effective_until >= v_meal_date)
  ) THEN
    RAISE EXCEPTION 'Student is not eligible for this meal on the selected date'
      USING ERRCODE = '42501';
  END IF;

  INSERT INTO public.meals (
    school_id, id, student_id, student_number, student_name, grade_class,
    meal_type, meal_date, status, notes, serving_station, timestamp_ms
  )
  VALUES (
    v_school_id, v_meal_id, v_student_id, v_student_number, v_student_name,
    v_grade_class, v_meal_type, v_meal_date::text, 'SERVED', v_notes,
    v_serving_station, v_timestamp_ms
  )
  ON CONFLICT (school_id, student_id, meal_type, meal_date) DO NOTHING
  RETURNING id INTO v_inserted_id;

  IF v_inserted_id IS NOT NULL THEN
    RETURN 'INSERTED';
  END IF;

  -- Defensive fallback for a writer that does not use the advisory lock.
  SELECT m.id INTO v_existing_id
  FROM public.meals m
  WHERE m.school_id = v_school_id
    AND m.student_id = v_student_id
    AND m.meal_type = v_meal_type
    AND m.meal_date = v_meal_date::text
  LIMIT 1;

  IF v_existing_id = v_meal_id THEN
    RETURN 'ALREADY_ACCEPTED';
  END IF;
  IF v_existing_id IS NOT NULL THEN
    RETURN 'DUPLICATE_CONFLICT';
  END IF;

  RAISE EXCEPTION 'Meal serving could not be persisted; retry safely';
END;
$$;

REVOKE ALL ON FUNCTION public.scholink_insert_meal_once(jsonb) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.scholink_insert_meal_once(jsonb) TO authenticated;
