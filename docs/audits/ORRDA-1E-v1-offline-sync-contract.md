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
