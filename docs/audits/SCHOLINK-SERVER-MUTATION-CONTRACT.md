# Scholink server mutation contract

Status: implementation foundation only; not release-ready.

## Scope

This branch is based on registration candidate `a971893a49a91fe566beb3d2c958eb11b4b577f6`.
It adds server-owned revision columns and an inaccessible, immutable receipt ledger.
It deliberately does not yet change Android dispatch or expose a callable RPC.

## Mutation envelope

Every desired-state or lifecycle command must persist the following in Room before dispatch:

- Stable UUID `mutation_id`, generated once and reused for every retry.
- School scope, checked against the authenticated actor's active membership.
- Entity type and ID, operation type, payload schema version.
- Canonical immutable payload and SHA-256 digest.
- Expected server revision for compare-and-swap operations.
- Local sequence for deterministic device-local ordering; never a server authority.
- Diagnostic client timestamp; never used as a concurrency token.

## Receipt rules

The receipt primary key is `(school_id, mutation_id)`. An RPC must:

1. Derive actor identity from `auth.uid()`; verify active school membership and operation-specific role.
2. Lock/check an existing receipt before applying the mutation.
3. Return the stored result only when operation, entity, payload version and digest match exactly.
4. Reject reuse of a mutation ID with a different operation or payload.
5. Apply the domain mutation and insert its receipt in the same transaction.
6. Return the accepted server revision. A lost response is retried with the same mutation ID.
7. Never mark an outbox row synced based on a timestamp or a receipt for a different mutation.

No direct table privileges are granted on the receipt ledger. Receipt rows are immutable.

## Entity-specific rules

### Student profile + private profile

Student and private-profile changes must be one atomic RPC when both are present. Use server revisions for compare-and-swap. Registration status, creator identity, Admin decision fields and append-only registration events remain controlled by the existing registration workflow. A Head Teacher retry after Admin approval/rejection must not mutate either profile or decision metadata.

### Card lifecycle

Issue, mark-lost, replace, deactivate and revoke are immutable commands, not coalescible desired-state snapshots. Lock the card row, validate the legal transition, increment the server revision, and write an append-only lifecycle event. Replacement must update the old and new card atomically. Existing terminal-state trigger remains defense in depth.

### Finance

Finance mutation RPCs require an active Admin membership with explicit `has_finance_access`. Use expected server revision and preserve the existing fee-status synchronization trigger. No monetary balance is exposed to non-finance staff.

### Existing event paths

Do not replace gate or meal RPCs/receipts. Attendance correction semantics must be specified before it is moved to an append-only command model.

## Required tests before client adoption

- Exact retry returns the original result and revision.
- Same mutation ID with different payload or operation is rejected.
- Cross-school replay, inactive membership and wrong-role attempts are rejected.
- Student stale revision conflicts; registration approval/rejection cannot be overwritten by stale registration retry.
- Student + private profile mutation rolls back as one unit.
- Card terminal-state reactivation is rejected; replacement is atomic under concurrent requests.
- Finance calls without explicit finance access are rejected.
- Simulated timeout after commit followed by same-ID retry returns the original receipt.
- Receipt table cannot be read or mutated directly by anon/authenticated/service_role.
- Full canonical migration replay and staging SQL tests pass.

## Current boundary

This migration is only the schema foundation. It is not proof of idempotent writes until the RPCs, Android immutable payload dispatch, fixture coverage and CI tests are implemented.
