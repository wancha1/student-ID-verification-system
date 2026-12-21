-- Scholink V1: remove cross-role issuer enrollment approval.
-- Both Admin and Head Teacher may enroll their own device directly.
-- Cryptographic proof-of-possession and active school membership remain mandatory.
-- This is additive; no historical migration is modified.

ALTER TABLE public.issuer_enrollment_requests
  DROP CONSTRAINT issuer_enrollment_requests_approval_mode_check,
  ADD CONSTRAINT issuer_enrollment_requests_approval_mode_check
    CHECK (approval_mode IN ('DUAL_ROLE', 'EMERGENCY_SINGLE_ADMIN', 'SELF_ENROLLMENT_V1'));

ALTER TABLE public.issuer_enrollment_requests
  DROP CONSTRAINT issuer_enrollment_approver_distinct,
  ADD CONSTRAINT issuer_enrollment_approver_distinct
    CHECK (
      approval_mode IN ('EMERGENCY_SINGLE_ADMIN', 'SELF_ENROLLMENT_V1')
      OR approver_user_id IS NULL
      OR approver_user_id <> requester_user_id
    );

CREATE OR REPLACE FUNCTION public.scholink_request_issuer_enrollment(
  p_school_id text,
  p_device_fingerprint_sha256 text,
  p_device_label text,
  p_public_key_base64 text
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
  v_public_key_bytes bytea;
  v_public_key_fingerprint text;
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
  IF p_public_key_base64 IS NULL OR length(p_public_key_base64) NOT BETWEEN 80 AND 1024 THEN
    RAISE EXCEPTION 'A valid X.509 SPKI public key is required';
  END IF;
  BEGIN
    v_public_key_bytes := decode(p_public_key_base64, 'base64');
  EXCEPTION WHEN OTHERS THEN
    RAISE EXCEPTION 'Public key is not valid Base64';
  END;
  IF octet_length(v_public_key_bytes) NOT BETWEEN 64 AND 256 THEN
    RAISE EXCEPTION 'Public key encoding has an invalid length';
  END IF;
  v_public_key_fingerprint := encode(extensions.digest(v_public_key_bytes, 'sha256'), 'hex');

  IF NOT private.is_active_staff(p_school_id, ARRAY['ADMIN','HEAD_TEACHER']::text[]) THEN
    RAISE EXCEPTION 'Only an active Admin or Head Teacher may enroll an issuer device'
      USING ERRCODE = '42501';
  END IF;

  SELECT sm.role INTO v_role
  FROM public.staff_memberships sm
  WHERE sm.school_id = p_school_id
    AND sm.user_id = v_actor
    AND sm.is_active = true;

  INSERT INTO public.issuer_enrollment_requests (
    school_id, requester_user_id, requester_role,
    device_fingerprint_sha256, device_label,
    requested_public_key_base64, requested_public_key_fingerprint_sha256,
    status, approval_mode, approver_user_id, approver_role,
    decision_reason, decided_at
  ) VALUES (
    p_school_id, v_actor, v_role,
    lower(p_device_fingerprint_sha256), btrim(p_device_label),
    p_public_key_base64, v_public_key_fingerprint,
    'APPROVED_AWAITING_PROOF', 'SELF_ENROLLMENT_V1', v_actor, v_role,
    'V1 direct enrollment; cryptographic proof-of-possession required', now()
  )
  RETURNING request_id INTO v_request_id;

  INSERT INTO public.issuer_enrollment_request_events (
    request_id, school_id, event_type, actor_user_id, actor_role, metadata
  ) VALUES (
    v_request_id, p_school_id, 'REQUESTED', v_actor, v_role,
    jsonb_build_object(
      'device_fingerprint_sha256', lower(p_device_fingerprint_sha256),
      'device_label', btrim(p_device_label),
      'public_key_fingerprint_sha256', v_public_key_fingerprint,
      'approval_mode', 'SELF_ENROLLMENT_V1'
    )
  );

  INSERT INTO public.issuer_enrollment_request_events (
    request_id, school_id, event_type, actor_user_id, actor_role, reason, metadata
  ) VALUES (
    v_request_id, p_school_id, 'APPROVED', v_actor, v_role,
    'V1 direct enrollment; cryptographic proof-of-possession required',
    jsonb_build_object('approval_mode', 'SELF_ENROLLMENT_V1')
  );

  RETURN v_request_id;
END;
$function$;

REVOKE ALL ON FUNCTION public.scholink_request_issuer_enrollment(text, text, text, text)
  FROM PUBLIC, anon, service_role;
GRANT EXECUTE ON FUNCTION public.scholink_request_issuer_enrollment(text, text, text, text)
  TO authenticated;

COMMENT ON FUNCTION public.scholink_request_issuer_enrollment(text, text, text, text) IS
  'V1 direct issuer enrollment for active Admin and Head Teacher memberships. No cross-role approval; Android Keystore proof-of-possession is still mandatory before a key becomes trusted.';
