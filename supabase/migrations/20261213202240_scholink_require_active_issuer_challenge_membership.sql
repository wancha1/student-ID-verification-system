-- A challenge may only be issued by the active leadership member who
-- owns the approved enrollment request. This remains enforced at the table
-- boundary even if the public RPC is called through another client path.

CREATE OR REPLACE FUNCTION private.require_active_issuer_requester_for_challenge()
RETURNS trigger
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $function$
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
$function$;

DROP TRIGGER IF EXISTS issuer_challenge_requires_active_requester
  ON public.issuer_enrollment_challenges;

CREATE TRIGGER issuer_challenge_requires_active_requester
BEFORE INSERT ON public.issuer_enrollment_challenges
FOR EACH ROW
EXECUTE FUNCTION private.require_active_issuer_requester_for_challenge();

COMMENT ON FUNCTION private.require_active_issuer_requester_for_challenge() IS
  'Rejects issuer challenges unless the authenticated requester still has active Admin or Head Teacher membership for the request school.';
