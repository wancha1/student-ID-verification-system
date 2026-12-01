# Scholink V1.1 Architecture and Data-Flow Audit

**Status:** Initial static audit; not a release approval  
**Audit branch:** `planning/v1.1-architecture-audit`  
**Baseline:** `integration/scholink-pr86-92-release`  
**Product direction:** LTC-first, with tenant-safe foundations for later multi-school operation  
**Scope:** Repository source inspection only. No live Supabase project, production data, or physical device was accessed.

## 1. Executive assessment

The current integration baseline is a single-school Android application with a local Room database, offline mutation queue, remote-data abstraction, and Supabase-oriented school-membership/RLS security model.

It is **not yet demonstrably multi-school-ready**. The backend has school-scoped membership and authorization concepts, while several local persistence and sync models still assume one school per installation. Multi-school readiness therefore requires an explicit tenant context carried through local records, pending mutations, remote requests, cache keys, and authorization checks. Adding a `school_id` column alone would not be sufficient.

The audit is deliberately documentation-only. It does not alter application behavior or historical migrations.

## 2. Confirmed findings

### A. Local persistence and tenant identity

Evidence:
- `app/src/main/java/com/example/data/local/AppDatabase.kt`
- `app/src/main/java/com/example/data/local/StudentEntity.kt`
- `app/src/main/java/com/example/data/local/PendingChangeEntity.kt`

Findings:
- Room database is currently schema version **8** in this baseline.
- The database filename is `oakridge_student_access.db`, despite the current product being Scholink/LTC.
- `StudentEntity` has no `schoolId`; its `studentNumber` unique index is global within this local database.
- `PendingChangeEntity` has no tenant/school identifier. It stores entity type, record ID, operation, payload, status and retry metadata.
- Local meal, attendance, exam, card and scan entities must each be checked for tenant ownership before a multi-school device or shared installation is supported.
- Room schema export is disabled (`exportSchema = false`), making reproducible schema review and migration-diff checks harder.

Implication:
- The current single-school local database can be valid for an LTC-only deployment. A future multi-school model needs an explicit tenant-bound local data design and a safe migration strategy that assigns existing LTC rows to the canonical LTC school identifier without cross-tenant leakage.

### B. Repository and remote backend wiring

Evidence:
- `app/src/main/java/com/example/data/RoomStudentRepository.kt`
- `app/src/main/java/com/example/data/sync/RemoteCloudDataSource.kt`

Findings:
- `RoomStudentRepository` defaults its `RemoteCloudDataSource` constructor argument to `InMemoryCloudBackend()`.
- The in-memory backend is explicitly described as a simulation/test backend.
- The production repository factory explicitly constructs `SupabaseCloudBackend(context.applicationContext)` and injects it into `RoomStudentRepository`.
- `SupabaseCloudBackend` is documented as the only production cloud backend for LTC V1.
- The in-memory backend remains the constructor default for isolated/test usage, so production wiring must remain explicit.
- The Supabase backend defaults its `schoolId` to `LTC_SCHOOL_ID`; the current production composition therefore binds this build to LTC rather than offering a runtime multi-school tenant context.
- Supabase requests apply explicit `school_id` filters and write school IDs into remote rows in the inspected adapter. RLS remains authoritative.

Required follow-up:
- Add a regression test that asserts the production repository factory uses the authenticated Supabase backend and cannot silently fall back to the in-memory backend.
- Design a server-derived tenant context for future multi-school use; do not simply expose a caller-controlled school ID selector.

### C. Synchronisation and conflict handling

Evidence:
- `app/src/main/java/com/example/data/sync/SyncManager.kt`
- `app/src/main/java/com/example/data/local/PendingChangeEntity.kt`

Findings:
- Sync uses a coroutine `Mutex` to prevent overlapping sync runs within one manager instance.
- The pending-change queue records a change UUID, entity, record, operation, JSON payload, retry count and last error.
- Student pull reconciliation uses **last-write-wins by `updatedAt`**.
- Student pull starts from the last successful sync timestamp with a five-second overlap.
- The visible student merge path updates local student/profile rows when the remote `updatedAt` is greater than or equal to the local timestamp.
- A timestamp-based last-write-wins policy does not by itself detect or resolve concurrent edits, clock skew, or field-level conflicts.
- The audit has not yet verified idempotency and retry semantics for every entity type, including cards, finance, meals, attendance, exam exceptions and deletes.

Required follow-up:
- Define per-entity sync contracts: stable idempotency key, server cursor, retry/backoff, terminal failure handling, deletion/tombstone semantics, and conflict policy.
- Add tests for duplicate delivery, reordered delivery, stale clients, simultaneous edits, partial batch failure, app termination mid-sync, and account/school switching.
- Correct pending-count/watermark accounting so every queue class—including fee changes—is visible and prevents a false fully-synced state until acknowledged or explicitly rejected.
- Decide whether the outbox is an event log or a coalescing state queue; align stored payload semantics and idempotency keys with that decision.
- Surface actionable sync failure state to the user; do not report a partially failed sync as fully successful.

### D. Data duplication and privacy

Evidence:
- `app/src/main/java/com/example/data/local/StudentEntity.kt`
- `app/src/main/java/com/example/data/RoomStudentRepository.kt`

Findings:
- The local student entity includes guardian name, guardian phone, emergency contact, notes, student photo URL and other student profile fields.
- The repository exposes guardian notifications and exeat passes using in-memory `MutableStateFlow` collections rather than durable Room tables in the inspected baseline.
- Student/profile persistence is split across `students` and `student_profiles`; consistency and source-of-truth rules need to be documented and tested.

Required follow-up:
- Classify fields by sensitivity and operational need per role.
- Minimise the data copied to Gate and Meal devices.
- Define local encryption, device-loss response, retention, export controls and backup/restore requirements.
- Persist operational workflows only when their server authorization, audit trail and offline behavior are defined.

### E. Backend role and school boundaries

Evidence:
- `docs/ROLE_ACCESS_MATRIX.md`
- `supabase/migrations/` (canonical migration chain; exact policies require table-by-table review)

Findings:
- The role matrix identifies four V1 roles: Admin, Head Teacher, Gate Officer and Meal Staff.
- The documentation correctly states that Supabase RLS and backend checks—not hidden UI controls—are the authoritative authorization boundary.
- Membership is described as school/tenant-scoped and client-supplied role values are not trusted.
- The inspected Supabase adapter explicitly scopes several reads and writes with the configured LTC `schoolId` and checks the active membership for that school.
- The backend adapter contains role allowlists for different data paths; some paths reference legacy roles that the documented V1 Android allowlist does not enable. These boundaries need reconciliation rather than assumption.
- This is a useful backend foundation. It is not proof that every table, RPC, Storage object, realtime channel, export and sync query has complete tenant isolation.

Required follow-up:
- Build a table/RPC/Storage/RLS matrix.
- For every resource, test School A read/write against School B records using authenticated users from both schools.
- Check indirect paths: joins, views, RPC parameters, Storage paths, signed URLs, exports, audit events, and realtime subscriptions.
- Keep school identity server-derived from the authenticated active membership wherever possible; never trust a caller-provided school ID as authorization.

## 3. Architecture decisions for V1.1

1. **LTC remains the first and only pilot tenant.** Multi-school commercial onboarding, billing and subscription management are out of scope.
2. **Tenant isolation is a foundation requirement.** New backend records and operations must be school-scoped and server-authorized.
3. **Do not introduce a client-selectable school switcher yet.** First design and test safe tenant binding, session lifecycle and local data partitioning.
4. **Do not rewrite historical migrations.** New schema changes must be additive, ordered, replayable from an empty database, and tested against an upgrade path.
5. **Preserve existing LTC data.** Any Room migration must be non-destructive and tested from every supported prior schema.
6. **Keep offline behavior explicit.** Cached identity data may support approved offline workflows only under defined freshness and device-session policies. Sensitive writes must be revalidated by the server during sync.
7. **No silent conflict resolution.** Any destructive or security-sensitive conflict must have a defined policy and auditable outcome.
8. **Production must fail closed.** Missing remote configuration, invalid school membership, stale authorization or unknown policy must never fall back to permissive local behavior.

## 4. V1.1 work packages and exit criteria

### V1.1-A — Foundation and tenant safety
- Trace production dependency injection and remote backend construction.
- Inventory every Room entity, DAO, Supabase table, RPC, Storage bucket and sync operation.
- Define canonical tenant context and session lifecycle.
- Produce the complete RLS/role/tenant matrix and cross-tenant negative tests.
- Enable Room schema export and migration validation without modifying historical migration files.
- Document backup, restore, device replacement and account revocation procedures.

**Exit:** release composition is proven to use the authenticated remote backend; tenant-boundary tests pass; migration replay and supported Room upgrade tests pass.

### V1.1-B — Student records and card lifecycle
- Fix and reproduce the student-registration crash using a captured stack trace.
- Verify student import validation, duplicate handling and transactional rollback.
- Define the source of truth between student and profile tables.
- Complete card issuance, revocation, replacement and reprint lifecycle tests.
- Verify photo upload/download, local cache retention and recovery.

**Exit:** student CRUD/import and card lifecycle pass automated tests and physical Android acceptance without data loss.

### V1.1-C — Daily operations and sync
- Specify and test gate, meal, attendance and exam operational workflows against school-approved policy.
- Complete durable storage and sync for currently in-memory workflows before presenting them as persistent.
- Add idempotent retries, cursor-based incremental sync, observable errors and explicit conflict handling.
- Verify offline operation, stale-cache denial, reconnection and duplicate prevention.

**Exit:** each supported workflow passes role-based online/offline tests and reconciles correctly after reconnect.

### V1.1-D — Privacy, usability and release acceptance
- Minimise role-specific local PII.
- Validate backup/restore and device-loss procedures.
- Review export permissions and data contents.
- Test supported Android versions and low-resource devices.
- Complete accessibility, navigation and operational usability review with school staff.

**Exit:** security, recovery, device compatibility and school acceptance evidence are recorded.

## 5. Immediate blockers and unresolved questions

These are investigation items, not assumptions to code around:

- Which concrete `RemoteCloudDataSource` is injected in the release application graph?
- Does every backend table and Storage object have complete school isolation, including indirect access paths?
- Which local entities and pending-change payloads need tenant identity or tenant-bound partitioning?
- Which Room schema versions are in actual use on deployed devices, and what is the safe upgrade path from each?
- Which exact SQL migration files are present in the integration baseline? Several migration paths surfaced by default-branch code search returned 404 when fetched from the integration branch, so migration parity must be verified from the target branch itself.
- Does pending-change accounting include every entity type under every role? The inspected DAO excludes fee rows from its general count and sync handles those only under a privileged Admin path.
- Is the pending queue intended to preserve each mutation payload or only the latest state per record? The current dispatcher reads current Room rows rather than replaying queued JSON payloads for student/card mutations.
- What is the canonical source of truth for student profile fields duplicated across local tables?
- What is the approved conflict policy for simultaneous student edits and for append-only operational events?
- Which workflows currently exist only in memory, and which are required for V1.1?
- What is the approved offline session and cache-freshness policy for each staff role?

## 6. Explicitly out of scope

- Subscription billing, payment collection and commercial onboarding.
- Configurable meal periods (planned for V1.2).
- Enabling additional staff roles without a complete approved permission model.
- Broad UI redesign before workflow and navigation evidence is collected.
- Destructive schema cleanup or historical migration rewriting.
- Production database writes or migrations during this audit.

## 7. Audit limitations

This document is based on static source inspection of the named integration baseline. It does not establish that the code is currently deployed, that a live database matches the repository, that all backend policies pass, or that a physical device behaves as expected. Those claims require separate CI, staging, and physical-device evidence.
