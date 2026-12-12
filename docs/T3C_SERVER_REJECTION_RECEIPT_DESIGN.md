# T3c — server-authoritative meal rejection receipts

## Status

The current source package contains the receipt table, structured meal-sync RPC, Android structured-response integration, Room receipt persistence, and receipt-bound resolution RPC. Corrections now receive a deterministic new event ID while the original rejected event and receipt remain in the audit. This is source implementation only; PostgreSQL and Android runtime tests have not yet run.

## Security and transaction constraints

1. No client-callable receipt-insert RPC exists. Authenticated clients cannot manufacture receipts by supplying arbitrary JSON or error messages.
2. `anon` and `authenticated` cannot directly insert, update or delete receipt rows.
3. The structured meal RPC uses a `SECURITY DEFINER` boundary only after explicitly checking active school staff membership, student ownership, registration approval, meal eligibility, meal date, status, serving metadata and duplicate-serving invariants. This requires full PostgreSQL test coverage before deployment.
4. Definitive business-validation failures return normal structured outcomes after an immutable receipt is written. Authentication, authorization, transport and unexpected database failures do not become rejection receipts.
5. Existing advisory locking and natural-key uniqueness remain in place.
6. Receipt retries compare complete JSONB payloads. The MD5 fingerprint is diagnostic only and is not trusted as an authorization or idempotency proof.

## Resolution linkage

The resolution RPC requires the receipt ID and verifies the receipt's school, original event ID and exact original JSONB payload. The resolution event stores a foreign key to the receipt, and a unique index prevents multiple resolution decisions for one receipt. A correction must use a new meal event ID; it cannot reuse the immutable rejected event ID.

## Required verification

CI must pass the full canonical migration replay, PostgreSQL synthetic authorization and receipt tests, Android unit tests and Room migration tests on the exact integrated branch. The first T3c CI attempt exposed a cross-school test-fixture configuration error; the fixture was corrected, and a clean run on the latest head is still required. Do not deploy until all jobs pass and the synthetic operational rehearsal is complete.
