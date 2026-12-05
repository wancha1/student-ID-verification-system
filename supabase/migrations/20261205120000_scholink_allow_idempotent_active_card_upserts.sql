-- Permit safe retries of active-card upserts without permitting revoked-card reactivation.
-- PostgreSQL combines permissive policies with OR across USING expressions and separately
-- across WITH CHECK expressions. Therefore the old update policy must also restrict USING
-- to rows that are currently ACTIVE; a second permissive policy alone cannot safely pair
-- its USING and WITH CHECK conditions with the older policy.

DROP POLICY IF EXISTS "admins can update cards without restoring revoked cards"
  ON public.cards;
DROP POLICY IF EXISTS "admins can refresh active cards without restoring revoked cards"
  ON public.cards;

CREATE POLICY "admins can update active cards without restoring revoked cards"
ON public.cards
FOR UPDATE
TO authenticated
USING (
  private.is_active_staff(school_id, ARRAY['ADMIN']::text[])
  AND status = 'ACTIVE'
)
WITH CHECK (
  private.is_active_staff(school_id, ARRAY['ADMIN']::text[])
);
