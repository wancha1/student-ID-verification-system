-- Recheck the requester's current school membership inside the same
-- transaction that consumes the challenge and creates the trusted issuer.
-- The Edge Function also checks membership, but this closes the TOCTOU gap
-- between that check and this service-role-only RPC.

CREATE OR REPLACE FUNCTION public.scholink_complete_issuer_enrollment_proof(
  p_challenge_id uuid,
  p_request_id uuid,
  p_actor_user_id uuid,
  p_nonce_sha256 text,
  p_key_id text,
  p_public_key_base64 text,
  p_device_label text
)
RETURNS TABLE(key_id text, enrolled_at_ms bigint)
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

  -- Do not trust the earlier Edge Function membership check alone. A staff
  -- account may be deactivated after that check but before this transaction.
  IF NOT EXISTS (
    SELECT 1
    FROM public.staff_memberships sm
    JOIN public.schools s ON s.id = sm.school_id
    WHERE sm.school_id = v_request.school_id
      AND sm.user_id = p_actor_user_id
      AND sm.is_active = true
      AND s.is_active = true
      AND sm.role IN ('ADMIN', 'HEAD_TEACHER')
  ) THEN
    RAISE EXCEPTION 'Requester no longer has active Admin or Head Teacher membership for this school'
      USING ERRCODE = '42501';
  END IF;

  IF v_request.school_id <> v_challenge.school_id
     OR v_request.device_fingerprint_sha256 <> v_challenge.device_fingerprint_sha256 THEN
    RAISE EXCEPTION 'Challenge binding no longer matches enrollment request';
  END IF;
  IF v_request.status NOT IN ('APPROVED_AWAITING_PROOF', 'EMERGENCY_APPROVED_AWAITING_PROOF') THEN
    RAISE EXCEPTION 'Enrollment request is no longer awaiting proof';
  END IF;

  v_public_key_bytes := decode(p_public_key_base64, 'base64');
  IF encode(extensions.digest(v_public_key_bytes, 'sha256'), 'hex')
       <> v_challenge.public_key_fingerprint_sha256
     OR v_request.requested_public_key_fingerprint_sha256
       <> v_challenge.public_key_fingerprint_sha256
     OR v_request.requested_public_key_base64 <> p_public_key_base64 THEN
    RAISE EXCEPTION 'Public key fingerprint mismatch';
  END IF;
  v_expected_key_id := substr(encode(extensions.digest(v_public_key_bytes, 'sha256'), 'hex'), 1, 16);
  IF p_key_id <> v_expected_key_id THEN
    RAISE EXCEPTION 'Issuer key identifier does not match public key';
  END IF;

  IF EXISTS (
    SELECT 1 FROM public.trusted_issuers
    WHERE trusted_issuers.school_id = v_request.school_id
      AND trusted_issuers.key_id = p_key_id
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

  -- The trusted_issuers lifecycle trigger uses auth.uid() for attribution.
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

REVOKE ALL ON FUNCTION public.scholink_complete_issuer_enrollment_proof(uuid, uuid, uuid, text, text, text, text)
  FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.scholink_complete_issuer_enrollment_proof(uuid, uuid, uuid, text, text, text, text)
  TO service_role;
