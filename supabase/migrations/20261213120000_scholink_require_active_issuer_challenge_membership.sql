-- A previously approved issuer request must not remain usable after its requester
-- loses active school leadership membership. Enforce this at challenge creation,
-- including calls made through SECURITY DEFINER RPCs.
CREATE OR REPLACE FUNCTION private.require_active_issuer_requester_for_challenge()
RETURNS trigger
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
DECLARE
  v_requester uuid;
BEGIN
  SELECT r.requester_user_id
    INTO v_requester
  FROM public.issuer_enrollment_requests r
  WHERE r.request_id = NEW.request_id
    AND r.school_id = NEW.school_id;

  IF NOT FOUND
     OR v_requester IS DISTINCT FROM auth.uid()
     OR NOT private.is_active_staff(
       NEW.school_id,
       ARRAY['ADMIN', 'HEAD_TEACHER']::text[]
     ) THEN
    RAISE EXCEPTION 'An active school Administrator or Head Teacher membership is required to issue an issuer challenge'
      USING ERRCODE = '42501';
  END IF;

  RETURN NEW;
END;
$$;

REVOKE ALL ON FUNCTION private.require_active_issuer_requester_for_challenge()
  FROM PUBLIC, anon, authenticated;

DROP TRIGGER IF EXISTS issuer_challenge_requires_active_requester
  ON public.issuer_enrollment_challenges;

CREATE TRIGGER issuer_challenge_requires_active_requester
BEFORE INSERT ON public.issuer_enrollment_challenges
FOR EACH ROW
EXECUTE FUNCTION private.require_active_issuer_requester_for_challenge();
