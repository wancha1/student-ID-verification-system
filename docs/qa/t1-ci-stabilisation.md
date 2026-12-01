# T1 — CI stabilisation evidence

## Scope
Fix the Android emulator smoke-test invocation on `integration/scholink-pr86-92-release`. No application code, database migrations, production resources, or student data are changed.

## Defect evidence
CI run [46476523791](https://github.com/wancha1/student-ID-verification-system/actions/runs/46476523791) passed Android compilation, Android unit tests, canonical Supabase migration replay, PostgreSQL migration integration tests, and the configured staging role-test job. The emulator step failed with:

```
/usr/bin/sh: 1: Syntax error: end of file unexpected (expecting "done")
```

The runner log showed each line of the multiline `script: |` block being invoked as a separate `/bin/sh -c` command. The `for ...; do` loop therefore reached end-of-input without its `done`.

## Change
Move the unchanged emulator readiness and instrumentation commands into `scripts/android-device-smoke.sh`, invoke that script as one shell command, and add CI validation for the script syntax and workflow wiring.

## Validation status
- Existing Android compile and unit tests: PASS on pre-fix run.
- Existing database migration jobs: PASS on pre-fix run.
- Emulator smoke test: FAIL on pre-fix run; regression fix awaits CI on this PR head.
- Post-fix CI: INCONCLUSIVE until a run completes on the exact PR head.

## Safety
Synthetic/staging-only CI. No production access or writes. No migrations edited. No tests removed, skipped, or weakened. No history rewrite or merge performed.
