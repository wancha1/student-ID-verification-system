# Scholink V1.1 Architecture and Data-Flow Audit

**Status:** Initial source audit; no application code changed.
**Audit base:** `integration/scholink-pr86-92-release`
**Audit branch:** `docs/v1.1-architecture-audit`
**Purpose:** Prepare Scholink for a reliable LTC-first V1.1 while avoiding architectural decisions that would block future multi-school operation.

## Executive assessment

The codebase already has meaningful foundations: Room-backed offline records, a Supabase adapter, a pending-change outbox, server-side school-scoped tables and RLS, role-boundary documentation, signed card lifecycle logic, and a serialised sync operation.

It is **not yet safe to describe the application as multi-school ready**. The server schema is school-scoped, while important client-side models, local database records and repository APIs are still implicitly single-school. The current Supabase adapter also defaults to the LTC school identifier. V1.1 should make the tenant context explicit and testable without introducing commercial onboarding or subscriptions.

This audit is a source review, not a penetration test, runtime trace or physical-device acceptance test. Findings below should be verified with targeted tests before implementation decisions are finalised.

## Findings

### A-01 — Tenant context is hard-coded in the production Supabase adapter

**Severity: High for future multi-school support; not evidence of a current LTC cross-school breach.**

`SupabaseCloudBackend` defaults its `schoolId` to `LTC_SCHOOL_ID`. Its membership lookup and roster queries explicitly filter by that identifier. This is a useful fixed-tenant boundary for the LTC deployment, but a second school cannot safely use the same app configuration without a deliberate tenant-context lifecycle.

**V1.1 direction**
- Introduce an explicit, authenticated active-school context.
- Resolve the school from the signed-in user's active membership; never trust a school ID supplied only by UI state.
- Pass the resolved context into repository/backend operations.
- Revalidate membership and school status on sensitive operations.
- Keep RLS authoritative; client filtering is defence-in-depth, not the security boundary.

**Acceptance**
- User with memberships in two synthetic schools can only operate in the explicitly selected, currently active membership.
- Switching school clears or partitions cached data before another school's records become visible.
- Deactivated membership and deactivated school are rejected server-side.

### A-02 — Local Room schema and repository APIs are single-tenant

**Severity: High for future multi-school support.**

On the audited integration branch, `StudentEntity` is keyed by a globally unique local `id` and has no `schoolId`. Its unique student-number index is also global within the local database. `StudentDao` queries do not include a tenant predicate. Related local entities such as scan logs also have no school key. This can be acceptable for a device permanently assigned to one school, but it is not sufficient for a shared or multi-school device/cache.

**V1.1 direction**
- Decide and document the supported device model: one school per installed app profile, or multiple school contexts on one installation.
- Prefer a school-partitioned local database/cache for the initial multi-school-ready architecture unless a single-school device binding is explicitly adopted.
- If using a shared Room database, add school identity to every tenant-owned entity, primary/unique keys, DAO predicate and foreign-key relationship in a tested migration.
- Do not add a superficial `schoolId` column only to students; partition cards, logs, meals, attendance, exam records, outbox changes, metadata and photos consistently.

**Acceptance**
- Same student ID/admission number in two synthetic schools cannot collide or leak.
- Switching active school cannot display stale records, photos, queued writes or scan history from the previous school.
- Upgrade tests preserve all existing LTC local records.

### A-03 — Sync has useful safeguards, but needs a formal consistency contract

**Severity: High for operational reliability.**

`SyncManager` serialises sync with a mutex, dispatches pending outbox changes before pulling remote data, retries failed outbox entries, preserves a local photo when a remote photo URL is null, and advances its sync watermark only when the pending count reaches zero. Card revocation is treated monotonically so a stale active copy cannot overwrite a locally revoked card.

Remaining architectural concerns:
- The sync watermark is global local metadata, not explicitly scoped to a school/account/device context.
- Several operational record pulls use full-table fetch methods rather than a bounded cursor. This can become expensive as history grows.
- Conflict policy is not uniform: student records use timestamp last-write-wins, card revocation has a special monotonic rule, and meals/attendance/exam records use different timestamp comparisons.
- A device/account/school switch needs explicit handling for pending outbox items created under the previous identity.
- The code contains role checks for legacy roles such as Teachers, Examination Staff and Bursar Finance even though the V1 role matrix documents only four enabled roles. These paths need an explicit compatibility/security review.

**V1.1 direction**
- Define per-entity sync contracts: source of truth, stable idempotency key, cursor, conflict policy, retry policy, tombstone/revocation semantics and audit behaviour.
- Scope sync metadata and queued mutations to authenticated school and account context.
- Use server-issued cursors or reliable per-entity updated-at pagination for large datasets.
- Never silently discard a failed write; expose the failed entity, reason, retry state and last attempt.
- Define what happens to queued writes on sign-out, membership revocation, account switch and school switch.

**Acceptance**
- Repeat sync and interrupted sync produce no duplicate servings, logs or cards.
- Failed writes remain queued and visible; successful writes are not re-sent as new business events.
- Clock skew, concurrent edits and revocation races have deterministic tests.
- Full sync of a synthetic 3,000+ student roster does not silently truncate data.

### A-04 — The Room repository has a test-backend default

**Severity: Medium; verify production construction paths.**

`RoomStudentRepository` and `SyncManager` both default their remote data source to `InMemoryCloudBackend`. The repository's singleton production construction path explicitly injects `SupabaseCloudBackend`, which is the correct pattern. The default nevertheless makes accidental non-production construction possible if another production call site omits the dependency.

**V1.1 direction**
- Make production backend injection explicit and fail fast if production construction has no configured backend.
- Keep the in-memory backend limited to tests/debug fixtures through an explicit factory.
- Add a test that asserts the release dependency graph cannot select the in-memory backend.

**Acceptance**
- Release application startup uses the Supabase adapter only.
- Unit tests can still inject the in-memory fake deliberately.

### A-05 — Some operational data is still held only in memory

**Severity: High for durability where these workflows are enabled.**

The audited repository declares `guardianNotificationsFlow` and `exeatPassesFlow` using in-memory `MutableStateFlow` collections. The source itself therefore does not provide durable local persistence or cloud synchronisation for those collections.

**V1.1 direction**
- Decide which operational workflows are in V1.1 scope and which remain explicitly disabled/read-only.
- Any enabled workflow must have a Room entity, durable outbox, server-side school scoping, role enforcement, append-only audit where appropriate, and recovery tests.
- Do not present a UI action as completed if its result disappears after process death.

**Acceptance**
- Process death/restart and device reboot preserve all accepted operational records.
- Sync/retry and audit actor attribution are verified with synthetic accounts.

### A-06 — Student local model contains sensitive fields in one broad entity

**Severity: Medium; requires data-minimisation review.**

The local `StudentEntity` includes guardian contact details and notes alongside basic roster data. The server schema separates `students` from `student_private`, and the role matrix documents restricted private-profile access. The local data model should be reviewed to ensure each role/device only caches the fields it needs.

**V1.1 direction**
- Define field-level access by role and operational purpose.
- Avoid downloading guardian contacts and free-text notes to Gate and Meal devices unless a documented workflow requires them.
- Review export destinations, retention, device loss and encrypted backup/restore.
- Keep photo storage private and use authenticated access paths.

**Acceptance**
- Gate and Meal accounts cannot retrieve private guardian data through either API or local cache.
- Exports contain only approved columns and are stored/shared through controlled Android mechanisms.
- Backup/restore does not expose secrets or broaden access.

### A-07 — Local schema migration and upgrade evidence needs strengthening

**Severity: High for release safety.**

The audited integration branch has Room database version 8 and `exportSchema = false`. The separate meal-eligibility work in PR #96 introduces a later Room migration. This illustrates why the V1.1 base must be selected only after V1.0 work is reconciled and why every database upgrade needs reproducible migration tests.

**V1.1 direction**
- Enable Room schema export and commit schema snapshots.
- Require migration tests from every supported released schema to the new schema.
- Test preservation of students, private profiles, cards, pending changes, meal records, attendance, exam records and sync metadata.
- Never use destructive migration fallback for school data.
- Reconcile PR #96 and PR #97 into the release baseline only through reviewed, passing integration work; do not assume their branches are already present in this audit base.

**Acceptance**
- Fresh install and every supported upgrade path pass automated migration tests.
- No row loss, key changes or silently reset sync watermarks.
- Rollback/recovery procedure is documented and rehearsed.

## Existing foundations to preserve

- Supabase schema uses composite school keys for important server records and helper-based active-membership RLS.
- Role matrix states that RLS is authoritative and hidden UI controls are not security.
- Sync operation is mutex-serialised and has a durable pending-change queue.
- Student roster fetching in the Supabase adapter explicitly pages beyond the normal PostgREST row cap.
- Card revocation has monotonic conflict handling in the sync layer.
- Student photo sync avoids replacing a usable local photo with a null remote value.
- Debug sample data is guarded by `BuildConfig.DEBUG` in repository initialization.

These are foundations to test and strengthen, not reasons to skip further review.

## V1.1 architecture decisions required

| Decision | Recommended default |
|---|---|
| Initial deployment | LTC only |
| Future tenant model | Explicit authenticated school context |
| Device model | One active school context at a time; partition/clear tenant cache safely |
| Server authorization | Supabase RLS plus server-side role/capability checks |
| Local persistence | Room, non-destructive versioned migrations |
| Sync | Durable outbox, idempotency, per-entity cursor and explicit conflict rules |
| Sensitive data | Least-privilege field caching; private profile separate from roster |
| Audit | Server-authoritative append-only events for protected mutations |
| Commercial features | Out of scope for V1.1 |

## Recommended work order

1. **V1.1-A1 — Baseline reconciliation:** select one canonical V1.0 integration head after PR #96/#97 and other release work have been reviewed; do not merge drafts automatically.
2. **V1.1-A2 — Tenant-context design:** document school identity lifecycle, local cache partitioning and account/school switching.
3. **V1.1-A3 — Sync contract:** map each entity's upload/download path, cursor, idempotency and conflict policy; add failure-injection tests.
4. **V1.1-A4 — Persistence and migration safety:** Room schema export, migration matrix, durable workflow review and backup/restore design.
5. **V1.1-A5 — Privacy and role data minimisation:** field-level role matrix, local cache review and export/storage controls.
6. **V1.1-B onward:** only then start operational feature work.

## Evidence reviewed

- `docs/ROLE_ACCESS_MATRIX.md`
- `app/src/main/java/com/example/data/sync/SupabaseCloudBackend.kt`
- `app/src/main/java/com/example/data/RoomStudentRepository.kt`
- `app/src/main/java/com/example/data/StudentRepository.kt`
- `app/src/main/java/com/example/data/sync/RemoteCloudDataSource.kt`
- `app/src/main/java/com/example/data/sync/SyncManager.kt`
- `app/src/main/java/com/example/data/local/AppDatabase.kt`
- `app/src/main/java/com/example/data/local/StudentEntity.kt`
- `app/src/main/java/com/example/data/local/StudentDao.kt`
- `app/src/main/java/com/example/data/local/ScanLogEntity.kt`
- `supabase/migrations/20261111131447_ltc_v1_school_access_schema.sql`
- Open draft PR descriptions #96 and #97 for scope and outstanding acceptance caveats.

## Safety and scope

This change is documentation only. No application code, database schema, migration, Supabase project, production data, credentials, branch history or existing pull request was modified. No PR was merged. The audit does not certify production readiness or prove a current cross-school data leak.
