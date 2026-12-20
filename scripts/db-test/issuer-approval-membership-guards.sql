-- Synthetic-only regression test for issuer approval membership/school guards.
-- Runs in the disposable PostgreSQL CI database; never use against live data.
\set ON_ERROR_STOP on

BEGIN;
DO $issuer_approval_membership_guards$
DECLARE
  v_request_id uuid;
  v_emergency_request_id uuid;
  v_direct_request_id uuid;
  v_public_key_base64 text;
  v_status text;
BEGIN
  INSERT INTO auth.users(id)
  VALUES
    ('00000000-0000-0000-0000-000000000701'),
    ('00000000-0000-0000-0000-000000000705')
  ON CONFLICT (id) DO NOTHING;

  INSERT INTO public.staff_memberships
    (school_id, user_id, full_name, email, role, is_active)
  VALUES
    ('ltc_school_01','00000000-0000-0000-0000-000000000701','CI Admin','ci-admin@example.invalid','ADMIN',true),
    ('ltc_school_01','00000000-0000-0000-0000-000000000705','CI Head Teacher','ci-head@example.invalid','HEAD_TEACHER',true)
  ON CONFLICT (school_id,user_id) DO UPDATE
  SET full_name=EXCLUDED.full_name, email=EXCLUDED.email, role=EXCLUDED.role, is_active=true;

  -- Insert a pending request directly: this isolates the decision RPC under test.
  INSERT INTO public.issuer_enrollment_requests (
    school_id, requester_user_id, requester_role,
    device_fingerprint_sha256, device_label
  ) VALUES (
    'ltc_school_01',
    '00000000-0000-0000-0000-000000000705',
    'HEAD_TEACHER',
    repeat('a',64),
    'CI approval membership guard test'
  ) RETURNING request_id INTO v_request_id;

  INSERT INTO public.issuer_enrollment_request_events (
    request_id, school_id, event_type, actor_user_id, actor_role
  ) VALUES (
    v_request_id, 'ltc_school_01', 'REQUESTED',
    '00000000-0000-0000-0000-000000000705', 'HEAD_TEACHER'
  );

  -- A requester whose leadership membership is revoked cannot be approved.
  UPDATE public.staff_memberships SET is_active=false
  WHERE school_id='ltc_school_01' AND user_id='00000000-0000-0000-0000-000000000705';
  PERFORM set_config('request.jwt.claim.sub','00000000-0000-0000-0000-000000000701',true);
  BEGIN
    PERFORM public.scholink_decide_issuer_enrollment(v_request_id,'APPROVE',NULL);
    RAISE EXCEPTION 'Approval succeeded after requester membership was revoked';
  EXCEPTION WHEN insufficient_privilege THEN
    NULL;
  END;
  SELECT status INTO v_status FROM public.issuer_enrollment_requests WHERE request_id=v_request_id;
  IF v_status <> 'PENDING' THEN
    RAISE EXCEPTION 'Rejected requester-membership probe changed request state';
  END IF;

  UPDATE public.staff_memberships SET is_active=true
  WHERE school_id='ltc_school_01' AND user_id='00000000-0000-0000-0000-000000000705';

  -- An inactive approver cannot decide even when the requester remains active.
  UPDATE public.staff_memberships SET is_active=false
  WHERE school_id='ltc_school_01' AND user_id='00000000-0000-0000-0000-000000000701';
  BEGIN
    PERFORM public.scholink_decide_issuer_enrollment(v_request_id,'APPROVE',NULL);
    RAISE EXCEPTION 'Approval succeeded with inactive approver membership';
  EXCEPTION WHEN insufficient_privilege THEN
    NULL;
  END;
  SELECT status INTO v_status FROM public.issuer_enrollment_requests WHERE request_id=v_request_id;
  IF v_status <> 'PENDING' THEN
    RAISE EXCEPTION 'Rejected approver-membership probe changed request state';
  END IF;

  UPDATE public.staff_memberships SET is_active=true
  WHERE school_id='ltc_school_01' AND user_id='00000000-0000-0000-0000-000000000701';

  -- A school disabled during the request lifetime cannot approve the request.
  UPDATE public.schools SET is_active=false WHERE id='ltc_school_01';
  BEGIN
    PERFORM public.scholink_decide_issuer_enrollment(v_request_id,'APPROVE',NULL);
    RAISE EXCEPTION 'Approval succeeded while school was inactive';
  EXCEPTION WHEN insufficient_privilege THEN
    NULL;
  END;
  SELECT status INTO v_status FROM public.issuer_enrollment_requests WHERE request_id=v_request_id;
  IF v_status <> 'PENDING' THEN
    RAISE EXCEPTION 'Rejected inactive-school probe changed request state';
  END IF;

  -- Exercise the emergency single-Admin path with its intentional self-approval exception.
  UPDATE public.schools SET is_active=true WHERE id='ltc_school_01';
  PERFORM set_config('request.jwt.claim.sub','00000000-0000-0000-0000-000000000701',true);
  INSERT INTO public.issuer_enrollment_requests (
    school_id, requester_user_id, requester_role,
    device_fingerprint_sha256, device_label
  ) VALUES (
    'ltc_school_01',
    '00000000-0000-0000-0000-000000000701',
    'ADMIN',
    repeat('b',64),
    'CI emergency approval guard test'
  ) RETURNING request_id INTO v_emergency_request_id;

  INSERT INTO public.issuer_enrollment_request_events (
    request_id, school_id, event_type, actor_user_id, actor_role
  ) VALUES (
    v_emergency_request_id, 'ltc_school_01', 'REQUESTED',
    '00000000-0000-0000-0000-000000000701', 'ADMIN'
  );

  UPDATE public.schools SET is_active=false WHERE id='ltc_school_01';
  BEGIN
    PERFORM public.scholink_emergency_approve_issuer_enrollment(
      v_emergency_request_id,'CI emergency approval guard reason of sufficient length'
    );
    RAISE EXCEPTION 'Emergency approval succeeded while school was inactive';
  EXCEPTION WHEN insufficient_privilege THEN
    NULL;
  END;
  SELECT status INTO v_status FROM public.issuer_enrollment_requests WHERE request_id=v_emergency_request_id;
  IF v_status <> 'PENDING' THEN
    RAISE EXCEPTION 'Rejected emergency inactive-school probe changed request state';
  END IF;

  UPDATE public.schools SET is_active=true WHERE id='ltc_school_01';
  UPDATE public.staff_memberships SET is_active=false
  WHERE school_id='ltc_school_01' AND user_id='00000000-0000-0000-0000-000000000701';
  BEGIN
    PERFORM public.scholink_emergency_approve_issuer_enrollment(
      v_emergency_request_id,'CI emergency approval guard reason of sufficient length'
    );
    RAISE EXCEPTION 'Emergency approval succeeded with inactive Admin membership';
  EXCEPTION WHEN insufficient_privilege THEN
    NULL;
  END;
  SELECT status INTO v_status FROM public.issuer_enrollment_requests WHERE request_id=v_emergency_request_id;
  IF v_status <> 'PENDING' THEN
    RAISE EXCEPTION 'Rejected emergency inactive-membership probe changed request state';
  END IF;

  UPDATE public.staff_memberships SET is_active=true
  WHERE school_id='ltc_school_01' AND user_id='00000000-0000-0000-0000-000000000701';
  PERFORM public.scholink_emergency_approve_issuer_enrollment(
    v_emergency_request_id,'CI emergency approval guard reason of sufficient length'
  );
  SELECT status INTO v_status FROM public.issuer_enrollment_requests WHERE request_id=v_emergency_request_id;
  IF v_status <> 'EMERGENCY_APPROVED_AWAITING_PROOF' THEN
    RAISE EXCEPTION 'Valid emergency approval did not reach awaiting-proof state';
  END IF;

  -- V1 direct enrollment: both leadership roles may enroll without cross-role approval.
  -- The server still requires active membership and a public key; the later proof
  -- endpoint must verify possession of the matching private key before trust is granted.
  v_public_key_base64 := replace(encode(convert_to(repeat('x',80),'UTF8'),'base64'), E'\\n', '');
  v_direct_request_id := public.scholink_request_issuer_enrollment(
    'ltc_school_01',
    repeat('c',64),
    'CI direct issuer enrollment test',
    v_public_key_base64
  );
  SELECT status INTO v_status
  FROM public.issuer_enrollment_requests
  WHERE request_id = v_direct_request_id
    AND requester_user_id = '00000000-0000-0000-0000-000000000701'
    AND approver_user_id = requester_user_id
    AND approval_mode = 'SELF_ENROLLMENT_V1'
    AND requester_role = 'ADMIN'
    AND approver_role = 'ADMIN';
  IF v_status <> 'APPROVED_AWAITING_PROOF' THEN
    RAISE EXCEPTION 'V1 direct Admin enrollment did not proceed directly to proof-of-possession';
  END IF;
  IF NOT EXISTS (
    SELECT 1 FROM public.issuer_enrollment_request_events
    WHERE request_id = v_direct_request_id AND event_type = 'APPROVED'
      AND actor_user_id = '00000000-0000-0000-0000-000000000701'
  ) THEN
    RAISE EXCEPTION 'V1 direct enrollment approval audit event is missing';
  END IF;

  PERFORM set_config('request.jwt.claim.sub','00000000-0000-0000-0000-000000000705',true);
  v_direct_request_id := public.scholink_request_issuer_enrollment(
    'ltc_school_01',
    repeat('d',64),
    'CI direct Head Teacher issuer enrollment test',
    v_public_key_base64
  );
  SELECT status INTO v_status
  FROM public.issuer_enrollment_requests
  WHERE request_id = v_direct_request_id
    AND requester_user_id = '00000000-0000-0000-0000-000000000705'
    AND approver_user_id = requester_user_id
    AND approval_mode = 'SELF_ENROLLMENT_V1'
    AND requester_role = 'HEAD_TEACHER'
    AND approver_role = 'HEAD_TEACHER';
  IF v_status <> 'APPROVED_AWAITING_PROOF' THEN
    RAISE EXCEPTION 'V1 direct Head Teacher enrollment did not proceed directly to proof-of-possession';
  END IF;
END
$issuer_approval_membership_guards$;
ROLLBACK;

SELECT 'PASS: issuer approval rejects inactive requester, inactive approver, and inactive school' AS result;
