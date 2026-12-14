-- Exercise the issuer challenge trigger against the focused synthetic schema.
BEGIN;

INSERT INTO public.issuer_enrollment_requests (request_id, school_id, requester_user_id)
VALUES (
  '10000000-0000-4000-8000-000000000001',
  'ltc_school_01',
  '00000000-0000-4000-8000-000000000002'
);

SELECT set_config('request.jwt.claim.sub', '00000000-0000-4000-8000-000000000002', true);
SELECT set_config('test.staff_authorized', 'true', true);
SELECT set_config('test.staff_school_id', 'ltc_school_01', true);
SELECT set_config('test.staff_role', 'ADMIN', true);

-- Active original requester is allowed to create a challenge.
INSERT INTO public.issuer_enrollment_challenges (request_id, school_id)
VALUES (
  '10000000-0000-4000-8000-000000000001',
  'ltc_school_01'
);

-- A requester who has lost active membership must be rejected.
SELECT set_config('test.staff_authorized', 'false', true);
DO $$
BEGIN
  BEGIN
    INSERT INTO public.issuer_enrollment_challenges (request_id, school_id)
    VALUES (
      '10000000-0000-4000-8000-000000000001',
      'ltc_school_01'
    );
    RAISE EXCEPTION 'Inactive requester unexpectedly created an issuer challenge';
  EXCEPTION WHEN insufficient_privilege THEN
    NULL;
  END;
END;
$$;

-- A different authenticated user must not create a challenge for the request.
SELECT set_config('test.staff_authorized', 'true', true);
SELECT set_config('request.jwt.claim.sub', '00000000-0000-4000-8000-000000000003', true);
DO $$
BEGIN
  BEGIN
    INSERT INTO public.issuer_enrollment_challenges (request_id, school_id)
    VALUES (
      '10000000-0000-4000-8000-000000000001',
      'ltc_school_01'
    );
    RAISE EXCEPTION 'Non-requester unexpectedly created an issuer challenge';
  EXCEPTION WHEN insufficient_privilege THEN
    NULL;
  END;
END;
$$;

ROLLBACK;
