-- Scholink v1.1: issuer enrollment request and approval governance.
-- This migration deliberately DOES NOT register a trusted public key.
-- A separately deployed server-side proof-of-possession verifier must complete
-- enrollment after checking a signature from the device's Android Keystore key.

CREATE TABLE public.issuer_enrollment_requests (
  request_id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  school_id text NOT NULL REFERENCES public.schools(id) ON DELETE RESTRICT,
  requester_user_id uuid NOT NULL REFERENCES auth.users(id) ON DELETE RESTRICT,
  requester_role text NOT NULL CHECK (requester_role IN ('ADMIN', 'HEAD_TEACHER')),
  device_fingerprint_sha256 text NOT NULL
    CHECK (device_fingerprint_sha256 ~ '^[0-9a-fA-F]{64}$'),
  device_label text NOT NULL CHECK (length(btrim(device_label)) BETWEEN 1 AND 120),
  status text NOT NULL DEFAULT 'PENDING'
    CHECK (status IN (
      'PENDING',
      'REJECTED',
      'APPROVED_AWAITING_PROOF',
      'EMERGENCY_APPROVED_AWAITING_PROOF',
      'EXPIRED',
      'ENROLLED'
    )),
  approval_mode text CHECK (approval_mode IN ('DUAL_ROLE', 'EMERGENCY_SINGLE_ADMIN')),
  approver_user_id uuid REFERENCES auth.users(id) ON DELETE RESTRICT,
  approver_role text CHECK (approver_role IN ('ADMIN', 'HEAD_TEACHER')),
  decision_reason text,
  requested_at timestamptz NOT NULL DEFAULT now(),
  decided_at timestamptz,
  proof_verified_at timestamptz,
  enrolled_key_id text,
  CONSTRAINT issuer_enrollment_decision_shape CHECK (
    (status = 'PENDING'
      AND approval_mode IS NULL
      AND approver_user_id IS NULL
      AND approver_role IS NULL
      AND decided_at IS NULL)
    OR
    (status IN ('REJECTED', 'APPROVED_AWAITING_PROOF',
                'EMERGENCY_APPROVED_AWAITING_PROOF', 'EXPIRED', 'ENROLLED')
      AND decided_at IS NOT NULL
      AND approver_user_id IS NOT NULL
      AND approver_role IS NOT NULL)
  ),
  CONSTRAINT issuer_enrollment_approver_distinct CHECK (
    approval_mode = 'EMERGENCY_SINGLE_ADMIN'
    OR approver_user_id IS NULL
    OR approver_user_id <> requester_user_id
  ),
  CONSTRAINT issuer_enrollment_emergency_admin_only CHECK (
    status <> 'EMERGENCY_APPROVED_AWAITING_PROOF'
    OR (requester_role = 'ADMIN'
        AND approver_role = 'ADMIN'
        AND approver_user_id = requester_user_id
        AND approval_mode = 'EMERGENCY_SINGLE_ADMIN'
        AND length(btrim(coalesce(decision_reason, ''))) >= 20)
  )
);

CREATE UNIQUE INDEX issuer_enrollment_one_open_device_request
  ON public.issuer_enrollment_requests (school_id, device_fingerprint_sha256)
  WHERE status IN ('PENDING', 'APPROVED_AWAITING_PROOF',
                   'EMERGENCY_APPROVED_AWAITING_PROOF');

CREATE INDEX issuer_enrollment_school_time_idx
  ON public.issuer_enrollment_requests (school_id, requested_at DESC);

CREATE TABLE public.issuer_enrollment_request_events (
  event_id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  request_id uuid NOT NULL REFERENCES public.issuer_enrollment_requests(request_id)
    ON DELETE RESTRICT,
  school_id text NOT NULL REFERENCES public.schools(id) ON DELETE RESTRICT,
  event_type text NOT NULL CHECK (event_type IN (
    'REQUESTED', 'APPROVED', 'EMERGENCY_APPROVED', 'REJECTED',
    'PROOF_VERIFIED', 'ENROLLED', 'EXPIRED'
  )),
  actor_user_id uuid REFERENCES auth.users(id) ON DELETE RESTRICT,
  actor_role text CHECK (actor_role IN ('ADMIN', 'HEAD_TEACHER')),
  occurred_at timestamptz NOT NULL DEFAULT now(),
  reason text,
  metadata jsonb NOT NULL DEFAULT '{}'::jsonb
);

CREATE INDEX issuer_enrollment_events_school_time_idx
  ON public.issuer_enrollment_request_events (school_id, occurred_at DESC);

ALTER TABLE public.issuer_enrollment_requests ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.issuer_enrollment_request_events ENABLE ROW LEVEL SECURITY;

REVOKE ALL ON public.issuer_enrollment_requests,
  public.issuer_enrollment_request_events
  FROM PUBLIC, anon, authenticated, service_role;
GRANT SELECT ON public.issuer_enrollment_requests,
  public.issuer_enrollment_request_events TO authenticated;

CREATE POLICY issuer_enrollment_leadership_read
  ON public.issuer_enrollment_requests
  FOR SELECT TO authenticated
  USING (private.is_active_staff(school_id, ARRAY['ADMIN','HEAD_TEACHER']::text[]));

CREATE POLICY issuer_enrollment_events_leadership_read
  ON public.issuer_enrollment_request_events
  FOR SELECT TO authenticated
  USING (private.is_active_staff(school_id, ARRAY['ADMIN','HEAD_TEACHER']::text[]));

CREATE OR REPLACE FUNCTION private.reject_issuer_enrollment_event_mutation()
RETURNS trigger
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $function$
BEGIN
  RAISE EXCEPTION 'Issuer enrollment audit events are append-only';
END;
$function$;

REVOKE ALL ON FUNCTION private.reject_issuer_enrollment_event_mutation()
  FROM PUBLIC, anon, authenticated, service_role;

CREATE TRIGGER issuer_enrollment_events_append_only
  BEFORE UPDATE OR DELETE ON public.issuer_enrollment_request_events
  FOR EACH ROW EXECUTE FUNCTION private.reject_issuer_enrollment_event_mutation();

CREATE OR REPLACE FUNCTION public.scholink_request_issuer_enrollment(
  p_school_id text,
  p_device_fingerprint_sha256 text,
  p_device_label text
)
RETURNS uuid
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $function$
DECLARE
  v_actor uuid := auth.uid();
  v_role text;
  v_request_id uuid;
BEGIN
  IF v_actor IS NULL THEN
    RAISE EXCEPTION 'Authentication is required' USING ERRCODE = '28000';
  END IF;
  IF p_device_fingerprint_sha256 !~ '^[0-9a-fA-F]{64}$' THEN
    RAISE EXCEPTION 'Device fingerprint must be a SHA-256 hex digest';
  END IF;
  IF length(btrim(coalesce(p_device_label, ''))) NOT BETWEEN 1 AND 120 THEN
    RAISE EXCEPTION 'Device label must contain 1 to 120 characters';
  END IF;
  IF NOT private.is_active_staff(p_school_id, ARRAY['ADMIN','HEAD_TEACHER']::text[]) THEN
    RAISE EXCEPTION 'Only an active Admin or Head Teacher may request issuer enrollment'
      USING ERRCODE = '42501';
  END IF;

  SELECT sm.role INTO v_role
  FROM public.staff_memberships sm
  WHERE sm.school_id = p_school_id
    AND sm.user_id = v_actor
    AND sm.is_active = true;

  INSERT INTO public.issuer_enrollment_requests (
    school_id, requester_user_id, requester_role,
    device_fingerprint_sha256, device_label
  ) VALUES (
    p_school_id, v_actor, v_role,
    lower(p_device_fingerprint_sha256), btrim(p_device_label)
  )
  RETURNING request_id INTO v_request_id;

  INSERT INTO public.issuer_enrollment_request_events (
    request_id, school_id, event_type, actor_user_id, actor_role, metadata
  ) VALUES (
    v_request_id, p_school_id, 'REQUESTED', v_actor, v_role,
    jsonb_build_object('device_fingerprint_sha256', lower(p_device_fingerprint_sha256),
                       'device_label', btrim(p_device_label))
  );

  RETURN v_request_id;
END;
$function$;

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

  SELECT sm.role INTO v_actor_role
  FROM public.staff_memberships sm
  WHERE sm.school_id = v_school_id
    AND sm.user_id = v_actor
    AND sm.is_active = true;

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
  IF NOT private.is_active_staff(v_school_id, ARRAY['ADMIN']::text[]) THEN
    RAISE EXCEPTION 'An active Admin membership is required'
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

REVOKE ALL ON FUNCTION public.scholink_request_issuer_enrollment(text, text, text)
  FROM PUBLIC, anon, service_role;
REVOKE ALL ON FUNCTION public.scholink_decide_issuer_enrollment(uuid, text, text)
  FROM PUBLIC, anon, service_role;
REVOKE ALL ON FUNCTION public.scholink_emergency_approve_issuer_enrollment(uuid, text)
  FROM PUBLIC, anon, service_role;

GRANT EXECUTE ON FUNCTION public.scholink_request_issuer_enrollment(text, text, text)
  TO authenticated;
GRANT EXECUTE ON FUNCTION public.scholink_decide_issuer_enrollment(uuid, text, text)
  TO authenticated;
GRANT EXECUTE ON FUNCTION public.scholink_emergency_approve_issuer_enrollment(uuid, text)
  TO authenticated;

COMMENT ON TABLE public.issuer_enrollment_requests IS
  'School-scoped issuer enrollment governance. Approval is not key trust; server-side proof-of-possession is still required.';
COMMENT ON FUNCTION public.scholink_emergency_approve_issuer_enrollment(uuid, text) IS
  'Explicit single-Admin emergency exception. The exception is separately audited and remains pending cryptographic proof-of-possession.';
