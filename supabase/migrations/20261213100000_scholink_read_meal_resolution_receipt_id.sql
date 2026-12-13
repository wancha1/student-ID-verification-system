-- Include the immutable server receipt reference in leadership's replicated audit history.
-- Historical events created before receipt binding remain visible with a NULL receipt ID.
-- PostgreSQL cannot change a RETURNS TABLE row type with CREATE OR REPLACE.
DROP FUNCTION public.scholink_list_meal_resolution_events(text);

CREATE FUNCTION public.scholink_list_meal_resolution_events(p_school_id text)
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
    COALESCE(NULLIF(btrim(m.full_name), ''), 'Former staff member') AS actor_name,
    COALESCE(m.role, 'FORMER_STAFF') AS actor_role,
    e.occurred_at,
    e.resolved_snapshot,
    e.rejection_receipt_id
  FROM public.meal_resolution_events e
  LEFT JOIN public.staff_memberships m
    ON m.school_id = e.school_id
   AND m.user_id = e.actor_user_id
  WHERE e.school_id = p_school_id
  ORDER BY e.occurred_at DESC, e.event_id;
END;
$$;

REVOKE ALL ON FUNCTION public.scholink_list_meal_resolution_events(text) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.scholink_list_meal_resolution_events(text) TO authenticated;
