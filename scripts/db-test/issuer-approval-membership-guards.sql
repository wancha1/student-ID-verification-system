-- Synthetic-only regression test for issuer approval membership/school guards.
-- Runs in the disposable PostgreSQL CI database; never use against live data.
\set ON_ERROR_STOP on

INSERT INTO auth.users(id)
VALUES
  ('00000000-0000-0000-0000-000000000701'),
  ('00000000-0000-0000-0000-000000000705')
ON CONFLICT (id) DO NOTHING;

INSERT INTO public.staff_memberships
  (school_id, user_id, role, is_active, has_finance_access)
VALUES
  ('ltc_school_01','00000000-0000-0000-0000-000000000701','ADMIN',true,false),
  ('ltc_school_01','00000000-0000-0000-0000-000000000705','HEAD_TEACHER',true,false)
ON CONFLICT (school_id,user_id) DO UPDATE
SET role=EXCLUDED.role, is_active=true, has_finance_access=false;

BEGIN;
DO $issuer_approval_membership_guards$
DECLARE
  v_request_id uuid;
  v_public_key text := replace(encode(decode(repeat('cd',64),'hex'),'base64'), E'\n', '');
  v_status text;
BEGIN
  -- Create a genuine pending request as the Head Teacher.
  PERFORM set_config('request.jwt.claim.sub','00000000-0000-0000-0000-000000000705',true);
  v_request_id := public.scholink_request_issuer_enrollment(
    'ltc_school_01', repeat('a',64), 'CI approval membership guard test', v_public_key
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

  UPDATE public.schools SET is_active=true WHERE id='ltc_school_01';
END
$issuer_approval_membership_guards$;
ROLLBACK;

SELECT 'PASS: issuer approval rejects inactive requester, inactive approver, and inactive school' AS result;
