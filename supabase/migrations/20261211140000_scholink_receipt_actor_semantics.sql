-- Make the audit meaning explicit: the receipt actor is the authenticated
-- staff account that synchronized the offline event, not proof of who
-- physically served the meal at the time recorded on the device.
COMMENT ON COLUMN public.meal_sync_rejection_receipts.actor_user_id IS
  'Authenticated staff user who submitted this offline meal event during synchronization. This is not proof of the staff member who physically served the meal; the offline meal payload does not carry a server-verifiable serving actor.';

COMMENT ON COLUMN public.meal_sync_rejection_receipts.created_at IS
  'Server timestamp when the rejection receipt was recorded; distinct from the client-reported meal timestamp.';
