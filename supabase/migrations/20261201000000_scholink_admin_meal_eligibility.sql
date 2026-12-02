-- Scholink V1: Admin-controlled Lunch/Dinner eligibility.
-- Entitlements are independent of school fees and boarding status.
-- Writes are exposed only through an authenticated, role-checked RPC.

CREATE TABLE public.meal_entitlements (
  school_id text NOT NULL,
  student_id text NOT NULL,
  meal_type text NOT NULL CHECK (meal_type IN ('LUNCH', 'DINNER')),
  is_eligible boolean NOT NULL DEFAULT false,
  effective_from date NOT NULL DEFAULT current_date,
  effective_until date,
  updated_by uuid NOT NULL,
  updated_at timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (school_id, student_id, meal_type),
  FOREIGN KEY (school_id, student_id)
    REFERENCES public.students (school_id, id) ON DELETE CASCADE,
  CHECK (effective_until IS NULL OR effective_until >= effective_from)
);

CREATE TABLE public.meal_entitlement_events (
  event_id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  school_id text NOT NULL,
  student_id text NOT NULL,
  meal_type text NOT NULL CHECK (meal_type IN ('LUNCH', 'DINNER')),
  is_eligible boolean NOT NULL,
  effective_from date NOT NULL,
  effective_until date,
  actor_user_id uuid NOT NULL,
  occurred_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX meal_entitlement_events_student_idx
  ON public.meal_entitlement_events (school_id, student_id, meal_type, event_id);

ALTER TABLE public.meal_entitlements ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.meal_entitlement_events ENABLE ROW LEVEL SECURITY;

REVOKE ALL ON public.meal_entitlements, public.meal_entitlement_events
  FROM PUBLIC, anon, authenticated;
GRANT SELECT ON public.meal_entitlements TO authenticated;
GRANT SELECT ON public.meal_entitlement_events TO authenticated;

CREATE POLICY meal_entitlements_staff_read
  ON public.meal_entitlements FOR SELECT TO authenticated
  USING (private.is_active_staff(school_id, ARRAY['ADMIN','MEAL_STAFF']::text[]));

CREATE POLICY meal_entitlement_events_admin_read
  ON public.meal_entitlement_events FOR SELECT TO authenticated
  USING (private.is_active_staff(school_id, ARRAY['ADMIN']::text[]));

CREATE OR REPLACE FUNCTION public.scholink_set_meal_eligibility(
  p_school_id text,
  p_student_ids text[],
  p_meal_type text,
  p_is_eligible boolean,
  p_effective_from date DEFAULT current_date,
  p_effective_until date DEFAULT NULL
)
RETURNS integer
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
  v_school_id text;
  v_actor uuid;
  v_requested integer;
  v_found integer;
  v_changed integer;
BEGIN
  v_actor := auth.uid();
  IF v_actor IS NULL THEN
    RAISE EXCEPTION 'Authentication required';
  END IF;

  v_school_id := p_school_id;
  -- The supplied tenant is accepted only after checking the authenticated membership.
  IF v_school_id IS NULL
     OR NOT private.is_active_staff(v_school_id, ARRAY['ADMIN']::text[]) THEN
    RAISE EXCEPTION 'Only an active school Administrator can change meal eligibility';
  END IF;

  IF p_meal_type IS NULL OR p_meal_type NOT IN ('LUNCH', 'DINNER') THEN
    RAISE EXCEPTION 'Meal type must be LUNCH or DINNER';
  END IF;
  IF p_student_ids IS NULL OR cardinality(p_student_ids) = 0 THEN
    RAISE EXCEPTION 'Select at least one student';
  END IF;
  IF p_effective_from IS NULL OR
     (p_effective_until IS NOT NULL AND p_effective_until < p_effective_from) THEN
    RAISE EXCEPTION 'Invalid eligibility date range';
  END IF;

  SELECT count(DISTINCT x) INTO v_requested
  FROM unnest(p_student_ids) AS x
  WHERE x IS NOT NULL AND length(trim(x)) > 0;
  IF v_requested <> cardinality(p_student_ids) THEN
    RAISE EXCEPTION 'Student selection contains blank or duplicate IDs';
  END IF;

  SELECT count(*) INTO v_found
  FROM public.students s
  WHERE s.school_id = v_school_id
    AND s.id = ANY(p_student_ids);
  IF v_found <> cardinality(p_student_ids) THEN
    RAISE EXCEPTION 'One or more selected students do not belong to this school';
  END IF;

  INSERT INTO public.meal_entitlements (
    school_id, student_id, meal_type, is_eligible,
    effective_from, effective_until, updated_by, updated_at
  )
  SELECT v_school_id, s.id, p_meal_type, p_is_eligible,
         p_effective_from, p_effective_until, v_actor, now()
  FROM public.students s
  WHERE s.school_id = v_school_id
    AND s.id = ANY(p_student_ids)
  ON CONFLICT (school_id, student_id, meal_type)
  DO UPDATE SET
    is_eligible = EXCLUDED.is_eligible,
    effective_from = EXCLUDED.effective_from,
    effective_until = EXCLUDED.effective_until,
    updated_by = EXCLUDED.updated_by,
    updated_at = now();

  INSERT INTO public.meal_entitlement_events (
    school_id, student_id, meal_type, is_eligible,
    effective_from, effective_until, actor_user_id
  )
  SELECT e.school_id, e.student_id, e.meal_type, e.is_eligible,
         e.effective_from, e.effective_until, v_actor
  FROM public.meal_entitlements e
  WHERE e.school_id = v_school_id
    AND e.meal_type = p_meal_type
    AND e.student_id = ANY(p_student_ids);

  GET DIAGNOSTICS v_changed = ROW_COUNT;
  RETURN v_changed;
END;
$$;

REVOKE ALL ON FUNCTION public.scholink_set_meal_eligibility(text, text[], text, boolean, date, date)
  FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.scholink_set_meal_eligibility(text, text[], text, boolean, date, date)
  TO authenticated;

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
    AND current_date >= e.effective_from
    AND (e.effective_until IS NULL OR current_date <= e.effective_until)
  ORDER BY e.meal_type;
$$;
REVOKE ALL ON FUNCTION public.scholink_get_meal_eligibility(text, text) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.scholink_get_meal_eligibility(text, text) TO authenticated;

CREATE OR REPLACE FUNCTION private.reject_meal_entitlement_event_mutation()
RETURNS trigger
LANGUAGE plpgsql
SET search_path = ''
AS $$
BEGIN
  RAISE EXCEPTION 'Meal entitlement events are append-only';
END;
$$;

CREATE TRIGGER meal_entitlement_events_immutable
  BEFORE UPDATE OR DELETE ON public.meal_entitlement_events
  FOR EACH ROW EXECUTE FUNCTION private.reject_meal_entitlement_event_mutation();


-- Enforce entitlement again at the server boundary when a meal is recorded.
-- The existing client RPC remains idempotent, while this replacement fails
-- closed for missing, revoked, future, or expired entitlements.
CREATE OR REPLACE FUNCTION public.scholink_insert_meal_once(p_row jsonb)
RETURNS boolean
LANGUAGE plpgsql
SECURITY INVOKER
SET search_path = ''
AS $$
DECLARE
  v_school_id text;
  v_student_id text;
  v_meal_type text;
  v_meal_date date;
  v_inserted integer;
BEGIN
  IF p_row IS NULL OR jsonb_typeof(p_row) <> 'object' THEN
    RAISE EXCEPTION 'A meal record is required';
  END IF;

  SELECT x.school_id, x.student_id, x.meal_type, NULLIF(x.meal_date, '')::date
    INTO v_school_id, v_student_id, v_meal_type, v_meal_date
  FROM jsonb_to_record(p_row) AS x(
    school_id text, student_id text, meal_type text, meal_date text
  );

  IF v_school_id IS NULL OR v_student_id IS NULL OR v_meal_date IS NULL
     OR v_meal_type IS NULL OR v_meal_type NOT IN ('LUNCH', 'DINNER') THEN
    RAISE EXCEPTION 'Meal record has invalid school, student, date, or meal type';
  END IF;
  IF v_meal_date > current_date THEN
    RAISE EXCEPTION 'Future meal dates are not allowed';
  END IF;
  IF NOT private.is_active_staff(v_school_id, ARRAY['ADMIN','MEAL_STAFF']::text[]) THEN
    RAISE EXCEPTION 'Only active school Meal Staff or Administrators can record meals'
      USING ERRCODE = '42501';
  END IF;

  -- Preserve idempotency for a previously accepted serving even if eligibility
  -- is later revoked; this retry must not create a second serving or stay stuck.
  IF EXISTS (
    SELECT 1 FROM public.meals m
    WHERE m.school_id = v_school_id
      AND m.student_id = v_student_id
      AND m.meal_type = v_meal_type
      AND m.meal_date = v_meal_date::text
  ) THEN
    RETURN false;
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
  ON CONFLICT DO NOTHING;

  GET DIAGNOSTICS v_inserted = ROW_COUNT;
  RETURN v_inserted = 1;
END;
$$;

REVOKE ALL ON FUNCTION public.scholink_insert_meal_once(jsonb) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.scholink_insert_meal_once(jsonb) TO authenticated;
