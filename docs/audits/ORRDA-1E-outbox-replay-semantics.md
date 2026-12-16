# ORRDA-1E — Outbox Replay Semantics Audit

**Status: AUDIT COMPLETE; REPLAY CONTRACT NOT IMPLEMENTED**  
**Audited base:** `f2cbfaa180ed3dd2c2d420390e1df0738f8e6ef3`  
**Scope:** Room pending-change queue, payload persistence, dispatch, idempotency, retry, and ordering.  
**Safety:** no live database access, no deployment, no applied migration changes.

## Findings

### E1 — The dispatcher does not replay the stored payload (HIGH)

`PendingChangeEntity` persists `payloadJson`, `operationType`, and a unique `changeId`. However, `SyncManager.dispatchPendingChange` dispatches by loading the latest Room student/card row using `recordId`. It does not deserialize or apply `payloadJson`.

This is latest-state convergence, not operation replay. If a record changes several times while offline, each queued item can send the same latest entity state. Intermediate mutation payloads are not independently applied or represented remotely. A queued card status payload can disagree with the current Room state sent by the dispatcher.

### E2 — The local change ID is not visibly propagated as the remote idempotency key (HIGH)

`changeId` is documented as an idempotency key, but dispatch interface methods receive entity rows and do not receive the pending change ID. Server-side per-operation deduplication is therefore not demonstrated. Entity-level upsert behavior is not equivalent to proving per-operation idempotency.

**Required remediation:** pass a stable mutation ID through the remote contract and enforce a unique server-side receipt/idempotency record scoped to school and mutation ID. Retries must return the original outcome.

### E3 — Ordering relies on local createdAt (MEDIUM)

`PendingChangeDao.getPendingChanges()` orders by client-generated `createdAt`. Device clock rollback or duplicate timestamps can reorder mutations. No per-record monotonic sequence is evident in the audited queue schema.

**Required remediation:** persist a local monotonic sequence per device and preserve causal order per entity. Server conflict resolution must not assume client wall-clock ordering.

### E4 — Queue state and local entity state are not atomically bound to a replay snapshot (HIGH)

The repository generally writes the local entity and enqueues a change in a Room transaction. However, the queued row does not contain a complete immutable snapshot for every operation, and dispatch later reads the mutable entity table. A later edit can therefore change the content sent for an earlier queued item.

**Required remediation:** choose one model: (1) immutable operation log with versioned payloads replayed in order and stable idempotency keys; or (2) coalesced desired-state queue where pending items are intentionally replaced/coalesced and the server receives a version/concurrency token. Do not mix immutable event claims with mutable latest-row dispatch.

### E5 — Deletion and lifecycle mutations need explicit semantics (HIGH)

Student DELETE calls `deleteRemoteStudent(recordId, change.createdAt)`; card DELETE is rejected; card status changes are sent as current card state. The operation type and payload therefore do not consistently define the remote mutation. Student deletion uses queue creation time as the remote update timestamp.

**Required remediation:** define allowed operations per entity, make delete/revoke monotonic and idempotent, and use a server-assigned version/receipt rather than queue creation time as authoritative update time.

## Decision

Do not patch this by merely parsing the current ad-hoc JSON payloads. The formats are inconsistent and do not form a versioned mutation contract. First choose immutable replay or explicit coalesced desired-state semantics. For V1, coalesced desired-state sync may suit student profile edits; card revocation should be a monotonic, separately auditable command. Gate/meal events remain append-only records with stable IDs.

## Acceptance tests

1. Several offline edits to one student: prove all operations replay or one final desired state is intentionally coalesced.
2. Queue LOST then REPLACED for one card: retries/reordering never reactivate it; lifecycle history remains auditable.
3. Deliver one mutation twice and prove server idempotency using the stable mutation ID.
4. Crash after remote acceptance but before local acknowledgement; restart/retry must not duplicate or reverse the mutation.
5. Fail an earlier mutation then queue a later one; verify causal ordering or safe coalescing.
6. Verify existing rows with null or older ad-hoc payload formats.
7. Verify DELETE and prove stale updates cannot resurrect deleted records.

## Current disposition

- Source audit: complete at the stated SHA.
- Replay remediation: **NOT IMPLEMENTED**.
- Backend idempotency proof: **NOT VERIFIED**.
- Runtime/device verification: **NOT RUN**.
- Pilot gate: **BLOCKED** until the queue model is selected, implemented, and tested end-to-end.
