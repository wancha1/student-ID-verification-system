# T1 — Scholink release-candidate consolidation

## Candidate
Branch: `integration/scholink-t1-release-candidate`

Base commit: `c7259a57cfa60e250abc01cea247da8eab24718d` (PR #106 head before this evidence note).

## Included work
- PR #106 registration-approval candidate, including its issuer-enrollment, meal-sync, and card-related migrations.
- PR #105 meal-date canonicalization and Africa/Kampala calendar-boundary migration. The migration content matches PR #106's existing migration; no duplicate migration was added.
- PR #101 frosted navy login implementation. The login source file is identical on the candidate.
- PR #107 student-form layout fix and its four Compose regression tests, already present on the candidate.
- PR #95 emulator readiness script and shell preflight regression tests.
- CI concurrency isolation equivalent to commit `c33a7b1`, plus an explicit non-zero instrumentation-result gate.

## Verification status
CI must complete on this exact candidate head. Required evidence includes all jobs successful, Android instrumentation count greater than zero, canonical migration replay, PostgreSQL integration tests, and real-token staging role tests. Cancelled, skipped, or incomplete runs are not passes.

## Safety
No merge to `main`, no deployment, no live database migration, no history rewrite, and no edits to existing migration files. Synthetic/staging data only.
