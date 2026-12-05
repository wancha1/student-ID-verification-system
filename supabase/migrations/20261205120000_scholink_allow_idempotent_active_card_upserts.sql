-- Permit safe retries of active-card upserts without permitting revoked-card reactivation.
-- The existing update policy intentionally permits ACTIVE -> non-ACTIVE transitions only.
-- This additional policy permits ACTIVE -> ACTIVE refreshes, but its USING clause means
-- a LOST/REPLACED/DEACTIVATED row can never use it to become ACTIVE again.

DROP POLICY IF EXISTS "admins can refresh active cards without restoring revoked cards"
  ON public.cards;

CREATE POLICY "admins can refresh active cards without restoring revoked cards"
ON public.cards
FOR UPDATE
TO authenticated
USING (
  private.is_active_staff(school_id, ARRAY['ADMIN']::text[])
  AND status = 'ACTIVE'
)
WITH CHECK (
  private.is_active_staff(school_id, ARRAY['ADMIN']::text[])
  AND status = 'ACTIVE'
);
