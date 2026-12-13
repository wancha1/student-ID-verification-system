# T3c — receipt-backed rejected-meal resolution

## Behavior

- Only active `ADMIN` and `HEAD_TEACHER` memberships can resolve a rejected meal.
- The meal-sync RPC creates an immutable server rejection receipt only for definitive business-validation failures. Authentication, authorization, transport and unexpected database failures do not create receipts.
- Android accepts `REJECTED_BY_SERVER` only when the structured RPC response includes a receipt ID, and persists that ID in Room.
- The resolution RPC requires the receipt ID. It verifies the receipt's school, original meal event ID and complete submitted JSONB payload against the original snapshot supplied for resolution.
- The resolution event stores a foreign key to the receipt. A unique partial index ensures one receipt cannot be resolved more than once.
- The server derives `actor_user_id` from `auth.uid()` and `occurred_at` from `clock_timestamp()`; neither value is accepted from the client.
- The server captures the resolving staff member's display name and role into immutable actor snapshot columns at decision time. Older events retain NULL snapshots and are shown as historical details unavailable; the system does not falsely reconstruct their past role from current membership.
- For a rejection receipt, `actor_user_id` identifies the authenticated staff account that synchronized the offline event. It does **not** prove who physically served the meal: the offline meal record currently has no server-verifiable serving-actor field. `created_at` is the server receipt time, distinct from the client-reported meal timestamp. The later resolution event records the authenticated Administrator or Head Teacher who reviewed it.
- Authenticated clients cannot directly create, update or delete rejection receipts or resolution events. Both records are append-only.

## Correction semantics

A corrected meal is a new event, not a mutation of the rejected event. Android derives a deterministic new event ID from the original event, receipt and complete correction details. The server audit retains the original event ID, original snapshot, receipt ID and corrected snapshot. The corrected event is queued with a fresh `PENDING` state and no rejection receipt, so the meal-sync RPC can revalidate it without colliding with the original immutable receipt.

The local unique key `(studentId, mealType, mealDate)` is checked before the server audit call. A concurrent local change can still make the subsequent Room update fail after the server audit is committed. In that case, the app reports the inconsistency; it must not silently generate a different request ID or repeat the decision.

## Resolution flow

1. Android loads a `REJECTED_BY_SERVER` Room row and requires its persisted receipt ID.
2. For a correction, Android validates the target student locally, checks for a local natural-key conflict and creates a deterministic new meal-event ID.
3. Android sends the original snapshot, action, reason, idempotency request ID, receipt ID and (for corrections) the new corrected snapshot.
4. PostgreSQL verifies current school leadership membership and matches the receipt to the exact original school, event ID and JSONB snapshot.
5. PostgreSQL appends one receipt-linked resolution event. A replay with the same request and payload returns the original event; conflicting reuse fails.
6. Only after the server audit succeeds does Room void the original row or re-key it as a new pending event. The local audit also retains the original event ID and receipt ID.

## CI coverage added

- Receipt actor, payload and server validation code.
- Exact invalid-event replay and conflicting payload reuse.
- Structured rejection outcomes and accepted-meal idempotency.
- Receipt table direct-write denial, Meal Staff read isolation and append-only triggers.
- Resolution actor attribution, receipt linkage and idempotent replay.
- Missing receipt, wrong receipt snapshot, duplicate resolution of one receipt, and correction using the rejected event ID.
- Cross-school and Meal Staff denial/read-isolation checks.

## Verification boundary

GitHub Actions run #2728 (run ID 49111890046) passed on commit a25107b628962b902312a991460e3a1e6842af64:
- PostgreSQL migration integration tests, including rejected-meal receipt and resolution assertions.
- Canonical migration replay from an empty disposable database.
- The configured staging role-boundary job.
- Android compilation and unit tests.
- Four Android instrumentation tests on a CI emulator; all four completed with zero skips or failures.

This is CI evidence, not physical-device acceptance. The current instrumentation suite does not prove live camera scanning, QR card issuance/activation, photo retrieval, or a two-device offline-to-online operational rehearsal. Those remain required before pilot approval. No live database has been changed.
