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
- The canonical initial schema uses composite tenant keys for students, private student profiles, cards, gate logs and meals. Private-profile/card/meal foreign keys include the school ID, which is a sound backend tenant-integrity pattern.
- The initial Storage policy scopes student-photo paths by the first folder segment (school ID) and requires an active membership in that school. It permits all active school staff to read photos, while only Admin/Head Teacher can upload, update or delete them. Whether Gate and Meal staff need photo access should be an explicit privacy decision.
- The initial schema also enables RLS on the core tables and uses a server-side \`private.is_active_staff\` predicate. Later migrations expand tables and roles, so a complete policy inventory must include every subsequent migration, not only the bootstrap schema.
- The inspected Supabase adapter explicitly scopes several reads and writes with the configured LTC `schoolId` and checks the active membership for that school.
- The backend adapter contains role allowlists for different data paths; some paths reference legacy roles that the documented V1 Android allowlist does not enable. These boundaries need reconciliation rather than assumption.
- This is a useful backend foundation. It is not proof that every table, RPC, Storage object, realtime channel, export and sync query has complete tenant isolation.

Required follow-up:
- Build a table/RPC/Storage/RLS matrix.
- For every resource, test School A read/write against School B records using authenticated users from both schools.
- Check indirect paths: joins, views, RPC parameters, Storage paths, signed URLs, exports, audit events, and realtime subscriptions.
- Keep school identity server-derived from the authenticated active membership wherever possible; never trust a caller-provided school ID as authorization.

### F. Migration and release-baseline integrity

Evidence:
- The integration PR #93 records 27 migration files, including the bootstrap school schema, role/policy changes, security guardrails, append-only audit events, issuer lifecycle, and LTC school seed.
- The integration migration list includes \`20261124130000_security_integrity_guardrails.sql\`, whose own header explicitly says it is source-controlled only and has not been applied to any database.
- PR #93's historical read-only staging inspection recorded two missing schema effects: the RLS auto-enable event trigger migration and the \`ltc_school_01\` seed row. It also recorded three migration ledger versions that had been renumbered. The PR explicitly documented an operator-only reconciliation plan and stated that no repair/up command had been executed.
- V1.0 meal entitlement work is in separate draft PR #96, and the ID-printing work is in separate draft PR #97. Neither is part of the integration base used by this audit branch. PR #96 therefore must be reconciled into the V1.0 release baseline before claiming meal eligibility is included in that baseline.

Implication:
- Repository migration replay, staging migration ledger, and live production schema are separate sources of truth. A green empty-database replay does not prove the staging or production project has the same schema.
- Before V1.1 feature work, establish one canonical integration base that accounts for unfinished V1.0 PRs without merging them blindly or losing their independent review history.

Required follow-up:
- Compare every migration filename and blob SHA on the target branch with the canonical migration set from PR #93.
- Run empty-database replay and staging schema/ledger inspection as separate checks; do not execute repair/up operations as part of this audit.
- Reconcile PR #96 and #97 status and dependency order before selecting the V1.1 development base.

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
- Which exact SQL migration files are present in the integration baseline? PR #93 records the canonical 27-file set, but the current integration branch must be compared by exact filename and blob SHA before any migration is applied.
- What is the current staging/production migration ledger and schema state? PR #93's staging snapshot recorded missing schema effects and ledger renumbering; no repair or migration-up action was executed in that PR.
- What is the final V1.0 baseline after PR #96 meal entitlements and PR #97 printing are reviewed? Both are separate drafts and not included in this audit branch's base.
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


## 8. Role-by-role RLS, RPC and Storage review

This pass inspected the canonical bootstrap and the later role-boundary, issuer-lifecycle, event-sync and academic-audit migrations on `integration/scholink-pr86-92-release`. This is a source-policy review, not a live-project policy simulation.

### Effective V1 role matrix from the final migration sequence

| Resource | Admin | Head Teacher | Gate Officer | Meal Staff | Enforcement notes |
|---|---|---|---|---|---|
| Schools | Read own active school | Read own active school | Read own active school | Read own active school | Membership predicate also requires active school. |
| Staff memberships | Read own school; create/update other members | Read own profile | Read own profile | Read own profile | Admin cannot update own membership through these policies. |
| Student roster | Read/write | Read | Read, subject to school privacy migration flag | Read, subject to school privacy migration flag | Student insert/update are Admin-only. |
| Private student profile | Read/write | Read-only | No access | No access | Later role-hardening migration narrows writes to Admin. |
| Cards | Read/write | Read | Read | Read | Admin update policy also prevents reactivating a non-active card. |
| Gate logs | Read/write | Read | Read/insert | No access | Gate insert is allowed by RLS; the insert RPC is SECURITY INVOKER. |
| Meal records | Read/insert | Read | No access | Read/insert | The base integration branch does not itself enforce meal entitlement on insert; PR #96 adds that enforcement separately. |
| Student photos | Read; upload/update/delete | Read | Read | Read | Final V1 hardening restricts writes to Admin, while read remains available to every active staff role. |
| Trusted issuer public keys | Read/revoke | Read | Read | Read | Admin-only lifecycle changes; client enrollment was removed in the later lifecycle migration. |
| Issuer lifecycle events | Read | Read | No access | No access | Append-only table; server trigger records lifecycle changes. |
| Attendance audit events | Read | Read | No access | No access | SQL also permits Teacher and Director of Studies, roles not enabled by the four-role Android V1 authenticator. |
| Exam exception audit events | Read | Read | No access | No access | SQL also permits Bursar and Exam Staff, roles not enabled by the four-role Android V1 authenticator. |

### RPC and trigger review

- `scholink_insert_gate_log_once(jsonb)` and `scholink_insert_meal_once(jsonb)` are SECURITY INVOKER functions. They use conflict-safe inserts, and RLS still checks the active membership and role for the supplied `school_id`. This is preferable to a SECURITY DEFINER bypass.
- Those two RPCs accept caller-supplied row snapshots. The inspected policies establish school/role membership, but do not independently prove that the supplied student/card identifiers and descriptive fields match the authoritative student/card records. Gate-event integrity therefore needs server-side validation or a deliberately documented trust boundary; a permitted Gate Officer could otherwise submit a fabricated same-school event snapshot. Meal row validation must likewise be checked against the entitlement enforcement added in PR #96.
- The exam decision RPC is SECURITY INVOKER, restricts decisions to Admin/Head Teacher, locks the target row, permits an identical retry as a no-op, and rejects a second conflicting final decision. A trigger independently checks the decision actor against `auth.uid()`.
- Attendance and exam audit rows are written by SECURITY DEFINER triggers. Authenticated clients receive SELECT only; direct INSERT/UPDATE/DELETE/TRUNCATE privileges are revoked, and UPDATE/DELETE triggers reject mutation. This is a sound append-only pattern for ordinary authenticated clients.
- Trusted issuer lifecycle changes are Admin-only and produce immutable lifecycle events. The original authenticated enrollment policy is removed by the later lifecycle migration; the earlier UI path that assumed direct client enrollment must not be restored without a server-authorized enrollment design.
- The student school-change trigger blocks unapproved changes to `school_id`; cross-school transfer needs an explicit privileged workflow rather than a client-side update.

### Storage and privacy findings

- The private `student-photos` bucket is school-path scoped: the first path segment is checked against active staff membership, and the expected filename is `photo.jpg`. The final V1 role-hardening migration permits only Admin photo writes.
- Every active staff role can still read student photos. That includes Gate Officer and Meal Staff. This is broader than the private student-profile table's Admin/Head Teacher read policy. Decide whether operational photo access is necessary for each role and test signed-URL/object access, not just table RLS.
- The school-exports bucket is private and has no authenticated client policy in the inspected storage hardening migration; a future export workflow needs a narrowly scoped server-side authorization path.
- The path policy checks that a second path segment exists; it does not itself prove that the supplied student ID belongs to the school. The application should use canonical object paths, and an integrity check tying the path's student ID to a real same-school student would strengthen the policy.

### Confirmed cross-role mismatch

The SQL history contains additional academic roles (Teacher, Director of Studies, Bursar and Exam Staff) in academic table/event policies, while the Android V1 authenticator only accepts Admin, Head Teacher, Gate Officer and Meal Staff. Treat those SQL roles as dormant/reserved until there is a complete authentication, membership-management, UI and permission model. Do not expose them by merely expanding the Android allowlist.

### Migration comparison status

PR #93 documents that the integration tree retained the same 27 canonical migration paths and blob SHAs as the PR #86 base, with no historical migration edited, added, removed or renamed during that integration. The current integration tree contains the later security/seed migrations described in that PR. This audit has not independently re-fetched and recomputed all 27 base-vs-integration blob hashes in this pass; the PR #93 comparison remains the recorded evidence and must be re-run before any migration operation.

The recorded staging caveats remain material: the `ensure_rls` event-trigger effect and `ltc_school_01` seed row were reported missing, and three later ledger versions were renumbered. No repair/up action is authorized or performed here.


## 9. V1.0 branch reconciliation and release dependency review

### Branch topology

Both V1.0 feature branches are direct descendants of the same integration base commit `b28c92d3bb27911e03a22eedb68b73ce71ed7fae`; neither branch is behind that base.

| Work | Branch | Relationship to integration base | Current validation evidence |
|---|---|---|---|
| Meal eligibility PR #96 | `feat/v1-admin-meal-eligibility` | 51 commits ahead, 0 behind; feature diff currently touches 18 files | CI run #2051 passed on earlier commit `41e11a12...`; PR description explicitly says latest changes are not yet CI-verified. |
| ID printing PR #97 | `fix/v1-student-id-printing` | 3 commits ahead, 0 behind; three printing UI files changed | CI run #2076 passed on head `635cf603...`; physical printer/CR80/duplex/photo/QR acceptance remains outstanding. |
| V1.1 audit PR #99 | `planning/v1.1-architecture-audit` | 6 commits ahead, 0 behind; documentation-only | CI run #2083 passed on audit head `82ce09b8...`; this validates the workflow, not application release readiness. |

The meal branch's 51 commits reflect its accumulated branch history, not 51 files of new functionality. The current compare reports 18 changed files. The printing branch changes a separate set of three UI files; there is no direct file overlap in the current compare results. That reduces obvious textual conflict risk, but does not replace a combined build/test after integration.

### Critical meal-sync defect found during branch review

The meal migration's `scholink_insert_meal_once(jsonb)` RPC returns a boolean indicating whether a new row was inserted. A duplicate is intentionally handled with `ON CONFLICT DO NOTHING`, which returns `false`.

However, `SupabaseCloudBackend.pushMealRecords()` invokes that RPC and discards its returned boolean. `SyncManager` then marks every meal in the submitted batch as synced whenever the RPC call itself returns successfully.

Consequence: if two devices record the same student/meal/date concurrently, the server can accept the first and ignore the second as a uniqueness conflict, while the second device is still told its record synced. The duplicate is silently treated as success rather than surfaced as an idempotent replay or rejected duplicate. This undermines audit accuracy and reconciliation. Fix this before V1.0 pilot: define the expected behavior for same event ID retry versus distinct event IDs for the same student/meal/date; inspect the RPC result; only acknowledge records whose outcome is explicitly accepted; and surface duplicate conflict distinctly. Add a two-device PostgreSQL integration test that asserts exactly one canonical serving and verifies the second client receives the intended outcome.

The latest meal-branch test `MultiDeviceOfflineDuplicateAuditTest` now asserts offline scans remain `POLICY_PENDING` and do not issue unapproved claims. This is a useful fail-closed test, but it does not test concurrent duplicate submissions against PostgreSQL or the boolean result/acknowledgement path described above.

### Recommended dependency order

1. Keep PR #96 and #97 open and unmerged while defects are fixed and validation is refreshed.
2. Fix the meal RPC result handling and add server-backed concurrency/duplicate tests. Run the full CI suite on the actual latest meal branch head, not the older #2051 commit.
3. Run combined integration validation with both branches present: debug/release compile, unit tests, migration replay, PostgreSQL integration, authenticated role-boundary tests, and Android 11 emulator install/launch. Resolve any overlap or migration ordering issue discovered.
4. Complete physical Android 11 acceptance for Admin entitlement assignment, Meal Staff eligible/ineligible scans, fresh/stale offline snapshot behavior, online sync, and printing.
5. Complete printer acceptance separately: CR80 dimensions, duplex alignment, photos, QR scan reliability, and no blank trailing page.
6. Only after those gates pass, select the combined V1.0 baseline for V1.1 development. Do not use the separate release-readiness branch as a shortcut: it is diverged (37 commits ahead and 227 behind this integration base) and changes a broader set of app, workflow and migration files. It requires a dedicated review/rebase plan rather than direct adoption.

No merge, branch retarget, migration execution, database write, deployment, or payment action was performed in this reconciliation pass.
