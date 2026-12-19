-- Scholink: server-owned revisions and private mutation receipt ledger.
-- Additive foundation only. No client write grants or RPCs are introduced here.
-- Domain mutations and receipt insertion will be added together in a later migration
-- so they can commit atomically inside one PostgreSQL transaction.

ALTER TABLE public.students
  ADD COLUMN IF NOT EXISTS server_revision bigint NOT NULL DEFAULT 1
    CHECK (server_revision > 0);

ALTER TABLE public.student_private
  ADD COLUMN IF NOT EXISTS server_revision bigint NOT NULL DEFAULT 1
    CHECK (server_revision > 0);

ALTER TABLE public.cards
  ADD COLUMN IF NOT EXISTS server_revision bigint NOT NULL DEFAULT 1
    CHECK (server_revision > 0);

ALTER TABLE public.student_finances
  ADD COLUMN IF NOT EXISTS server_revision bigint NOT NULL DEFAULT 1
    CHECK (server_revision > 0);

CREATE TABLE IF NOT EXISTS public.scholink_mutation_receipts (
  school_id text NOT NULL
    REFERENCES public.schools(id) ON DELETE RESTRICT,
  mutation_id uuid NOT NULL,
  entity_type text NOT NULL
    CHECK (entity_type IN ('STUDENT_PROFILE', 'CARD_LIFECYCLE', 'STUDENT_FINANCE')),
  entity_id text NOT NULL,
  operation_type text NOT NULL,
  payload_version integer NOT NULL CHECK (payload_version > 0),
  payload_sha256 text NOT NULL
    CHECK (payload_sha256 ~ '^[0-9a-f]{64}$'),
  actor_user_id uuid NOT NULL
    REFERENCES auth.users(id) ON DELETE RESTRICT,
  result jsonb NOT NULL,
  accepted_revision bigint CHECK (accepted_revision IS NULL OR accepted_revision > 0),
  created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
  PRIMARY KEY (school_id, mutation_id)
);

CREATE INDEX IF NOT EXISTS scholink_mutation_receipts_entity_idx
  ON public.scholink_mutation_receipts
    (school_id, entity_type, entity_id, created_at DESC);

ALTER TABLE public.scholink_mutation_receipts ENABLE ROW LEVEL SECURITY;
REVOKE ALL ON public.scholink_mutation_receipts
  FROM PUBLIC, anon, authenticated, service_role;

-- Receipts are immutable evidence. Later RPCs will read/insert them through
-- tightly scoped SECURITY DEFINER functions; no direct table access is granted.
CREATE OR REPLACE FUNCTION private.reject_scholink_mutation_receipt_mutation()
RETURNS trigger
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $function$
BEGIN
  RAISE EXCEPTION 'Scholink mutation receipts are immutable';
END;
$function$;

REVOKE ALL ON FUNCTION private.reject_scholink_mutation_receipt_mutation()
  FROM PUBLIC, anon, authenticated, service_role;

DROP TRIGGER IF EXISTS scholink_mutation_receipts_immutable
  ON public.scholink_mutation_receipts;

CREATE TRIGGER scholink_mutation_receipts_immutable
  BEFORE UPDATE OR DELETE ON public.scholink_mutation_receipts
  FOR EACH ROW
  EXECUTE FUNCTION private.reject_scholink_mutation_receipt_mutation();

COMMENT ON TABLE public.scholink_mutation_receipts IS
  'Immutable school-scoped idempotency receipts for desired-state and lifecycle mutations. Receipt and domain write must be committed atomically by the owning RPC.';
COMMENT ON COLUMN public.students.server_revision IS
  'Server-owned compare-and-swap revision; client updated_at_ms is diagnostic only.';
COMMENT ON COLUMN public.student_private.server_revision IS
  'Server-owned compare-and-swap revision for private student profile data.';
COMMENT ON COLUMN public.cards.server_revision IS
  'Server-owned compare-and-swap revision for card lifecycle commands.';
COMMENT ON COLUMN public.student_finances.server_revision IS
  'Server-owned compare-and-swap revision for finance changes.';
