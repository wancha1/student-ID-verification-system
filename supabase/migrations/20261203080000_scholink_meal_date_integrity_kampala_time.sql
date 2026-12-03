-- Enforce canonical meal-day storage and use the school's local calendar day.
-- The staging data audit found no rows requiring reconciliation.

ALTER TABLE public.meals
  ADD CONSTRAINT meals_meal_date_canonical_chk
  CHECK (
    meal_date ~ '^[0-9]{4}-[0-9]{2}-[0-9]{2}$'
    AND to_char(meal_date::date, 'YYYY-MM-DD') = meal_date
  );

CREATE OR REPLACE FUNCTION private.scholink_local_date(p_instant timestamptz DEFAULT now())
RETURNS date
LANGUAGE sql
STABLE
SET search_path = ''
AS $$
  SELECT (p_instant AT TIME ZONE 'Africa/Kampala')::date;
$$;

REVOKE ALL ON FUNCTION private.scholink_local_date(timestamptz) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION private.scholink_local_date(timestamptz) TO authenticated;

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
  IF v_meal_date > private.scholink_local_date() THEN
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

  PERFORM pg_advisory_xact_lock(
    hashtextextended(
      v_school_id || '|' || v_student_id || '|' || v_meal_type || '|' || v_meal_date::text,
      0
    )
  );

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

CREATE OR REPLACE FUNCTION public.scholink_get_meal_eligibility(p_school_id text, p_student_id text)
RETURNS TABLE (
  meal_type text,
  is_eligible boolean,
  effective_from date,
  effective_until date,
  updated_at timestamptz
)
LANGUAGE sql
STABLE
SECURITY INVOKER
SET search_path = ''
AS $$
  SELECT e.meal_type, e.is_eligible, e.effective_from, e.effective_until, e.updated_at
  FROM public.meal_entitlements e
  WHERE e.school_id = p_school_id
    AND e.student_id = p_student_id
    AND private.is_active_staff(e.school_id, ARRAY['ADMIN','MEAL_STAFF']::text[])
    AND private.scholink_local_date() >= e.effective_from
    AND (e.effective_until IS NULL OR private.scholink_local_date() <= e.effective_until)
  ORDER BY e.meal_type;
$$;
REVOKE ALL ON FUNCTION public.scholink_get_meal_eligibility(text, text) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.scholink_get_meal_eligibility(text, text) TO authenticated;
