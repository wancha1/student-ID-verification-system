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

  v_school_id := current_setting('request.jwt.claim.school_id', true);
  -- School scope is taken from the authenticated staff membership, never a client parameter.
  SELECT m.school_id INTO v_school_id
  FROM public.staff_memberships m
  WHERE m.user_id = v_actor
    AND m.is_active = true
    AND m.role = 'ADMIN'
  ORDER BY m.school_id
  LIMIT 1;

  IF v_school_id IS NULL
     OR NOT private.is_active_staff(v_school_id, ARRAY['ADMIN']::text[]) THEN
    RAISE EXCEPTION 'Only an active school Administrator can change meal eligibility';
  END IF;

  IF p_meal_type NOT IN ('LUNCH', 'DINNER') THEN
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

REVOKE ALL ON FUNCTION public.scholink_set_meal_eligibility(text[], text, boolean, date, date)
  FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.scholink_set_meal_eligibility(text[], text, boolean, date, date)
  TO authenticated;

CREATE OR REPLACE FUNCTION public.scholink_get_meal_eligibility(p_student_id text)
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
  WHERE e.student_id = p_student_id
    AND private.is_active_staff(e.school_id, ARRAY['ADMIN','MEAL_STAFF']::text[])
    AND current_date >= e.effective_from
    AND (e.effective_until IS NULL OR current_date <= e.effective_until)
  ORDER BY e.meal_type;
$$;
REVOKE ALL ON FUNCTION public.scholink_get_meal_eligibility(text) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.scholink_get_meal_eligibility(text) TO authenticated;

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
