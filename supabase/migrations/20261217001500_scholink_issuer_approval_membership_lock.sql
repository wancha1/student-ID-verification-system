-- Revalidate both leadership memberships and school activity while approving
-- an issuer enrollment request. Row locks close the membership-revocation race
-- during the approval transaction; the challenge trigger and proof RPC recheck
-- requester membership again at their respective boundaries.

CREATE OR REPLACE FUNCTION public.scholink_decide_issuer_enrollment(
  p_request_id uuid,
  p_decision text,
  p_reason text DEFAULT NULL
)
RETURNS void
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $function$
DECLARE
  v_actor uuid := auth.uid();
  v_school_id text;
  v_requester uuid;
  v_requester_role text;
  v_actor_role text;
  v_status text;
  v_requester_active_role text;
BEGIN
  IF v_actor IS NULL THEN
    RAISE EXCEPTION 'Authentication is required' USING ERRCODE = '28000';
  END IF;
  IF p_decision IS NULL OR p_decision NOT IN ('APPROVE', 'REJECT') THEN
    RAISE EXCEPTION 'Decision must be APPROVE or REJECT';
  END IF;
  IF p_decision = 'REJECT' AND length(btrim(coalesce(p_reason, ''))) < 10 THEN
    RAISE EXCEPTION 'A rejection reason of at least 10 characters is required';
  END IF;

  SELECT r.school_id, r.requester_user_id, r.requester_role, r.status
    INTO v_school_id, v_requester, v_requester_role, v_status
  FROM public.issuer_enrollment_requests r
  WHERE r.request_id = p_request_id
  FOR UPDATE;

  IF NOT FOUND THEN
    RAISE EXCEPTION 'Issuer enrollment request not found';
  END IF;
  IF v_status <> 'PENDING' THEN
    RAISE EXCEPTION 'Only pending issuer enrollment requests can be decided';
  END IF;

  -- The original requester must still hold the role recorded on the request.
  -- Locking the membership and school rows prevents concurrent deactivation
  -- until this decision and its audit event commit.
  SELECT sm.role INTO v_requester_active_role
  FROM public.staff_memberships sm
  JOIN public.schools s ON s.id = sm.school_id
  WHERE sm.school_id = v_school_id
    AND sm.user_id = v_requester
    AND sm.role = v_requester_role
    AND sm.is_active = true
    AND s.is_active = true
  FOR SHARE OF sm, s;

  IF v_requester_active_role IS NULL THEN
    RAISE EXCEPTION 'Issuer requester no longer has active leadership membership for an active school'
      USING ERRCODE = '42501';
  END IF;

  SELECT sm.role INTO v_actor_role
  FROM public.staff_memberships sm
  JOIN public.schools s ON s.id = sm.school_id
  WHERE sm.school_id = v_school_id
    AND sm.user_id = v_actor
    AND sm.is_active = true
    AND sm.role IN ('ADMIN', 'HEAD_TEACHER')
    AND s.is_active = true
  FOR SHARE OF sm, s;

  IF v_actor_role IS NULL THEN
    RAISE EXCEPTION 'Active school leadership membership is required'
      USING ERRCODE = '42501';
  END IF;
  IF v_actor = v_requester THEN
    RAISE EXCEPTION 'Requester cannot approve or reject their own request'
      USING ERRCODE = '42501';
  END IF;
  IF NOT (
    (v_requester_role = 'ADMIN' AND v_actor_role = 'HEAD_TEACHER')
    OR
    (v_requester_role = 'HEAD_TEACHER' AND v_actor_role = 'ADMIN')
  ) THEN
    RAISE EXCEPTION 'Approval must come from the other leadership role'
      USING ERRCODE = '42501';
  END IF;

  UPDATE public.issuer_enrollment_requests
  SET status = CASE WHEN p_decision = 'APPROVE'
                    THEN 'APPROVED_AWAITING_PROOF' ELSE 'REJECTED' END,
      approval_mode = 'DUAL_ROLE',
      approver_user_id = v_actor,
      approver_role = v_actor_role,
      decision_reason = NULLIF(btrim(p_reason), ''),
      decided_at = now()
  WHERE request_id = p_request_id;

  INSERT INTO public.issuer_enrollment_request_events (
    request_id, school_id, event_type, actor_user_id, actor_role, reason
  ) VALUES (
    p_request_id, v_school_id,
    CASE WHEN p_decision = 'APPROVE' THEN 'APPROVED' ELSE 'REJECTED' END,
    v_actor, v_actor_role, NULLIF(btrim(p_reason), '')
  );
END;
$function$;

REVOKE ALL ON FUNCTION public.scholink_decide_issuer_enrollment(uuid, text, text)
  FROM PUBLIC, anon, service_role;
GRANT EXECUTE ON FUNCTION public.scholink_decide_issuer_enrollment(uuid, text, text)
  TO authenticated;

COMMENT ON FUNCTION public.scholink_decide_issuer_enrollment(uuid, text, text) IS
  'Dual-role issuer approval. Revalidates and row-locks both active leadership memberships and the active school during the decision transaction.';


-- Apply the same membership/school locking rule to the explicit emergency
-- single-Admin path. Its exception is intentional, but it must not survive a
-- concurrent deactivation of the requesting Admin or school.
CREATE OR REPLACE FUNCTION public.scholink_emergency_approve_issuer_enrollment(
  p_request_id uuid,
  p_reason text
)
RETURNS void
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $function$
DECLARE
  v_actor uuid := auth.uid();
  v_school_id text;
  v_requester uuid;
  v_requester_role text;
  v_status text;
  v_actor_role text;
BEGIN
  IF v_actor IS NULL THEN
    RAISE EXCEPTION 'Authentication is required' USING ERRCODE = '28000';
  END IF;
  IF length(btrim(coalesce(p_reason, ''))) < 20 THEN
    RAISE EXCEPTION 'Emergency approval requires a reason of at least 20 characters';
  END IF;

  SELECT r.school_id, r.requester_user_id, r.requester_role, r.status
    INTO v_school_id, v_requester, v_requester_role, v_status
  FROM public.issuer_enrollment_requests r
  WHERE r.request_id = p_request_id
  FOR UPDATE;

  IF NOT FOUND THEN
    RAISE EXCEPTION 'Issuer enrollment request not found';
  END IF;
  IF v_status <> 'PENDING' THEN
    RAISE EXCEPTION 'Only pending issuer enrollment requests can be emergency-approved';
  END IF;
  IF v_requester_role <> 'ADMIN' OR v_requester <> v_actor THEN
    RAISE EXCEPTION 'Emergency single-Admin approval is restricted to the requesting Admin'
      USING ERRCODE = '42501';
  END IF;

  SELECT sm.role INTO v_actor_role
  FROM public.staff_memberships sm
  JOIN public.schools s ON s.id = sm.school_id
  WHERE sm.school_id = v_school_id
    AND sm.user_id = v_actor
    AND sm.role = 'ADMIN'
    AND sm.is_active = true
    AND s.is_active = true
  FOR SHARE OF sm, s;

  IF v_actor_role IS NULL THEN
    RAISE EXCEPTION 'An active Admin membership for an active school is required'
      USING ERRCODE = '42501';
  END IF;

  UPDATE public.issuer_enrollment_requests
  SET status = 'EMERGENCY_APPROVED_AWAITING_PROOF',
      approval_mode = 'EMERGENCY_SINGLE_ADMIN',
      approver_user_id = v_actor,
      approver_role = 'ADMIN',
      decision_reason = btrim(p_reason),
      decided_at = now()
  WHERE request_id = p_request_id;

  INSERT INTO public.issuer_enrollment_request_events (
    request_id, school_id, event_type, actor_user_id, actor_role, reason,
    metadata
  ) VALUES (
    p_request_id, v_school_id, 'EMERGENCY_APPROVED', v_actor, 'ADMIN',
    btrim(p_reason), jsonb_build_object('assurance_level', 'SINGLE_ADMIN_EXCEPTION')
  );
END;
$function$;

REVOKE ALL ON FUNCTION public.scholink_emergency_approve_issuer_enrollment(uuid, text)
  FROM PUBLIC, anon, service_role;
GRANT EXECUTE ON FUNCTION public.scholink_emergency_approve_issuer_enrollment(uuid, text)
  TO authenticated;

COMMENT ON FUNCTION public.scholink_emergency_approve_issuer_enrollment(uuid, text) IS
  'Explicit single-Admin emergency exception. Locks the active Admin membership and active school through the decision transaction; still requires cryptographic proof-of-possession.';
