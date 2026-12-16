# ORRDA-1D — Device Clock Reliability Audit

**Status: AUDIT COMPLETE; REMEDIATION BLOCKED ON A TRUSTED TIME CONTRACT**  
**Audited base:** `5fc7b69e5e9c0b3fb320b3af24530cdabc233e10`  
**Scope:** operational timestamps, event ordering, card validity, synchronization cursors, and retry scheduling.  
**Safety:** no live database access, no deployment, no applied migration changes.

## Findings

### D1 — Card validity uses the verifier device wall clock (HIGH)

`CardDateUtils.checkValidity(...)` defaults `referenceMillis` to `System.currentTimeMillis()`. Both `RoomStudentRepository` and `QrUnifiedVerifier` call it without supplying an independently trusted time.

A verifier whose clock is fast can reject a valid card as expired; a slow clock can accept a card beyond its intended validity window. Kampala timezone normalization fixes date interpretation, not clock accuracy.

**Required remediation:** establish a trusted server-time source and a bounded freshness policy. When online, obtain server time and record the offset/measurement age using a monotonic elapsed-time source. When offline, use the last trusted estimate only within an explicitly approved maximum age and uncertainty bound. If the bound is exceeded, surface a distinct TIME_UNTRUSTED result rather than silently treating the device wall clock as authoritative. Security policy must explicitly decide whether offline gate decisions fail closed or permit a clearly marked provisional decision.

### D2 — Gate-log sync cursor is based on device time (HIGH)

`SyncManager` persists `last_sync_timestamp` from local `System.currentTimeMillis()`. It then requests remote gate logs with `timestamp_ms > lastSuccessfulSyncTime - 5000`. Gate-log timestamps originate on the scanning device.

A device with a clock ahead of the server can advance the cursor beyond subsequently uploaded events from a slower device. The five-second overlap does not protect against arbitrary clock skew. This can omit remote events from later pulls.

**Required remediation:** replace the wall-clock timestamp cursor with a server-issued, stable pagination cursor (or a server sequence/commit timestamp) and use deterministic tie-breaking. Do not advance the cursor from a client timestamp.

### D3 — Gate-log event ordering is based on client timestamps (MEDIUM)

Room queries order gate logs by `timestamp`, and pending logs are uploaded in ascending `timestamp` order. These timestamps are useful as reported event time, not as a reliable global ordering across devices.

**Required remediation:** preserve client-reported event time for audit display, add server receipt/commit time or a server sequence for authoritative ordering, and display both where they differ materially.

### D4 — Meal retry scheduling depends on local wall time (MEDIUM)

Meal upload selection and retry scheduling pass `System.currentTimeMillis()` into due/retry logic. A device clock moved forward can cause premature retries or exhaust retry limits sooner; a clock moved backward can delay retries.

**Required remediation:** use monotonic elapsed time for in-process delays and server time for persisted cross-restart retry deadlines, or explicitly tolerate/reconcile clock changes without losing retryable records. Retry count and terminal state must not be derived from elapsed wall-clock duration alone.

### D5 — Card lifecycle timestamps remain client-authored (HIGH)

Card issue, activation, deactivation, and `updatedAt` values are stored as epoch milliseconds and are generally created by the client. The current sync code has monotonic revocation protection, which prevents a stale ACTIVE snapshot from reviving a locally revoked card, but it does not make lifecycle chronology trustworthy or resolve competing non-revocation updates across devices.

**Required remediation:** server-authoritative lifecycle timestamps/version numbers, with revocation remaining monotonic. Do not use client timestamps as the sole authority for lifecycle conflict resolution.

## Decision

Do **not** make a partial clock-offset patch that merely compares two device wall-clock readings or changes date formatting. There is currently no demonstrated trusted-time contract in the audited client/backend interface. Such a patch would create false confidence and could make offline gate decisions less predictable.

A safe implementation needs a separately reviewed backend contract (server time or server sequence, authenticated response, freshness/uncertainty semantics), client persistence for the last trusted measurement, and explicit offline policy. This likely requires a new additive migration/RPC or a verified transport-level server timestamp; no existing applied migration should be edited.

## Acceptance tests required before marking ORRDA-1D remediated

1. Simulate device clocks ahead and behind server time by configurable offsets; card validity must not silently trust the skewed wall clock.
2. Simulate a wall-clock jump forward/backward during offline operation; retryable meal records must remain recoverable and must not be prematurely terminalized or stranded.
3. Upload gate events from two devices with different clocks; server pagination must return every event exactly once (idempotent replay allowed), independent of client timestamp order.
4. Verify deterministic ordering using server sequence/receipt time while preserving original client event time for audit.
5. Verify stale trusted-time measurements cross the configured age/uncertainty threshold and produce the explicit TIME_UNTRUSTED path.
6. Verify revocation remains monotonic under clock skew and competing sync snapshots.

## Current disposition

- Audit evidence: findings above are based on the audited Kotlin source at the stated SHA.
- Code remediation: **NOT IMPLEMENTED**.
- Runtime/device verification: **NOT RUN**.
- Pilot gate: **BLOCKED** until the trusted-time contract, implementation, CI, and device-level behavior are verified.
