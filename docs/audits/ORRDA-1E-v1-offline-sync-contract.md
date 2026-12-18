# ORRDA-1E — V1 Offline Sync Contract

**Status: DESIGN DECISION; IMPLEMENTATION NOT COMPLETE**  
**Parent:** outbox replay audit and safe supersession follow-up  
**Scope:** student desired state, card lifecycle commands, and append-only operational events.

## Decision

Scholink V1 will use a deliberately hybrid outbox. It will not pretend that every queue row is an immutable event, and it will not treat security-sensitive card lifecycle changes as ordinary last-write-wins profile updates.

### 1. Student profile — coalesced desired state

- The local student row is the desired state.
- Pending profile edits for the same school and student may be coalesced to the newest locally committed revision.
- Each committed revision must carry a device-scoped monotonic sequence (not wall-clock time as the ordering authority).
- The server accepts only a revision newer than the last accepted revision for that device/entity, or applies an explicit conflict policy when another device has updated the same student.
- The client may mark older revisions superseded only after the server acknowledges the exact selected revision and the supersession query is bounded to revisions older than that acknowledged revision.
- A retry of the same revision must be idempotent.

### 2. Card lifecycle — immutable commands, monotonic server state

Card issue, lost, deactivate, replace, and revoke actions are commands, not generic profile snapshots.

- Every command receives a stable UUID mutation ID before it enters the local transaction.
- The queued command stores a versioned, immutable payload containing the card ID, command, reason/metadata, actor context available to the client, and local sequence.
- The server records a receipt unique on (school_id, mutation_id); a retry returns the original outcome.
- The server validates legal lifecycle transitions and never permits an older or stale command to reactivate a revoked/replaced/deactivated card.
- Replacement is treated as a coordinated lifecycle operation: old-card revocation and new-card issuance must have a server-defined atomic contract or an explicitly recoverable two-step state.
- Client wall-clock timestamps are audit metadata only, not authority for ordering or revocation.

### 3. Operational records — append-only events

Gate scans, meal servings, attendance, and audit events are append-only records with stable event IDs. The server deduplicates by school-scoped event ID. Corrections are new, linked events; existing events are not silently overwritten.

## Required outbox envelope

Each new queue row should have a versioned envelope with at least:

- `mutationId`: stable UUID generated once and retained across retries.
- `schoolId`: tenant scope derived from the authenticated session/server membership, never trusted solely from client input.
- `deviceId`: stable installation identity that is not a user secret.
- `entityType`, `entityId`, and explicit `operationType`.
- `payloadVersion` and canonical serialized payload.
- `localSequence`: monotonically increasing per device (or per entity if that is the chosen allocator).
- `createdAt`: diagnostic/audit metadata only.
- `status`, retry metadata, and server receipt reference.

Legacy rows with null or unversioned payloads require an explicit compatibility path. They must not be silently interpreted as the new envelope.

## Transaction and acknowledgement rules

1. Generate the mutation ID and local sequence before the Room transaction.
2. Update local state and insert the outbox row in the same Room transaction.
3. Dispatch the persisted payload, never reconstruct an earlier operation from the current mutable Room row.
4. Send the stable mutation ID on every retry.
5. The server atomically validates tenant membership, deduplicates the mutation ID, applies the mutation, and persists the receipt.
6. Only a confirmed receipt for that mutation may transition that row to SYNCED.
7. A timeout after server acceptance is an unknown outcome; retry the same ID and obtain the original receipt.
8. Do not delete or mark later queued revisions as synced because an earlier request succeeded.

## Required test matrix

- Two or more student edits offline, followed by reconnect: latest desired state is accepted and only acknowledged older revisions are superseded.
- A new edit is enqueued while an upload is in flight: it remains pending.
- Device clock moves backward: causal order remains correct.
- Same mutation is delivered repeatedly: exactly one server-side effect and the same receipt is returned.
- Server accepts, client crashes before local acknowledgement, then restarts: retry recovers the original receipt.
- Card LOST followed by REPLACED/DEACTIVATED: stale retries never reactivate the card.
- Replacement operation partially fails: recovery converges without two active cards.
- Cross-school replay attempt: rejected without revealing another school's records.
- Legacy queue row with null/ad-hoc payload: explicit safe handling and no false SYNCED state.
- Append-only scan/meal/attendance event retry: no duplicate event.

## Current implementation gaps

- Existing `payloadJson` is optional and inconsistently populated.
- Student create/update/delete queue rows do not consistently contain immutable snapshots.
- Dispatch reads the latest Room entity for student/card operations instead of replaying stored payload.
- The remote interface does not currently demonstrate propagation of `changeId` as a server idempotency key.
- No verified school-scoped server receipt contract has been demonstrated.
- The draft PR #123 now adds a per-install `localSequence` and additive Room migration 16→17; Android/Room migration and transaction verification are still outstanding.
- PR #123's sequence-based supersession and clock-rollback regression test are source changes only until CI and Room DAO tests pass.


## Follow-up implementation in PR #123 — draft, unverified

The draft branch now adds a client-side monotonic ordering mechanism:

- Room schema version 17 adds `pending_changes.localSequence` through a new additive `MIGRATION_16_17`; no previously applied migration was edited.
- `RoomStudentRepository.enqueuePendingChange` allocates a per-install sequence through the existing `sync_metadata` table and writes the sequence with the outbox row. The repository mutation and enqueue call sites are designed to run inside their existing Room transactions.
- Candidate selection and supersession now compare `localSequence`, not `createdAt`.
- A regression test models a later mutation whose device timestamp moved backward and asserts that the higher local sequence wins.

This is a source change, not a verified fix yet. Android compilation, Room migration replay from v16, DAO SQL validation, transaction/rollback tests, and CI have not been confirmed for this head. Legacy queued rows migrate with sequence 0 and are conservatively treated as older than newly enqueued rows; this compatibility behavior also needs a migration test.

The following material gaps remain unchanged:

- Student/card dispatch still reads the current mutable Room row rather than replaying a persisted immutable payload.
- The remote student/card/fee APIs do not demonstrate passing the outbox mutation ID as a server idempotency key.
- No verified school-scoped server receipt table/RPC exists for these outbox mutations.
- Card issue/lost/deactivate/replace still need immutable command payloads and a server-side monotonic lifecycle transition contract. Local sequence ordering alone does not protect against stale retries from another device.
- Cross-device student concurrency still needs an explicit server conflict/revision policy.

PR #123 must remain draft/unmerged until the client sequence implementation and migration are tested, and the remaining server-side idempotency/lifecycle guarantees are implemented and verified.
## Release disposition

This document is a design contract, not implementation evidence. Do not mark offline sync production-ready until the client envelope, server receipt/idempotency mechanism, migration replay, role/tenant isolation, retry recovery, and Android persistence tests all pass on synthetic staging data. Physical-device offline/reconnect acceptance remains a separate release gate.


## Server write-path inventory — follow-up audit

The Android backend source was inspected at the current ORRDA-1E branch head. The current server write paths are not uniform, so the next change must be scoped by data semantics rather than forcing every record through one generic RPC.

### Existing append-only event protections

- Gate logs call `public.scholink_insert_gate_log_once(p_row)`. The original migration in PR #84 uses a `SECURITY INVOKER` function and `INSERT ... ON CONFLICT DO NOTHING`; RLS remains the authorization boundary. This protects event rows against overwrite on retry, although the RPC does not accept an explicit outbox mutation ID or return a durable mutation receipt.
- Meals now call `public.scholink_insert_meal_with_receipt(p_row)`. The T3C work in PR #112 adds server-issued rejection receipts and binds rejected-meal resolution to the original receipt/snapshot. Keep this established receipt workflow; do not replace it with a second generic meal receipt path.
- Attendance is currently written with an upsert keyed by school, student, date and session. Its correction/update semantics need a separate decision before treating it as append-only.

### Desired-state writes still lacking mutation-level idempotency

- Student profile and private-profile writes use direct upserts in `SupabaseCloudBackend.pushStudentChanges`. They do not pass a stable outbox mutation ID, payload hash, or expected server revision. A delayed stale device write can therefore overwrite a newer profile state unless another server-side guard rejects it.
- Card writes use direct upserts in `SupabaseCloudBackend.pushCardChanges`. A server trigger prevents terminal card statuses (`LOST`, `REPLACED`, `DEACTIVATED`) from returning to `ACTIVE`, which is an important lifecycle invariant. However, direct upsert still does not identify or deduplicate a specific offline command, and must not be used as the final command-processing contract for issue, replace, lose, deactivate or revoke operations.
- Fee status/balance writes use direct upserts in `updateRemoteFeeStatus`; they need an explicit expected-revision or conflict policy as well as mutation-level retry semantics.

### Required server contract for the next phase

1. Preserve the existing Gate and Meal append-only RPCs and their RLS/receipt boundaries.
2. Add a school-scoped mutation receipt ledger only for the desired-state/command write paths that need it. Its uniqueness boundary must include `school_id` and a stable client-generated `mutation_id`; record operation type, entity identity, payload version, canonical payload hash, authenticated actor, server timestamp, and the accepted result/revision.
3. For an exact replay (same school, mutation ID, operation and payload hash), return the original accepted result without reapplying the mutation. Reuse of a mutation ID with a different operation or payload hash must fail explicitly.
4. The receipt and domain mutation must commit in one database transaction. A receipt written separately from the domain mutation is insufficient: a crash between the two could either lose a write or falsely acknowledge one.
5. A caller-supplied school ID is a requested scope, not proof of membership. Every RPC must derive the actor from `auth.uid()`, validate active membership for that school and the operation's role, and enforce tenant ownership on the target entity.
6. Student desired-state updates must carry an expected server revision (or equivalent compare-and-swap token). The server must reject stale revisions with a structured conflict response; client timestamps must not choose the winner.
7. Card lifecycle commands must be explicit and validated under a row lock against the current server state. A command may not reactivate a terminal card, regress a lifecycle state, or replace a card without a consistent server-side replacement operation. A client-local sequence is not a cross-device ordering authority.
8. Fee updates must carry an expected server revision and preserve the existing explicit finance-permission boundary.
9. The Android outbox must persist immutable, versioned command payloads and stable mutation IDs, dispatch those payloads (not the current mutable Room row), and mark only the exact mutation receipt as accepted.
10. Add staging SQL tests for exact replay, same ID/different payload, cross-school replay, inactive membership, wrong role, stale student revision, terminal card transitions, concurrent replacement, and timeout-after-commit retry. All tests must use synthetic fixtures.

### Scope boundary

This is an audit and contract update only. No server migration, live database call, deployment, or production data operation was performed. The generic receipt ledger and RPCs are not implemented by this document. They must be introduced through a new additive migration on a dedicated draft branch after the API signatures, row-level security interaction, and staging test harness are reviewed.


## Revision-token design decision

The current client sends `updated_at_ms` values derived from local entity timestamps for student, card and finance writes. That field is useful for display/sync cursors, but it is client-controlled and must not be treated as a concurrency token. A device clock rollback or stale offline device can submit an older or misleading value.

The server-side contract should therefore introduce a separate server-owned revision:

- Student profile: a server-owned integer revision on the school-scoped student row. The RPC checks the expected revision, updates the student and its private profile atomically, increments the revision, and returns the new revision. New student creation is a distinct operation with an explicit initial revision. Admin approval/rejection must participate in the same revision discipline so an offline edit cannot silently overwrite an approval decision.
- Card: a server-owned revision plus explicit command operations, not a blind row upsert. Commands must lock the current card row, validate the legal transition, apply any linked replacement atomically, append a lifecycle event, and increment the revision in one transaction. The existing terminal-state trigger remains defense in depth.
- Finance: a server-owned revision on the finance row. The RPC checks expected revision and the existing Admin + finance permission, then updates fee status/balance and increments the revision in one transaction.
- Receipt ledger: store the exact operation, entity, payload version/hash, actor, and resulting server revision. Return the original result for an identical retry. A duplicate mutation ID with a different payload must raise a conflict. The receipt insert and business update must be one transaction.

Do not overload `updated_at_ms` for this purpose, and do not use client-generated timestamps as compare-and-swap values. The receipt ID and expected server revision solve different problems: the receipt deduplicates retries; the revision prevents stale competing writers.

### Why implementation is deferred

The available DB bootstrap used by issuer/security tests is explicitly a minimal synthetic fixture, not a complete production schema dump. It does not define the complete `students`, `cards`, or `student_finances` tables and cannot safely be used to author a migration against their full constraints. Before implementing the revision columns/RPCs, the exact currently applied schema and migration chain for those tables must be reconstructed from the relevant migration history and replayed in the synthetic DB harness. No schema assumptions should be encoded from the abbreviated bootstrap fixture.


## Canonical schema facts confirmed from migration history

The canonical schema migration `20261111131447_ltc_v1_school_access_schema.sql` defines school-scoped composite primary keys for `students` and `cards`, and a composite student foreign key from cards. Both tables currently use client-provided `updated_at_ms` and have no server-owned revision column in that migration. `student_private` is separately keyed by `(school_id, student_id)` and also stores client-provided `updated_at_ms`. `student_finances` is introduced separately with the same client timestamp pattern.

The registration path adds another constraint to the design: Head Teacher submissions go through `scholink_submit_head_teacher_registration`, which atomically upserts the roster and private profile while the registration remains pending. Admin student writes use a different direct upsert path. A revision/idempotency change must cover both paths and preserve the approval invariant: a stale registration submission must never undo an Admin approval/rejection or overwrite the Admin's decision metadata.

The next migration must be additive and include a forward-only backfill/default strategy for existing rows. The server revision must be generated/advanced by trusted database logic, never copied from `updated_at_ms` or accepted from the client. The test fixture must be expanded to include the real canonical table columns, registration fields, card lifecycle trigger, and finance policies needed by the new functions; the current minimal issuer bootstrap alone is not a sufficient integration fixture.


## Additional confirmed client-dispatch gap

A direct read of `SyncManager.dispatchPendingChange` confirms that `payloadJson` is not replayed:

- STUDENT dispatch loads the current Room student row. DELETE sends the queue row's client `createdAt` as the remote update timestamp.
- CARD dispatch loads the current Room card row and upserts it, regardless of the queued operation's original payload. The code comment calls this idempotent, but that only describes repeating the same row; it does not prove command-level idempotency or preserve intermediate lifecycle intent.
- FEE_STATUS dispatch loads the current student row and sends its current fee values, not an immutable snapshot of the queued fee mutation.
- SCAN_LOG dispatch loads the event row by ID and uses the dedicated append-only server RPC.

The current candidate selector still coalesces CARD rows. This is not acceptable as the final card lifecycle contract: issue/lost/replace/deactivate operations can be collapsed to the latest row, and the dispatcher then sends that latest row for the selected queue item. A replacement spans at least two card rows and requires server-side atomicity or a recoverable, explicitly modelled workflow.

Until immutable card commands are implemented, card queue rows must not be described as a fully reliable command log. The next code change should be coordinated with the server RPC contract, rather than merely removing CARD from the coalescing set while the dispatcher still ignores the queued payload.
