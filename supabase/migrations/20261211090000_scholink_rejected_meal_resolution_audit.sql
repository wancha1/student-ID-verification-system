-- Server-authoritative, append-only audit for rejected meal reconciliation.
-- Rejected meals may never have reached public.meals, so retain the submitted
-- snapshot. Actor identity and timestamp are derived by the server.
CREATE TABLE public.meal_resolution_events (
  event_id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  school_id text NOT NULL REFERENCES public.schools(id) ON DELETE RESTRICT,
  request_id uuid NOT NULL,
  meal_record_id text NOT NULL,
  action text NOT NULL CHECK (action IN ('ACKNOWLEDGE_VOID', 'CORRECT_AND_REQUEUE')),
  reason text NOT NULL CHECK (length(btrim(reason)) >= 5),
  actor_user_id uuid NOT NULL REFERENCES auth.users(id) ON DELETE RESTRICT,
  occurred_at timestamptz NOT NULL DEFAULT clock_timestamp(),
  meal_snapshot jsonb NOT NULL CHECK (jsonb_typeof(meal_snapshot) = 'object'),
  resolved_snapshot jsonb CHECK (resolved_snapshot IS NULL OR jsonb_typeof(resolved_snapshot) = 'object'),
  UNIQUE (school_id, request_id)
);
CREATE INDEX meal_resolution_events_school_meal_idx
  ON public.meal_resolution_events (school_id, meal_record_id, occurred_at DESC);
ALTER TABLE public.meal_resolution_events ENABLE ROW LEVEL SECURITY;
GRANT SELECT ON public.meal_resolution_events TO authenticated;
REVOKE INSERT, UPDATE, DELETE, TRUNCATE ON public.meal_resolution_events FROM anon, authenticated;
CREATE POLICY meal_resolution_events_read_policy ON public.meal_resolution_events
  FOR SELECT TO authenticated
  USING (private.is_active_staff(school_id, ARRAY['ADMIN','HEAD_TEACHER']::text[]));

CREATE OR REPLACE FUNCTION private.reject_meal_resolution_event_mutation()
RETURNS trigger LANGUAGE plpgsql SET search_path = '' AS $$
BEGIN
  RAISE EXCEPTION 'Meal resolution events are append-only' USING ERRCODE = '42501';
END;
$$;
CREATE TRIGGER meal_resolution_events_immutable
  BEFORE UPDATE OR DELETE ON public.meal_resolution_events
  FOR EACH ROW EXECUTE FUNCTION private.reject_meal_resolution_event_mutation();

CREATE OR REPLACE FUNCTION public.scholink_resolve_rejected_meal(
  p_school_id text, p_request_id uuid, p_meal_record_id text,
  p_action text, p_reason text, p_meal_snapshot jsonb, p_resolved_snapshot jsonb DEFAULT NULL
)
RETURNS uuid LANGUAGE plpgsql SECURITY DEFINER SET search_path = '' AS $$
DECLARE
  v_actor uuid := auth.uid();
  v_event_id uuid;
BEGIN
  IF v_actor IS NULL THEN
    RAISE EXCEPTION 'An authenticated staff session is required' USING ERRCODE = '42501';
  END IF;
  IF NOT private.is_active_staff(p_school_id, ARRAY['ADMIN','HEAD_TEACHER']::text[]) THEN
    RAISE EXCEPTION 'Only an active Administrator or Head Teacher may resolve rejected meals' USING ERRCODE = '42501';
  END IF;
  IF p_request_id IS NULL OR NULLIF(btrim(p_meal_record_id), '') IS NULL
     OR p_action IS NULL
     OR p_action NOT IN ('ACKNOWLEDGE_VOID', 'CORRECT_AND_REQUEUE')
     OR length(btrim(coalesce(p_reason, ''))) < 5
     OR p_meal_snapshot IS NULL OR jsonb_typeof(p_meal_snapshot) <> 'object'
     OR p_meal_snapshot->>'id' IS DISTINCT FROM p_meal_record_id
     OR p_meal_snapshot->>'school_id' IS DISTINCT FROM p_school_id
     OR (p_action = 'CORRECT_AND_REQUEUE' AND (p_resolved_snapshot IS NULL OR jsonb_typeof(p_resolved_snapshot) <> 'object'))
     OR (p_action = 'ACKNOWLEDGE_VOID' AND p_resolved_snapshot IS NOT NULL)
     OR (p_resolved_snapshot IS NOT NULL AND (
       p_resolved_snapshot->>'id' IS DISTINCT FROM p_meal_record_id
       OR p_resolved_snapshot->>'school_id' IS DISTINCT FROM p_school_id
     )) THEN
    RAISE EXCEPTION 'Invalid rejected-meal resolution payload' USING ERRCODE = '22023';
  END IF;
  INSERT INTO public.meal_resolution_events (
    school_id, request_id, meal_record_id, action, reason, actor_user_id, meal_snapshot, resolved_snapshot
  ) VALUES (
    p_school_id, p_request_id, p_meal_record_id, p_action, btrim(p_reason), v_actor, p_meal_snapshot, p_resolved_snapshot
  ) ON CONFLICT (school_id, request_id) DO NOTHING
  RETURNING event_id INTO v_event_id;
  IF v_event_id IS NULL THEN
    SELECT e.event_id INTO v_event_id FROM public.meal_resolution_events e
    WHERE e.school_id = p_school_id AND e.request_id = p_request_id
      AND e.meal_record_id = p_meal_record_id AND e.action = p_action
      AND e.reason = btrim(p_reason) AND e.meal_snapshot = p_meal_snapshot
      AND e.resolved_snapshot IS NOT DISTINCT FROM p_resolved_snapshot;
    IF v_event_id IS NULL THEN
      RAISE EXCEPTION 'Resolution request ID was already used for a different action' USING ERRCODE = '23505';
    END IF;
  END IF;
  RETURN v_event_id;
END;
$$;
REVOKE ALL ON FUNCTION public.scholink_resolve_rejected_meal(text, uuid, text, text, text, jsonb, jsonb) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.scholink_resolve_rejected_meal(text, uuid, text, text, text, jsonb, jsonb) TO authenticated;
