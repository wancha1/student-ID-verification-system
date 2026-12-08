-- Permit safe retries of both active-card updates and already-applied revocations.
-- PostgreSQL combines permissive RLS policies with OR across USING and WITH CHECK
-- expressions separately. Keep administrator scope in RLS and enforce the monotonic
-- card lifecycle in a trigger so retries of REPLACED/LOST/DEACTIVATED rows remain safe.

DROP POLICY IF EXISTS "admins can update cards without restoring revoked cards"
  ON public.cards;
DROP POLICY IF EXISTS "admins can refresh active cards without restoring revoked cards"
  ON public.cards;
DROP POLICY IF EXISTS "admins can update active cards without restoring revoked cards"
  ON public.cards;

CREATE POLICY "admins can update school cards"
ON public.cards
FOR UPDATE
TO authenticated
USING (private.is_active_staff(school_id, ARRAY['ADMIN']::text[]))
WITH CHECK (private.is_active_staff(school_id, ARRAY['ADMIN']::text[]));

CREATE OR REPLACE FUNCTION private.prevent_card_reactivation()
RETURNS trigger
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $function$
BEGIN
  IF OLD.status <> 'ACTIVE' AND NEW.status = 'ACTIVE' THEN
    RAISE EXCEPTION 'A revoked card cannot be reactivated; issue a new card instead.'
      USING ERRCODE = '42501';
  END IF;
  RETURN NEW;
END;
$function$;

REVOKE ALL ON FUNCTION private.prevent_card_reactivation() FROM PUBLIC, anon, authenticated;

DROP TRIGGER IF EXISTS prevent_card_reactivation ON public.cards;
CREATE TRIGGER prevent_card_reactivation
  BEFORE UPDATE OF status ON public.cards
  FOR EACH ROW
  EXECUTE FUNCTION private.prevent_card_reactivation();

COMMENT ON FUNCTION private.prevent_card_reactivation() IS
  'Enforces monotonic card lifecycle transitions while allowing idempotent retries of revoked card state.';
