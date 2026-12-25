-- Synthetic-only V1 direct issuer-enrollment membership tests.
-- Runs in disposable local PostgreSQL; never use against live data.
\set ON_ERROR_STOP on
BEGIN;

DO $direct_issuer_guards$
DECLARE
  v_admin_request uuid;
  v_head_request uuid;
  v_challenge uuid;
  v_key text := repeat('A', 120);
  v_status text;
  v_mode text;
BEGIN
  INSERT INTO auth.users(id)
  VALUES
    ('00000000-0000-0000-0000-000000000701'),
    ('00000000-0000-0000-0000-000000000702'),
    ('00000000-0000-0000-0000-000000000703'),
    ('00000000-0000-0000-0000-000000000704')
  ON CONFLICT (id) DO NOTHING;

  INSERT INTO public.staff_memberships
    (school_id, user_id, full_name, email, role, is_active)
  VALUES
    ('ltc_school_01','00000000-0000-0000-0000-000000000701','CI Admin','ci-admin@example.invalid','ADMIN',true),
    ('ltc_school_01','00000000-0000-0000-0000-000000000702','CI Head Teacher','ci-head@example.invalid','HEAD_TEACHER',true),
    ('ltc_school_01','00000000-0000-0000-0000-000000000703','CI Gate Officer','ci-gate@example.invalid','GATE_OFFICER',true),
    ('ltc_school_01','00000000-0000-0000-0000-000000000704','CI Meal Staff','ci-meals@example.invalid','MEAL_STAFF',true)
  ON CONFLICT (school_id,user_id) DO UPDATE
  SET full_name=EXCLUDED.full_name, email=EXCLUDED.email,
      role=EXCLUDED.role, is_active=true;

  -- Admin and Head Teacher can directly request enrollment; proof-of-possession
  -- is still mandatory before the trusted_issuers row is created.
  PERFORM set_config('request.jwt.claim.sub','00000000-0000-0000-0000-000000000701',true);
  v_admin_request := public.scholink_request_issuer_enrollment(
    'ltc_school_01', repeat('a',64), 'CI direct Admin issuer', v_key
  );
  SELECT status, approval_mode INTO v_status, v_mode
  FROM public.issuer_enrollment_requests WHERE request_id=v_admin_request;
  IF v_status <> 'APPROVED_AWAITING_PROOF' OR v_mode <> 'SELF_ENROLLMENT_V1' THEN
    RAISE EXCEPTION 'Admin direct enrollment did not enter proof-of-possession state';
  END IF;
  IF NOT EXISTS (
    SELECT 1 FROM public.issuer_enrollment_requests
    WHERE request_id=v_admin_request
      AND requester_user_id=approver_user_id
      AND requester_role=approver_role
  ) THEN
    RAISE EXCEPTION 'Direct enrollment audit attribution is incomplete';
  END IF;
  IF (SELECT count(*) FROM public.issuer_enrollment_request_events
      WHERE request_id=v_admin_request AND event_type IN ('REQUESTED','APPROVED')) <> 2 THEN
    RAISE EXCEPTION 'Direct enrollment did not write both request and approval audit events';
  END IF;

  PERFORM set_config('request.jwt.claim.sub','00000000-0000-0000-0000-000000000702',true);
  v_head_request := public.scholink_request_issuer_enrollment(
    'ltc_school_01', repeat('b',64), 'CI direct Head Teacher issuer', repeat('B',120)
  );
  IF (SELECT status FROM public.issuer_enrollment_requests WHERE request_id=v_head_request) <> 'APPROVED_AWAITING_PROOF' THEN
    RAISE EXCEPTION 'Head Teacher direct enrollment did not enter proof-of-possession state';
  END IF;

  -- Gate and Meals staff must never create issuer enrollment requests.
  PERFORM set_config('request.jwt.claim.sub','00000000-0000-0000-0000-000000000703',true);
  BEGIN
    PERFORM public.scholink_request_issuer_enrollment(
      'ltc_school_01', repeat('c',64), 'Forbidden Gate issuer', repeat('C',120)
    );
    RAISE EXCEPTION 'Gate Officer unexpectedly created an issuer request';
  EXCEPTION WHEN insufficient_privilege THEN NULL;
  END;

  PERFORM set_config('request.jwt.claim.sub','00000000-0000-0000-0000-000000000704',true);
  BEGIN
    PERFORM public.scholink_request_issuer_enrollment(
      'ltc_school_01', repeat('d',64), 'Forbidden Meals issuer', repeat('D',120)
    );
    RAISE EXCEPTION 'Meals Staff unexpectedly created an issuer request';
  EXCEPTION WHEN insufficient_privilege THEN NULL;
  END;

  -- A revoked leadership membership cannot issue a challenge for an old request.
  PERFORM set_config('request.jwt.claim.sub','00000000-0000-0000-0000-000000000701',true);
  UPDATE public.staff_memberships SET is_active=false
  WHERE school_id='ltc_school_01' AND user_id='00000000-0000-0000-0000-000000000701';
  BEGIN
    PERFORM public.scholink_issue_issuer_enrollment_challenge(v_admin_request,v_key);
    RAISE EXCEPTION 'Revoked Admin membership issued an issuer challenge';
  EXCEPTION WHEN insufficient_privilege THEN NULL;
  END;
  UPDATE public.staff_memberships SET is_active=true
  WHERE school_id='ltc_school_01' AND user_id='00000000-0000-0000-0000-000000000701';

  SELECT challenge_id INTO v_challenge
  FROM public.scholink_issue_issuer_enrollment_challenge(v_admin_request,v_key);
  IF v_challenge IS NULL THEN
    RAISE EXCEPTION 'Active Admin could not obtain the proof-of-possession challenge';
  END IF;

  -- An inactive school cannot start another enrollment.
  UPDATE public.schools SET is_active=false WHERE id='ltc_school_01';
  BEGIN
    PERFORM public.scholink_request_issuer_enrollment(
      'ltc_school_01', repeat('e',64), 'Inactive school issuer', repeat('E',120)
    );
    RAISE EXCEPTION 'Inactive school unexpectedly enrolled an issuer';
  EXCEPTION WHEN insufficient_privilege THEN NULL;
  END;
  UPDATE public.schools SET is_active=true WHERE id='ltc_school_01';

  IF to_regprocedure('public.scholink_decide_issuer_enrollment(uuid,text,text)') IS NOT NULL
     OR to_regprocedure('public.scholink_emergency_approve_issuer_enrollment(uuid,text)') IS NOT NULL THEN
    RAISE EXCEPTION 'Retired issuer approval RPCs are still exposed';
  END IF;
END
$direct_issuer_guards$;

ROLLBACK;
SELECT 'PASS: V1 direct issuer enrollment is leadership-only, membership-bound, and proof-gated' AS result;
