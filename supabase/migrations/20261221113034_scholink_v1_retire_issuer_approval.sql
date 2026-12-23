-- V1 removes the dual-role and emergency approval RPCs.
-- The requester must still prove possession of the exact approved public key;
-- the server rechecks active leadership membership atomically at completion.

DROP FUNCTION IF EXISTS public.scholink_decide_issuer_enrollment(uuid, text, text);
DROP FUNCTION IF EXISTS public.scholink_emergency_approve_issuer_enrollment(uuid, text);

COMMENT ON TABLE public.issuer_enrollment_requests IS
  'Issuer enrollment audit trail. V1 Admin/Head Teacher requests are immediately approved for cryptographic proof-of-possession; retired dual-role approval RPCs are not exposed.';
