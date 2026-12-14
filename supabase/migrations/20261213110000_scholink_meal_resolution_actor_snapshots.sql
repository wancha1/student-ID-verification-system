-- Preserve the actor's display identity and role as they existed when a
-- rejected-meal resolution was committed. Existing events intentionally remain
-- NULL: current membership data cannot reliably reconstruct historical values.
ALTER TABLE public.meal_resolution_events
  ADD COLUMN actor_name_snapshot text,
  ADD COLUMN actor_role_snapshot text;

COMMENT ON COLUMN public.meal_resolution_events.actor_name_snapshot IS
  'Actor display name captured at resolution time; NULL for events predating snapshots.';
COMMENT ON COLUMN public.meal_resolution_events.actor_role_snapshot IS
  'Actor role captured at resolution time; NULL for events predating snapshots.';

CREATE OR REPLACE FUNCTION public.scholink_resolve_rejected_meal(
  p_school_id text,
  p_request_id uuid,
  p_meal_record_id text,
  p_action text,
  p_reason text,
  p_meal_snapshot jsonb,
  p_resolved_snapshot jsonb DEFAULT NULL,
  p_rejection_receipt_id uuid DEFAULT NULL
)
RETURNS uuid
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
  v_actor uuid := auth.uid();
  v_actor_name text;
  v_actor_role text;
  v_event_id uuid;
  v_receipt_school text;
  v_receipt_meal_id text;
  v_receipt_payload jsonb;
BEGIN
  IF v_actor IS NULL THEN
    RAISE EXCEPTION 'An authenticated staff session is required' USING ERRCODE = '42501';
  END IF;
  IF NOT private.is_active_staff(p_school_id, ARRAY['ADMIN','HEAD_TEACHER']::text[]) THEN
    RAISE EXCEPTION 'Only an active Administrator or Head Teacher may resolve rejected meals' USING ERRCODE = '42501';
  END IF;

  SELECT COALESCE(NULLIF(btrim(m.full_name), ''), 'Unknown staff member'), m.role
    INTO v_actor_name, v_actor_role
  FROM public.staff_memberships m
  WHERE m.school_id = p_school_id AND m.user_id = v_actor AND m.is_active = true;

  IF v_actor_role IS NULL THEN
    RAISE EXCEPTION 'Active leadership membership could not be resolved' USING ERRCODE = '42501';
  END IF;

  IF p_request_id IS NULL OR NULLIF(btrim(p_meal_record_id), '') IS NULL
     OR p_action IS NULL
     OR p_action NOT IN ('ACKNOWLEDGE_VOID', 'CORRECT_AND_REQUEUE')
     OR length(btrim(coalesce(p_reason, ''))) < 5
     OR p_meal_snapshot IS NULL OR jsonb_typeof(p_meal_snapshot) <> 'object'
     OR p_meal_snapshot->>'id' IS DISTINCT FROM p_meal_record_id
     OR p_meal_snapshot->>'school_id' IS DISTINCT FROM p_school_id
     OR p_rejection_receipt_id IS NULL
     OR (p_action = 'CORRECT_AND_REQUEUE' AND (
       p_resolved_snapshot IS NULL OR jsonb_typeof(p_resolved_snapshot) <> 'object'
       OR NULLIF(btrim(p_resolved_snapshot->>'id'), '') IS NULL
       OR p_resolved_snapshot->>'id' = p_meal_record_id
     ))
     OR (p_action = 'ACKNOWLEDGE_VOID' AND p_resolved_snapshot IS NOT NULL)
     OR (p_resolved_snapshot IS NOT NULL AND (
       p_resolved_snapshot->>'school_id' IS DISTINCT FROM p_school_id
     )) THEN
    RAISE EXCEPTION 'Invalid rejected-meal resolution payload' USING ERRCODE = '22023';
  END IF;

  SELECT r.school_id, r.meal_event_id, r.submitted_payload
    INTO v_receipt_school, v_receipt_meal_id, v_receipt_payload
  FROM public.meal_sync_rejection_receipts r
  WHERE r.receipt_id = p_rejection_receipt_id;
  IF NOT FOUND OR v_receipt_school IS DISTINCT FROM p_school_id
     OR v_receipt_meal_id IS DISTINCT FROM p_meal_record_id
     OR v_receipt_payload IS DISTINCT FROM p_meal_snapshot THEN
    RAISE EXCEPTION 'Rejection receipt does not match this school, meal event and original snapshot'
      USING ERRCODE = '22023';
  END IF;

  INSERT INTO public.meal_resolution_events (
    school_id, request_id, meal_record_id, action, reason, actor_user_id,
    actor_name_snapshot, actor_role_snapshot,
    meal_snapshot, resolved_snapshot, rejection_receipt_id
  ) VALUES (
    p_school_id, p_request_id, p_meal_record_id, p_action, btrim(p_reason), v_actor,
    v_actor_name, v_actor_role,
    p_meal_snapshot, p_resolved_snapshot, p_rejection_receipt_id
  ) ON CONFLICT (school_id, request_id) DO NOTHING
  RETURNING event_id INTO v_event_id;

  IF v_event_id IS NULL THEN
    SELECT e.event_id INTO v_event_id FROM public.meal_resolution_events e
    WHERE e.school_id = p_school_id AND e.request_id = p_request_id
      AND e.meal_record_id = p_meal_record_id AND e.action = p_action
      AND e.reason = btrim(p_reason) AND e.meal_snapshot = p_meal_snapshot
      AND e.resolved_snapshot IS NOT DISTINCT FROM p_resolved_snapshot
      AND e.rejection_receipt_id = p_rejection_receipt_id;
    IF v_event_id IS NULL THEN
      RAISE EXCEPTION 'Resolution request ID was already used for a different action' USING ERRCODE = '23505';
    END IF;
  END IF;
  RETURN v_event_id;
END;
$$;

REVOKE ALL ON FUNCTION public.scholink_resolve_rejected_meal(text, uuid, text, text, text, jsonb, jsonb, uuid)
  FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.scholink_resolve_rejected_meal(text, uuid, text, text, text, jsonb, jsonb, uuid)
  TO authenticated;

COMMENT ON FUNCTION public.scholink_resolve_rejected_meal(text, uuid, text, text, text, jsonb, jsonb, uuid) IS
  'Resolves a rejected meal only when its immutable server-issued rejection receipt matches the original snapshot; corrected requeues must use a new event ID.';

-- Keep the public RPC's result shape stable while returning the immutable
-- actor snapshot. Pre-migration rows are explicitly labelled as unavailable.
CREATE OR REPLACE FUNCTION public.scholink_list_meal_resolution_events(p_school_id text)
RETURNS TABLE (
  event_id uuid,
  meal_record_id text,
  action text,
  reason text,
  actor_name text,
  actor_role text,
  occurred_at timestamptz,
  resolved_snapshot jsonb,
  rejection_receipt_id uuid
)
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
BEGIN
  IF auth.uid() IS NULL THEN
    RAISE EXCEPTION 'An authenticated staff session is required' USING ERRCODE = '42501';
  END IF;
  IF NOT private.is_active_staff(p_school_id, ARRAY['ADMIN','HEAD_TEACHER']::text[]) THEN
    RAISE EXCEPTION 'Only an active Administrator or Head Teacher may view meal resolution history' USING ERRCODE = '42501';
  END IF;

  RETURN QUERY
  SELECT
    e.event_id,
    e.meal_record_id,
    e.action,
    e.reason,
    COALESCE(e.actor_name_snapshot, 'Historical actor details unavailable') AS actor_name,
    COALESCE(e.actor_role_snapshot, 'UNKNOWN_HISTORICAL_ROLE') AS actor_role,
    e.occurred_at,
    e.resolved_snapshot,
    e.rejection_receipt_id
  FROM public.meal_resolution_events e
  WHERE e.school_id = p_school_id
  ORDER BY e.occurred_at DESC, e.event_id;
END;
$$;

REVOKE ALL ON FUNCTION public.scholink_list_meal_resolution_events(text) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.scholink_list_meal_resolution_events(text) TO authenticated;

NOTIFY pgrst, 'reload schema';
