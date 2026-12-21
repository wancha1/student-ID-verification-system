-- Scholink V1: retire issuer cross-role and emergency approval endpoints.
-- Direct enrollment still requires active school membership and device proof-of-possession.
-- Historical request/event rows and trusted-issuer lifecycle audit are retained.

DROP FUNCTION IF EXISTS public.scholink_decide_issuer_enrollment(uuid, text, text);
DROP FUNCTION IF EXISTS public.scholink_emergency_approve_issuer_enrollment(uuid, text);

COMMENT ON TABLE public.issuer_enrollment_request_events IS
  'Append-only historical issuer enrollment events. V1 uses direct self-enrollment with mandatory cryptographic proof-of-possession; cross-role approval endpoints are retired.';
