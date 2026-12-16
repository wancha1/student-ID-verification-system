# ORRDA-1F — Local School-Level Data Isolation Audit

**Status: AUDIT COMPLETE; EXPLICIT LOCAL TENANT BOUNDARY NOT IMPLEMENTED**  
**Audited source baseline:** `5fc7b69e5e9c0b3fb320b3af24530cdabc233e10`  
**Scope:** Room student/profile/card/scan/outbox records, DAO access patterns, app database lifecycle, and remote school binding.  
**Safety:** no live database access, no deployment, no applied migration changes.

## Findings

### F1 — Core local records do not carry a school identifier (HIGH for multi-school/shared-device use)

The audited Room entities for students, student profiles, cards, and gate scan logs identify records by their local primary keys and relationships; they do not carry a `schoolId` column. The pending-change queue also has no school identifier. Their DAOs query by record ID or return all rows without a school predicate.

This means the local database itself cannot prove that a row belongs to the currently authenticated school. Local isolation is currently implicit in the installation/configuration boundary, not enforced by each row and query.

### F2 — Remote backend is configured with a fixed school ID (MEDIUM; deployment model dependency)

The Supabase adapter uses a configured school ID (`SCHOLINK_LTC_SCHOOL_ID`) and includes that school ID in remote query/write paths. This is compatible with a dedicated single-school installation. It is not evidence that a single local database can safely switch between schools or serve multiple school tenants.

### F3 — Local persistence lifecycle does not demonstrate tenant-switch isolation (HIGH for shared devices)

The Room database is a singleton local store. The audited code does not demonstrate a school-scoped database namespace, a tenant-switch transaction, or a verified purge/quarantine of the prior school's cached records and pending outbox before a different school context can be activated.

If the deployment model ever permits school switching or shared-device multi-tenancy, a new school context could otherwise encounter prior local records or queued mutations unless this transition is explicitly blocked or isolated.

### F4 — Local card/QR resolution has no school predicate (HIGH for multi-school/shared-device use)

Card lookup resolves by card identifier/ID and then joins to a student by local IDs/numbers. Without a school ID on both records and tenant-scoped DAO queries, the local store cannot independently reject a cross-school record collision or stale row from a different tenant.

## Deployment interpretation

For the current LTC pilot, the app appears configured as a dedicated single-school installation. Under that narrow deployment model, a separate Room database per installation plus a fixed school ID can be an acceptable boundary **only if** account/session switching to another school is impossible and installation identity is enforced.

That restriction is not equivalent to explicit tenant isolation. Do not advertise multi-school/shared-device support or reuse the same local database for another school until this audit's remediation and tests are complete.

## Required remediation

1. Add `schoolId` to all school-owned local entities, including students, profiles, cards, scan logs, meal/attendance/exam records, and pending changes where applicable.
2. Add school-scoped indexes and DAO predicates; ensure every lookup, list, update, delete, and sync query is scoped to the active school.
3. Bind the active school context to authenticated membership and the configured remote school ID; reject any mismatch before reading or writing local/remote data.
4. On school-context change, block operation until the prior context is safely isolated. Prefer separate database files/namespaces per school; otherwise use a transactionally enforced tenant-switch procedure that quarantines/clears prior rows and pending mutations without silently discarding unsynced work.
5. Ensure outbox dispatch can only send mutations whose school ID matches the authenticated active membership and server-side RLS scope.
6. Add additive Room migrations only; do not edit already-applied migrations.

## Acceptance tests

1. Seed two synthetic schools with overlapping student/card IDs; every local DAO query must return only the active school's rows.
2. Attempt a school-A pending mutation while authenticated as school B; dispatch must reject before any remote call.
3. Switch school context with pending school-A work; app must isolate or block the switch and must never relabel A's queue items as B.
4. Verify card QR resolution, student joins, photos, gate logs, meals, and reports are school-scoped.
5. Verify database migration preserves existing LTC rows by assigning only the explicitly configured LTC school ID; ambiguous rows must not be silently assigned.
6. Verify logout/re-authentication and process restart cannot expose prior-school cached data.
7. Verify RLS and client checks both reject cross-school access; client filtering alone is not a security boundary.

## Current disposition

- Source audit: complete.
- Local tenant-key/query remediation: **NOT IMPLEMENTED**.
- Multi-school/shared-device isolation: **NOT VERIFIED; DO NOT CLAIM SUPPORTED**.
- Current dedicated LTC installation boundary: **CONDITIONAL**, subject to proof that school switching is impossible and remote membership/school binding is enforced.
- Pilot gate: **BLOCKED** for any deployment that permits multiple schools on one installation; LTC pilot still requires end-to-end release checks.
