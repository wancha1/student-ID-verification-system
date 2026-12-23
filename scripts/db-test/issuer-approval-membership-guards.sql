-- Synthetic-only V1 direct issuer enrollment security regression test.
-- Runs in disposable PostgreSQL CI; never use against live data.
\set ON_ERROR_STOP on

BEGIN;
DO $issuer_direct_enrollment_guards$
DECLARE
  v_admin uuid := '00000000-0000-0000-0000-000000000701';
  v_head uuid := '00000000-0000-0000-0000-000000000705';
  v_revoked uuid := '00000000-0000-0000-0000-000000000706';
  v_request_id uuid;
  v_public_key_base64 text;
  v_status text;
  v_mode text;
  v_requester uuid;
  v_approver uuid;
BEGIN
  INSERT INTO auth.users(id)
  VALUES (v_admin),(v_head),(v_revoked)
  ON CONFLICT (id) DO NOTHING;

  INSERT INTO public.staff_memberships
    (school_id,user_id,full_name,email,role,is_active)
  VALUES
    ('ltc_school_01',v_admin,'CI Admin','ci-admin@example.invalid','ADMIN',true),
    ('ltc_school_01',v_head,'CI Head Teacher','ci-head@example.invalid','HEAD_TEACHER',true),
    ('ltc_school_01',v_revoked,'CI Revoked','ci-revoked@example.invalid','HEAD_TEACHER',false)
  ON CONFLICT (school_id,user_id) DO UPDATE
  SET full_name=EXCLUDED.full_name,email=EXCLUDED.email,role=EXCLUDED.role,is_active=EXCLUDED.is_active;

  v_public_key_base64 := replace(encode(convert_to(repeat('x',80),'UTF8'),'base64'), E'\\n', '');

  PERFORM set_config('request.jwt.claim.sub',v_admin::text,true);
  v_request_id := public.scholink_request_issuer_enrollment(
    'ltc_school_01',repeat('a',64),'CI direct Admin enrollment',v_public_key_base64
  );
  SELECT status,approval_mode,requester_user_id,approver_user_id
    INTO v_status,v_mode,v_requester,v_approver
  FROM public.issuer_enrollment_requests WHERE request_id=v_request_id;
  IF v_status <> 'APPROVED_AWAITING_PROOF' OR v_mode <> 'SELF_ENROLLMENT_V1'
     OR v_requester <> v_admin OR v_approver <> v_admin THEN
    RAISE EXCEPTION 'Admin direct enrollment did not reach proof-of-possession';
  END IF;
  IF (SELECT count(*) FROM public.issuer_enrollment_request_events
      WHERE request_id=v_request_id AND event_type IN ('REQUESTED','APPROVED')) <> 2 THEN
    RAISE EXCEPTION 'Admin direct enrollment audit events are incomplete';
  END IF;

  PERFORM set_config('request.jwt.claim.sub',v_head::text,true);
  v_request_id := public.scholink_request_issuer_enrollment(
    'ltc_school_01',repeat('b',64),'CI direct Head Teacher enrollment',v_public_key_base64
  );
  SELECT status,approval_mode,requester_user_id,approver_user_id
    INTO v_status,v_mode,v_requester,v_approver
  FROM public.issuer_enrollment_requests WHERE request_id=v_request_id;
  IF v_status <> 'APPROVED_AWAITING_PROOF' OR v_mode <> 'SELF_ENROLLMENT_V1'
     OR v_requester <> v_head OR v_approver <> v_head THEN
    RAISE EXCEPTION 'Head Teacher direct enrollment did not reach proof-of-possession';
  END IF;

  PERFORM set_config('request.jwt.claim.sub',v_revoked::text,true);
  BEGIN
    PERFORM public.scholink_request_issuer_enrollment(
      'ltc_school_01',repeat('c',64),'CI revoked membership',v_public_key_base64
    );
    RAISE EXCEPTION 'Revoked staff membership was allowed to enroll an issuer';
  EXCEPTION WHEN insufficient_privilege THEN
    NULL;
  END;

  IF EXISTS (
    SELECT 1 FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace
    WHERE n.nspname='public'
      AND p.proname IN ('scholink_decide_issuer_enrollment','scholink_emergency_approve_issuer_enrollment')
  ) THEN
    RAISE EXCEPTION 'V1 must not expose issuer approval RPC endpoints';
  END IF;
END
$issuer_direct_enrollment_guards$;
ROLLBACK;

SELECT 'PASS: direct Admin/Head Teacher issuer enrollment; revoked membership denied; approval RPCs absent' AS result;
