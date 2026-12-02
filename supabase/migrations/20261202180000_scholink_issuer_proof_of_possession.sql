-- Scholink issuer proof-of-possession and atomic trusted-key enrollment.
CREATE SCHEMA IF NOT EXISTS extensions;
CREATE EXTENSION IF NOT EXISTS pgcrypto WITH SCHEMA extensions;
-- The challenge is short-lived, one-time, and bound to the approved request,
-- school, device fingerprint, and SHA-256 fingerprint of the submitted SPKI key.

CREATE TABLE public.issuer_enrollment_challenges (
  challenge_id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  request_id uuid NOT NULL REFERENCES public.issuer_enrollment_requests(request_id) ON DELETE RESTRICT,
  school_id text NOT NULL REFERENCES public.schools(id) ON DELETE RESTRICT,
  device_fingerprint_sha256 text NOT NULL CHECK (device_fingerprint_sha256 ~ '^[0-9a-f]{64}$'),
  public_key_fingerprint_sha256 text NOT NULL CHECK (public_key_fingerprint_sha256 ~ '^[0-9a-f]{64}$'),
  public_key_base64 text NOT NULL,
  nonce_sha256 text NOT NULL CHECK (nonce_sha256 ~ '^[0-9a-f]{64}$'),
  expires_at timestamptz NOT NULL,
  consumed_at timestamptz,
  created_at timestamptz NOT NULL DEFAULT now()
);

ALTER TABLE public.issuer_enrollment_requests
  ADD COLUMN requested_public_key_base64 text,
  ADD COLUMN requested_public_key_fingerprint_sha256 text
    CHECK (requested_public_key_fingerprint_sha256 IS NULL
           OR requested_public_key_fingerprint_sha256 ~ '^[0-9a-f]{64}$');

-- Replace the earlier three-argument request RPC. Approval must bind to the
-- exact public key generated on the requesting device, not a key supplied later.
DROP FUNCTION public.scholink_request_issuer_enrollment(text, text, text);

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
    device_fingerprint_sha256, device_label,
    requested_public_key_base64, requested_public_key_fingerprint_sha256
  ) VALUES (
    p_school_id, v_actor, v_role,
    lower(p_device_fingerprint_sha256), btrim(p_device_label),
    p_public_key_base64, v_public_key_fingerprint
  )
  RETURNING request_id INTO v_request_id;

  INSERT INTO public.issuer_enrollment_request_events (
    request_id, school_id, event_type, actor_user_id, actor_role, metadata
  ) VALUES (
    v_request_id, p_school_id, 'REQUESTED', v_actor, v_role,
    jsonb_build_object(
      'device_fingerprint_sha256', lower(p_device_fingerprint_sha256),
      'device_label', btrim(p_device_label),
      'public_key_fingerprint_sha256', v_public_key_fingerprint
    )
  );

  RETURN v_request_id;
END;
$function$;

REVOKE ALL ON FUNCTION public.scholink_request_issuer_enrollment(text, text, text, text)
  FROM PUBLIC, anon, service_role;
GRANT EXECUTE ON FUNCTION public.scholink_request_issuer_enrollment(text, text, text, text)
  TO authenticated;

CREATE INDEX issuer_enrollment_challenges_request_idx
  ON public.issuer_enrollment_challenges(request_id, created_at DESC);
CREATE INDEX issuer_enrollment_challenges_expiry_idx
  ON public.issuer_enrollment_challenges(expires_at)
  WHERE consumed_at IS NULL;

ALTER TABLE public.issuer_enrollment_challenges ENABLE ROW LEVEL SECURITY;
REVOKE ALL ON public.issuer_enrollment_challenges FROM PUBLIC, anon, authenticated, service_role;

CREATE OR REPLACE FUNCTION public.scholink_issue_issuer_enrollment_challenge(
  p_request_id uuid,
  p_public_key_base64 text
)
RETURNS TABLE (
  challenge_id uuid,
  nonce_base64 text,
  expires_at timestamptz,
  request_id uuid,
  school_id text,
  device_fingerprint_sha256 text,
  public_key_fingerprint_sha256 text
)
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $function$
DECLARE
  v_actor uuid := auth.uid();
  v_request public.issuer_enrollment_requests%ROWTYPE;
  v_public_key_bytes bytea;
  v_nonce bytea;
  v_challenge_id uuid;
  v_expires_at timestamptz;
  v_key_fingerprint text;
BEGIN
  IF v_actor IS NULL THEN
    RAISE EXCEPTION 'Authentication is required' USING ERRCODE = '28000';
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

  SELECT * INTO v_request
  FROM public.issuer_enrollment_requests
  WHERE issuer_enrollment_requests.request_id = p_request_id
  FOR UPDATE;

  IF NOT FOUND THEN
    RAISE EXCEPTION 'Issuer enrollment request not found';
  END IF;
  IF v_request.requester_user_id <> v_actor THEN
    RAISE EXCEPTION 'Only the original requester may prove possession of this device key'
      USING ERRCODE = '42501';
  END IF;
  IF v_request.status NOT IN ('APPROVED_AWAITING_PROOF', 'EMERGENCY_APPROVED_AWAITING_PROOF') THEN
    RAISE EXCEPTION 'Issuer request is not approved and awaiting proof';
  END IF;
  IF v_request.decided_at < now() - interval '30 days' THEN
    RAISE EXCEPTION 'Issuer approval has expired; submit a new request';
  END IF;

  v_nonce := extensions.gen_random_bytes(32);
  v_challenge_id := gen_random_uuid();
  v_expires_at := now() + interval '120 seconds';
  v_key_fingerprint := encode(extensions.digest(v_public_key_bytes, 'sha256'), 'hex');
  IF v_request.requested_public_key_base64 IS DISTINCT FROM p_public_key_base64
     OR v_request.requested_public_key_fingerprint_sha256 IS DISTINCT FROM v_key_fingerprint THEN
    RAISE EXCEPTION 'Public key differs from the key approved with this enrollment request'
      USING ERRCODE = '42501';
  END IF;

  -- A fresh challenge invalidates all prior unconsumed challenges for this request.
  UPDATE public.issuer_enrollment_challenges
  SET consumed_at = now()
  WHERE issuer_enrollment_challenges.request_id = p_request_id
    AND consumed_at IS NULL;

  INSERT INTO public.issuer_enrollment_challenges (
    challenge_id, request_id, school_id, device_fingerprint_sha256,
    public_key_fingerprint_sha256, public_key_base64, nonce_sha256, expires_at
  ) VALUES (
    v_challenge_id, p_request_id, v_request.school_id,
    v_request.device_fingerprint_sha256, v_key_fingerprint,
    p_public_key_base64, encode(extensions.digest(v_nonce, 'sha256'), 'hex'), v_expires_at
  );

  RETURN QUERY SELECT
    v_challenge_id, encode(v_nonce, 'base64'), v_expires_at,
    p_request_id, v_request.school_id, v_request.device_fingerprint_sha256,
    v_key_fingerprint;
END;
$function$;

REVOKE ALL ON FUNCTION public.scholink_issue_issuer_enrollment_challenge(uuid, text)
  FROM PUBLIC, anon, service_role;
GRANT EXECUTE ON FUNCTION public.scholink_issue_issuer_enrollment_challenge(uuid, text)
  TO authenticated;

-- Called only by the proof-verification Edge Function using the service-role key.
-- All state transitions, replay prevention, and trusted-key insertion are atomic.
CREATE OR REPLACE FUNCTION public.scholink_complete_issuer_enrollment_proof(
  p_challenge_id uuid,
  p_request_id uuid,
  p_actor_user_id uuid,
  p_nonce_sha256 text,
  p_key_id text,
  p_public_key_base64 text,
  p_device_label text
)
RETURNS TABLE (key_id text, enrolled_at_ms bigint)
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $function$
DECLARE
  v_challenge public.issuer_enrollment_challenges%ROWTYPE;
  v_request public.issuer_enrollment_requests%ROWTYPE;
  v_public_key_bytes bytea;
  v_expected_key_id text;
  v_enrolled_at_ms bigint;
BEGIN
  IF current_setting('request.jwt.claim.role', true) IS DISTINCT FROM 'service_role' THEN
    RAISE EXCEPTION 'Service role required' USING ERRCODE = '42501';
  END IF;
  IF p_actor_user_id IS NULL OR p_nonce_sha256 !~ '^[0-9a-f]{64}$' THEN
    RAISE EXCEPTION 'Invalid proof completion arguments';
  END IF;
  IF p_key_id !~ '^[0-9a-f]{16}$' THEN
    RAISE EXCEPTION 'Invalid issuer key identifier';
  END IF;

  SELECT * INTO v_challenge
  FROM public.issuer_enrollment_challenges
  WHERE issuer_enrollment_challenges.challenge_id = p_challenge_id
    AND issuer_enrollment_challenges.request_id = p_request_id
  FOR UPDATE;

  IF NOT FOUND THEN
    RAISE EXCEPTION 'Challenge not found' USING ERRCODE = 'P0002';
  END IF;
  IF v_challenge.consumed_at IS NOT NULL THEN
    RAISE EXCEPTION 'Challenge has already been consumed' USING ERRCODE = '23505';
  END IF;
  IF v_challenge.expires_at <= now() THEN
    RAISE EXCEPTION 'Challenge has expired' USING ERRCODE = '22023';
  END IF;
  IF v_challenge.nonce_sha256 <> p_nonce_sha256 THEN
    RAISE EXCEPTION 'Challenge nonce hash mismatch' USING ERRCODE = '22023';
  END IF;
  IF v_challenge.public_key_base64 <> p_public_key_base64 THEN
    RAISE EXCEPTION 'Public key does not match the challenged key' USING ERRCODE = '22023';
  END IF;

  SELECT * INTO v_request
  FROM public.issuer_enrollment_requests
  WHERE issuer_enrollment_requests.request_id = p_request_id
  FOR UPDATE;

  IF NOT FOUND OR v_request.requester_user_id <> p_actor_user_id THEN
    RAISE EXCEPTION 'Requester does not match enrollment request' USING ERRCODE = '42501';
  END IF;
  IF v_request.school_id <> v_challenge.school_id
     OR v_request.device_fingerprint_sha256 <> v_challenge.device_fingerprint_sha256 THEN
    RAISE EXCEPTION 'Challenge binding no longer matches enrollment request';
  END IF;
  IF v_request.status NOT IN ('APPROVED_AWAITING_PROOF', 'EMERGENCY_APPROVED_AWAITING_PROOF') THEN
    RAISE EXCEPTION 'Enrollment request is no longer awaiting proof';
  END IF;

  v_public_key_bytes := decode(p_public_key_base64, 'base64');
  IF encode(digest(v_public_key_bytes, 'sha256'), 'hex') <> v_challenge.public_key_fingerprint_sha256 THEN
    RAISE EXCEPTION 'Public key fingerprint mismatch';
  END IF;
  v_expected_key_id := substr(encode(digest(v_public_key_bytes, 'sha256'), 'hex'), 1, 16);
  IF p_key_id <> v_expected_key_id THEN
    RAISE EXCEPTION 'Issuer key identifier does not match public key';
  END IF;

  -- A key id already present for this school cannot be silently reactivated/replaced.
  IF EXISTS (
    SELECT 1 FROM public.trusted_issuers
    WHERE school_id = v_request.school_id AND key_id = p_key_id
  ) THEN
    RAISE EXCEPTION 'Issuer key already exists; key rotation requires a separate workflow'
      USING ERRCODE = '23505';
  END IF;

  v_enrolled_at_ms := floor(extract(epoch FROM clock_timestamp()) * 1000)::bigint;

  UPDATE public.issuer_enrollment_challenges
  SET consumed_at = clock_timestamp()
  WHERE issuer_enrollment_challenges.challenge_id = p_challenge_id
    AND consumed_at IS NULL;

  IF NOT FOUND THEN
    RAISE EXCEPTION 'Challenge replay detected' USING ERRCODE = '23505';
  END IF;

  -- Preserve the authenticated requester as the actor in the existing trusted_issuer_events trigger.
  PERFORM set_config('request.jwt.claim.sub', p_actor_user_id::text, true);

  INSERT INTO public.trusted_issuers (
    school_id, key_id, public_key_base64, label, enrolled_at_ms, is_revoked
  ) VALUES (
    v_request.school_id, p_key_id, p_public_key_base64,
    left(coalesce(nullif(btrim(p_device_label), ''), 'Scholink Authoritative Issuer'), 120),
    v_enrolled_at_ms, false
  );

  UPDATE public.issuer_enrollment_requests
  SET status = 'ENROLLED',
      proof_verified_at = clock_timestamp(),
      enrolled_key_id = p_key_id
  WHERE issuer_enrollment_requests.request_id = p_request_id;

  INSERT INTO public.issuer_enrollment_request_events (
    request_id, school_id, event_type, actor_user_id, actor_role, metadata
  ) VALUES (
    p_request_id, v_request.school_id, 'PROOF_VERIFIED', p_actor_user_id,
    v_request.requester_role,
    jsonb_build_object('key_id', p_key_id, 'public_key_fingerprint_sha256',
                       v_challenge.public_key_fingerprint_sha256)
  );

  INSERT INTO public.issuer_enrollment_request_events (
    request_id, school_id, event_type, actor_user_id, actor_role, metadata
  ) VALUES (
    p_request_id, v_request.school_id, 'ENROLLED', p_actor_user_id,
    v_request.requester_role,
    jsonb_build_object('key_id', p_key_id, 'enrolled_at_ms', v_enrolled_at_ms)
  );

  RETURN QUERY SELECT p_key_id, v_enrolled_at_ms;
END;
$function$;

REVOKE ALL ON FUNCTION public.scholink_complete_issuer_enrollment_proof(
  uuid, uuid, uuid, text, text, text, text
) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.scholink_complete_issuer_enrollment_proof(
  uuid, uuid, uuid, text, text, text, text
) TO service_role;

COMMENT ON TABLE public.issuer_enrollment_challenges IS
  'One-time, 120-second issuer proof-of-possession challenges bound to request, school, device and public-key fingerprint.';
COMMENT ON FUNCTION public.scholink_complete_issuer_enrollment_proof(
  uuid, uuid, uuid, text, text, text, text
) IS
  'Service-role-only atomic proof completion. The Edge Function must authenticate the user and verify the ECDSA P-256 signature before calling.';
);

-- Replace the earlier three-argument request RPC. Approval must bind to the
-- exact public key generated on the requesting device, not a key supplied later.
DROP FUNCTION public.scholink_request_issuer_enrollment(text, text, text);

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
  IF p_device_fingerprint_sha256 !~ '^[0-9a-fA-F]{64}
  ON public.issuer_enrollment_challenges(request_id, created_at DESC);
CREATE INDEX issuer_enrollment_challenges_expiry_idx
  ON public.issuer_enrollment_challenges(expires_at)
  WHERE consumed_at IS NULL;

ALTER TABLE public.issuer_enrollment_challenges ENABLE ROW LEVEL SECURITY;
REVOKE ALL ON public.issuer_enrollment_challenges FROM PUBLIC, anon, authenticated, service_role;

CREATE OR REPLACE FUNCTION public.scholink_issue_issuer_enrollment_challenge(
  p_request_id uuid,
  p_public_key_base64 text
)
RETURNS TABLE (
  challenge_id uuid,
  nonce_base64 text,
  expires_at timestamptz,
  request_id uuid,
  school_id text,
  device_fingerprint_sha256 text,
  public_key_fingerprint_sha256 text
)
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $function$
DECLARE
  v_actor uuid := auth.uid();
  v_request public.issuer_enrollment_requests%ROWTYPE;
  v_public_key_bytes bytea;
  v_nonce bytea;
  v_challenge_id uuid;
  v_expires_at timestamptz;
  v_key_fingerprint text;
BEGIN
  IF v_actor IS NULL THEN
    RAISE EXCEPTION 'Authentication is required' USING ERRCODE = '28000';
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

  SELECT * INTO v_request
  FROM public.issuer_enrollment_requests
  WHERE issuer_enrollment_requests.request_id = p_request_id
  FOR UPDATE;

  IF NOT FOUND THEN
    RAISE EXCEPTION 'Issuer enrollment request not found';
  END IF;
  IF v_request.requester_user_id <> v_actor THEN
    RAISE EXCEPTION 'Only the original requester may prove possession of this device key'
      USING ERRCODE = '42501';
  END IF;
  IF v_request.status NOT IN ('APPROVED_AWAITING_PROOF', 'EMERGENCY_APPROVED_AWAITING_PROOF') THEN
    RAISE EXCEPTION 'Issuer request is not approved and awaiting proof';
  END IF;
  IF v_request.decided_at < now() - interval '30 days' THEN
    RAISE EXCEPTION 'Issuer approval has expired; submit a new request';
  END IF;

  v_nonce := extensions.gen_random_bytes(32);
  v_challenge_id := gen_random_uuid();
  v_expires_at := now() + interval '120 seconds';
  v_key_fingerprint := encode(extensions.digest(v_public_key_bytes, 'sha256'), 'hex');

  -- A fresh challenge invalidates all prior unconsumed challenges for this request.
  UPDATE public.issuer_enrollment_challenges
  SET consumed_at = now()
  WHERE issuer_enrollment_challenges.request_id = p_request_id
    AND consumed_at IS NULL;

  INSERT INTO public.issuer_enrollment_challenges (
    challenge_id, request_id, school_id, device_fingerprint_sha256,
    public_key_fingerprint_sha256, public_key_base64, nonce_sha256, expires_at
  ) VALUES (
    v_challenge_id, p_request_id, v_request.school_id,
    v_request.device_fingerprint_sha256, v_key_fingerprint,
    p_public_key_base64, encode(extensions.digest(v_nonce, 'sha256'), 'hex'), v_expires_at
  );

  RETURN QUERY SELECT
    v_challenge_id, encode(v_nonce, 'base64'), v_expires_at,
    p_request_id, v_request.school_id, v_request.device_fingerprint_sha256,
    v_key_fingerprint;
END;
$function$;

REVOKE ALL ON FUNCTION public.scholink_issue_issuer_enrollment_challenge(uuid, text)
  FROM PUBLIC, anon, service_role;
GRANT EXECUTE ON FUNCTION public.scholink_issue_issuer_enrollment_challenge(uuid, text)
  TO authenticated;

-- Called only by the proof-verification Edge Function using the service-role key.
-- All state transitions, replay prevention, and trusted-key insertion are atomic.
CREATE OR REPLACE FUNCTION public.scholink_complete_issuer_enrollment_proof(
  p_challenge_id uuid,
  p_request_id uuid,
  p_actor_user_id uuid,
  p_nonce_sha256 text,
  p_key_id text,
  p_public_key_base64 text,
  p_device_label text
)
RETURNS TABLE (key_id text, enrolled_at_ms bigint)
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $function$
DECLARE
  v_challenge public.issuer_enrollment_challenges%ROWTYPE;
  v_request public.issuer_enrollment_requests%ROWTYPE;
  v_public_key_bytes bytea;
  v_expected_key_id text;
  v_enrolled_at_ms bigint;
BEGIN
  IF current_setting('request.jwt.claim.role', true) IS DISTINCT FROM 'service_role' THEN
    RAISE EXCEPTION 'Service role required' USING ERRCODE = '42501';
  END IF;
  IF p_actor_user_id IS NULL OR p_nonce_sha256 !~ '^[0-9a-f]{64}$' THEN
    RAISE EXCEPTION 'Invalid proof completion arguments';
  END IF;
  IF p_key_id !~ '^[0-9a-f]{16}$' THEN
    RAISE EXCEPTION 'Invalid issuer key identifier';
  END IF;

  SELECT * INTO v_challenge
  FROM public.issuer_enrollment_challenges
  WHERE issuer_enrollment_challenges.challenge_id = p_challenge_id
    AND issuer_enrollment_challenges.request_id = p_request_id
  FOR UPDATE;

  IF NOT FOUND THEN
    RAISE EXCEPTION 'Challenge not found' USING ERRCODE = 'P0002';
  END IF;
  IF v_challenge.consumed_at IS NOT NULL THEN
    RAISE EXCEPTION 'Challenge has already been consumed' USING ERRCODE = '23505';
  END IF;
  IF v_challenge.expires_at <= now() THEN
    RAISE EXCEPTION 'Challenge has expired' USING ERRCODE = '22023';
  END IF;
  IF v_challenge.nonce_sha256 <> p_nonce_sha256 THEN
    RAISE EXCEPTION 'Challenge nonce hash mismatch' USING ERRCODE = '22023';
  END IF;
  IF v_challenge.public_key_base64 <> p_public_key_base64 THEN
    RAISE EXCEPTION 'Public key does not match the challenged key' USING ERRCODE = '22023';
  END IF;

  SELECT * INTO v_request
  FROM public.issuer_enrollment_requests
  WHERE issuer_enrollment_requests.request_id = p_request_id
  FOR UPDATE;

  IF NOT FOUND OR v_request.requester_user_id <> p_actor_user_id THEN
    RAISE EXCEPTION 'Requester does not match enrollment request' USING ERRCODE = '42501';
  END IF;
  IF v_request.school_id <> v_challenge.school_id
     OR v_request.device_fingerprint_sha256 <> v_challenge.device_fingerprint_sha256 THEN
    RAISE EXCEPTION 'Challenge binding no longer matches enrollment request';
  END IF;
  IF v_request.status NOT IN ('APPROVED_AWAITING_PROOF', 'EMERGENCY_APPROVED_AWAITING_PROOF') THEN
    RAISE EXCEPTION 'Enrollment request is no longer awaiting proof';
  END IF;

  v_public_key_bytes := decode(p_public_key_base64, 'base64');
  IF encode(digest(v_public_key_bytes, 'sha256'), 'hex') <> v_challenge.public_key_fingerprint_sha256 THEN
    RAISE EXCEPTION 'Public key fingerprint mismatch';
  END IF;
  v_expected_key_id := substr(encode(digest(v_public_key_bytes, 'sha256'), 'hex'), 1, 16);
  IF p_key_id <> v_expected_key_id THEN
    RAISE EXCEPTION 'Issuer key identifier does not match public key';
  END IF;

  -- A key id already present for this school cannot be silently reactivated/replaced.
  IF EXISTS (
    SELECT 1 FROM public.trusted_issuers
    WHERE school_id = v_request.school_id AND key_id = p_key_id
  ) THEN
    RAISE EXCEPTION 'Issuer key already exists; key rotation requires a separate workflow'
      USING ERRCODE = '23505';
  END IF;

  v_enrolled_at_ms := floor(extract(epoch FROM clock_timestamp()) * 1000)::bigint;

  UPDATE public.issuer_enrollment_challenges
  SET consumed_at = clock_timestamp()
  WHERE issuer_enrollment_challenges.challenge_id = p_challenge_id
    AND consumed_at IS NULL;

  IF NOT FOUND THEN
    RAISE EXCEPTION 'Challenge replay detected' USING ERRCODE = '23505';
  END IF;

  -- Preserve the authenticated requester as the actor in the existing trusted_issuer_events trigger.
  PERFORM set_config('request.jwt.claim.sub', p_actor_user_id::text, true);

  INSERT INTO public.trusted_issuers (
    school_id, key_id, public_key_base64, label, enrolled_at_ms, is_revoked
  ) VALUES (
    v_request.school_id, p_key_id, p_public_key_base64,
    left(coalesce(nullif(btrim(p_device_label), ''), 'Scholink Authoritative Issuer'), 120),
    v_enrolled_at_ms, false
  );

  UPDATE public.issuer_enrollment_requests
  SET status = 'ENROLLED',
      proof_verified_at = clock_timestamp(),
      enrolled_key_id = p_key_id
  WHERE issuer_enrollment_requests.request_id = p_request_id;

  INSERT INTO public.issuer_enrollment_request_events (
    request_id, school_id, event_type, actor_user_id, actor_role, metadata
  ) VALUES (
    p_request_id, v_request.school_id, 'PROOF_VERIFIED', p_actor_user_id,
    v_request.requester_role,
    jsonb_build_object('key_id', p_key_id, 'public_key_fingerprint_sha256',
                       v_challenge.public_key_fingerprint_sha256)
  );

  INSERT INTO public.issuer_enrollment_request_events (
    request_id, school_id, event_type, actor_user_id, actor_role, metadata
  ) VALUES (
    p_request_id, v_request.school_id, 'ENROLLED', p_actor_user_id,
    v_request.requester_role,
    jsonb_build_object('key_id', p_key_id, 'enrolled_at_ms', v_enrolled_at_ms)
  );

  RETURN QUERY SELECT p_key_id, v_enrolled_at_ms;
END;
$function$;

REVOKE ALL ON FUNCTION public.scholink_complete_issuer_enrollment_proof(
  uuid, uuid, uuid, text, text, text, text
) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.scholink_complete_issuer_enrollment_proof(
  uuid, uuid, uuid, text, text, text, text
) TO service_role;

COMMENT ON TABLE public.issuer_enrollment_challenges IS
  'One-time, 120-second issuer proof-of-possession challenges bound to request, school, device and public-key fingerprint.';
COMMENT ON FUNCTION public.scholink_complete_issuer_enrollment_proof(
  uuid, uuid, uuid, text, text, text, text
) IS
  'Service-role-only atomic proof completion. The Edge Function must authenticate the user and verify the ECDSA P-256 signature before calling.';
 THEN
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
    device_fingerprint_sha256, device_label,
    requested_public_key_base64, requested_public_key_fingerprint_sha256
  ) VALUES (
    p_school_id, v_actor, v_role,
    lower(p_device_fingerprint_sha256), btrim(p_device_label),
    p_public_key_base64, v_public_key_fingerprint
  )
  RETURNING request_id INTO v_request_id;

  INSERT INTO public.issuer_enrollment_request_events (
    request_id, school_id, event_type, actor_user_id, actor_role, metadata
  ) VALUES (
    v_request_id, p_school_id, 'REQUESTED', v_actor, v_role,
    jsonb_build_object(
      'device_fingerprint_sha256', lower(p_device_fingerprint_sha256),
      'device_label', btrim(p_device_label),
      'public_key_fingerprint_sha256', v_public_key_fingerprint
    )
  );

  RETURN v_request_id;
END;
$function$;

REVOKE ALL ON FUNCTION public.scholink_request_issuer_enrollment(text, text, text, text)
  FROM PUBLIC, anon, service_role;
GRANT EXECUTE ON FUNCTION public.scholink_request_issuer_enrollment(text, text, text, text)
  TO authenticated;

CREATE INDEX issuer_enrollment_challenges_request_idx
  ON public.issuer_enrollment_challenges(request_id, created_at DESC);
CREATE INDEX issuer_enrollment_challenges_expiry_idx
  ON public.issuer_enrollment_challenges(expires_at)
  WHERE consumed_at IS NULL;

ALTER TABLE public.issuer_enrollment_challenges ENABLE ROW LEVEL SECURITY;
REVOKE ALL ON public.issuer_enrollment_challenges FROM PUBLIC, anon, authenticated, service_role;

CREATE OR REPLACE FUNCTION public.scholink_issue_issuer_enrollment_challenge(
  p_request_id uuid,
  p_public_key_base64 text
)
RETURNS TABLE (
  challenge_id uuid,
  nonce_base64 text,
  expires_at timestamptz,
  request_id uuid,
  school_id text,
  device_fingerprint_sha256 text,
  public_key_fingerprint_sha256 text
)
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $function$
DECLARE
  v_actor uuid := auth.uid();
  v_request public.issuer_enrollment_requests%ROWTYPE;
  v_public_key_bytes bytea;
  v_nonce bytea;
  v_challenge_id uuid;
  v_expires_at timestamptz;
  v_key_fingerprint text;
BEGIN
  IF v_actor IS NULL THEN
    RAISE EXCEPTION 'Authentication is required' USING ERRCODE = '28000';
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

  SELECT * INTO v_request
  FROM public.issuer_enrollment_requests
  WHERE issuer_enrollment_requests.request_id = p_request_id
  FOR UPDATE;

  IF NOT FOUND THEN
    RAISE EXCEPTION 'Issuer enrollment request not found';
  END IF;
  IF v_request.requester_user_id <> v_actor THEN
    RAISE EXCEPTION 'Only the original requester may prove possession of this device key'
      USING ERRCODE = '42501';
  END IF;
  IF v_request.status NOT IN ('APPROVED_AWAITING_PROOF', 'EMERGENCY_APPROVED_AWAITING_PROOF') THEN
    RAISE EXCEPTION 'Issuer request is not approved and awaiting proof';
  END IF;
  IF v_request.decided_at < now() - interval '30 days' THEN
    RAISE EXCEPTION 'Issuer approval has expired; submit a new request';
  END IF;

  v_nonce := extensions.gen_random_bytes(32);
  v_challenge_id := gen_random_uuid();
  v_expires_at := now() + interval '120 seconds';
  v_key_fingerprint := encode(extensions.digest(v_public_key_bytes, 'sha256'), 'hex');

  -- A fresh challenge invalidates all prior unconsumed challenges for this request.
  UPDATE public.issuer_enrollment_challenges
  SET consumed_at = now()
  WHERE issuer_enrollment_challenges.request_id = p_request_id
    AND consumed_at IS NULL;

  INSERT INTO public.issuer_enrollment_challenges (
    challenge_id, request_id, school_id, device_fingerprint_sha256,
    public_key_fingerprint_sha256, public_key_base64, nonce_sha256, expires_at
  ) VALUES (
    v_challenge_id, p_request_id, v_request.school_id,
    v_request.device_fingerprint_sha256, v_key_fingerprint,
    p_public_key_base64, encode(extensions.digest(v_nonce, 'sha256'), 'hex'), v_expires_at
  );

  RETURN QUERY SELECT
    v_challenge_id, encode(v_nonce, 'base64'), v_expires_at,
    p_request_id, v_request.school_id, v_request.device_fingerprint_sha256,
    v_key_fingerprint;
END;
$function$;

REVOKE ALL ON FUNCTION public.scholink_issue_issuer_enrollment_challenge(uuid, text)
  FROM PUBLIC, anon, service_role;
GRANT EXECUTE ON FUNCTION public.scholink_issue_issuer_enrollment_challenge(uuid, text)
  TO authenticated;

-- Called only by the proof-verification Edge Function using the service-role key.
-- All state transitions, replay prevention, and trusted-key insertion are atomic.
CREATE OR REPLACE FUNCTION public.scholink_complete_issuer_enrollment_proof(
  p_challenge_id uuid,
  p_request_id uuid,
  p_actor_user_id uuid,
  p_nonce_sha256 text,
  p_key_id text,
  p_public_key_base64 text,
  p_device_label text
)
RETURNS TABLE (key_id text, enrolled_at_ms bigint)
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $function$
DECLARE
  v_challenge public.issuer_enrollment_challenges%ROWTYPE;
  v_request public.issuer_enrollment_requests%ROWTYPE;
  v_public_key_bytes bytea;
  v_expected_key_id text;
  v_enrolled_at_ms bigint;
BEGIN
  IF current_setting('request.jwt.claim.role', true) IS DISTINCT FROM 'service_role' THEN
    RAISE EXCEPTION 'Service role required' USING ERRCODE = '42501';
  END IF;
  IF p_actor_user_id IS NULL OR p_nonce_sha256 !~ '^[0-9a-f]{64}$' THEN
    RAISE EXCEPTION 'Invalid proof completion arguments';
  END IF;
  IF p_key_id !~ '^[0-9a-f]{16}$' THEN
    RAISE EXCEPTION 'Invalid issuer key identifier';
  END IF;

  SELECT * INTO v_challenge
  FROM public.issuer_enrollment_challenges
  WHERE issuer_enrollment_challenges.challenge_id = p_challenge_id
    AND issuer_enrollment_challenges.request_id = p_request_id
  FOR UPDATE;

  IF NOT FOUND THEN
    RAISE EXCEPTION 'Challenge not found' USING ERRCODE = 'P0002';
  END IF;
  IF v_challenge.consumed_at IS NOT NULL THEN
    RAISE EXCEPTION 'Challenge has already been consumed' USING ERRCODE = '23505';
  END IF;
  IF v_challenge.expires_at <= now() THEN
    RAISE EXCEPTION 'Challenge has expired' USING ERRCODE = '22023';
  END IF;
  IF v_challenge.nonce_sha256 <> p_nonce_sha256 THEN
    RAISE EXCEPTION 'Challenge nonce hash mismatch' USING ERRCODE = '22023';
  END IF;
  IF v_challenge.public_key_base64 <> p_public_key_base64 THEN
    RAISE EXCEPTION 'Public key does not match the challenged key' USING ERRCODE = '22023';
  END IF;

  SELECT * INTO v_request
  FROM public.issuer_enrollment_requests
  WHERE issuer_enrollment_requests.request_id = p_request_id
  FOR UPDATE;

  IF NOT FOUND OR v_request.requester_user_id <> p_actor_user_id THEN
    RAISE EXCEPTION 'Requester does not match enrollment request' USING ERRCODE = '42501';
  END IF;
  IF v_request.school_id <> v_challenge.school_id
     OR v_request.device_fingerprint_sha256 <> v_challenge.device_fingerprint_sha256 THEN
    RAISE EXCEPTION 'Challenge binding no longer matches enrollment request';
  END IF;
  IF v_request.status NOT IN ('APPROVED_AWAITING_PROOF', 'EMERGENCY_APPROVED_AWAITING_PROOF') THEN
    RAISE EXCEPTION 'Enrollment request is no longer awaiting proof';
  END IF;

  v_public_key_bytes := decode(p_public_key_base64, 'base64');
  IF encode(digest(v_public_key_bytes, 'sha256'), 'hex') <> v_challenge.public_key_fingerprint_sha256 THEN
    RAISE EXCEPTION 'Public key fingerprint mismatch';
  END IF;
  v_expected_key_id := substr(encode(digest(v_public_key_bytes, 'sha256'), 'hex'), 1, 16);
  IF p_key_id <> v_expected_key_id THEN
    RAISE EXCEPTION 'Issuer key identifier does not match public key';
  END IF;

  -- A key id already present for this school cannot be silently reactivated/replaced.
  IF EXISTS (
    SELECT 1 FROM public.trusted_issuers
    WHERE school_id = v_request.school_id AND key_id = p_key_id
  ) THEN
    RAISE EXCEPTION 'Issuer key already exists; key rotation requires a separate workflow'
      USING ERRCODE = '23505';
  END IF;

  v_enrolled_at_ms := floor(extract(epoch FROM clock_timestamp()) * 1000)::bigint;

  UPDATE public.issuer_enrollment_challenges
  SET consumed_at = clock_timestamp()
  WHERE issuer_enrollment_challenges.challenge_id = p_challenge_id
    AND consumed_at IS NULL;

  IF NOT FOUND THEN
    RAISE EXCEPTION 'Challenge replay detected' USING ERRCODE = '23505';
  END IF;

  -- Preserve the authenticated requester as the actor in the existing trusted_issuer_events trigger.
  PERFORM set_config('request.jwt.claim.sub', p_actor_user_id::text, true);

  INSERT INTO public.trusted_issuers (
    school_id, key_id, public_key_base64, label, enrolled_at_ms, is_revoked
  ) VALUES (
    v_request.school_id, p_key_id, p_public_key_base64,
    left(coalesce(nullif(btrim(p_device_label), ''), 'Scholink Authoritative Issuer'), 120),
    v_enrolled_at_ms, false
  );

  UPDATE public.issuer_enrollment_requests
  SET status = 'ENROLLED',
      proof_verified_at = clock_timestamp(),
      enrolled_key_id = p_key_id
  WHERE issuer_enrollment_requests.request_id = p_request_id;

  INSERT INTO public.issuer_enrollment_request_events (
    request_id, school_id, event_type, actor_user_id, actor_role, metadata
  ) VALUES (
    p_request_id, v_request.school_id, 'PROOF_VERIFIED', p_actor_user_id,
    v_request.requester_role,
    jsonb_build_object('key_id', p_key_id, 'public_key_fingerprint_sha256',
                       v_challenge.public_key_fingerprint_sha256)
  );

  INSERT INTO public.issuer_enrollment_request_events (
    request_id, school_id, event_type, actor_user_id, actor_role, metadata
  ) VALUES (
    p_request_id, v_request.school_id, 'ENROLLED', p_actor_user_id,
    v_request.requester_role,
    jsonb_build_object('key_id', p_key_id, 'enrolled_at_ms', v_enrolled_at_ms)
  );

  RETURN QUERY SELECT p_key_id, v_enrolled_at_ms;
END;
$function$;

REVOKE ALL ON FUNCTION public.scholink_complete_issuer_enrollment_proof(
  uuid, uuid, uuid, text, text, text, text
) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.scholink_complete_issuer_enrollment_proof(
  uuid, uuid, uuid, text, text, text, text
) TO service_role;

COMMENT ON TABLE public.issuer_enrollment_challenges IS
  'One-time, 120-second issuer proof-of-possession challenges bound to request, school, device and public-key fingerprint.';
COMMENT ON FUNCTION public.scholink_complete_issuer_enrollment_proof(
  uuid, uuid, uuid, text, text, text, text
) IS
  'Service-role-only atomic proof completion. The Edge Function must authenticate the user and verify the ECDSA P-256 signature before calling.';
