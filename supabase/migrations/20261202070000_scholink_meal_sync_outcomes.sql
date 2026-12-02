-- Make meal-serving acknowledgement explicit and serialize competing devices.
-- The existing unique school/student/meal/date index remains the final integrity backstop.

DROP FUNCTION public.scholink_insert_meal_once(jsonb);

CREATE FUNCTION public.scholink_insert_meal_once(p_row jsonb)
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
BEGIN
  IF p_row IS NULL OR jsonb_typeof(p_row) <> 'object' THEN
    RAISE EXCEPTION 'A meal record is required';
  END IF;

  SELECT x.school_id, x.student_id, x.id, x.meal_type, NULLIF(x.meal_date, '')::date
    INTO v_school_id, v_student_id, v_meal_id, v_meal_type, v_meal_date
  FROM jsonb_to_record(p_row) AS x(
    school_id text, student_id text, id text, meal_type text, meal_date text
  );

  IF v_school_id IS NULL OR v_student_id IS NULL OR v_meal_id IS NULL
     OR length(btrim(v_meal_id)) = 0 OR v_meal_date IS NULL
     OR v_meal_type IS NULL OR v_meal_type NOT IN ('LUNCH', 'DINNER') THEN
    RAISE EXCEPTION 'Meal record has invalid school, student, event ID, date, or meal type';
  END IF;
  IF v_meal_date > current_date THEN
    RAISE EXCEPTION 'Future meal dates are not allowed';
  END IF;
  IF NOT private.is_active_staff(v_school_id, ARRAY['ADMIN','MEAL_STAFF']::text[]) THEN
    RAISE EXCEPTION 'Only active school Meal Staff or Administrators can record meals'
      USING ERRCODE = '42501';
  END IF;

  -- Serialize all submissions for the same natural serving key. Hash collisions
  -- only cause harmless extra serialization; they cannot weaken uniqueness.
  PERFORM pg_advisory_xact_lock(
    hashtextextended(
      v_school_id || '|' || v_student_id || '|' || v_meal_type || '|' || v_meal_date::text,
      0
    )
  );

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
  SELECT
    x.school_id, x.id, x.student_id, x.student_number, x.student_name, x.grade_class,
    x.meal_type, x.meal_date, x.status, coalesce(x.notes, ''),
    x.serving_station, x.timestamp_ms
  FROM jsonb_to_record(p_row) AS x(
    school_id text, id text, student_id text, student_number text,
    student_name text, grade_class text, meal_type text, meal_date text,
    status text, notes text, serving_station text, timestamp_ms bigint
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
