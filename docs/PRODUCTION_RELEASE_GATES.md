# Production release gates

Scholink production APK generation is separate from database deployment. The APK workflow must never apply migrations or write application data.

## Required checks

1. CI must complete successfully for the exact source commit being released.
2. Authenticated Supabase role-boundary tests must pass for that exact commit. These tests write synthetic fixtures to the isolated staging project and can leave immutable audit history; they are therefore opt-in rather than automatic.
3. The production release workflow accepts only semantic-version tags (`vMAJOR.MINOR.PATCH`) or manual dispatches from `main` / `release/*`.
4. The release workflow verifies the permanent Android signing certificate against the protected expected SHA-256 fingerprint.
5. The production environment's approval controls and all required signing secrets must be configured.
6. Physical-device acceptance must be completed and recorded using [DEVICE_ACCEPTANCE_TESTS.md](DEVICE_ACCEPTANCE_TESTS.md).

## Current staging parity

The isolated staging project has the following later migrations applied and read-only verified:

- `20261213100000_scholink_read_meal_resolution_receipt_id.sql`
- `20261213110000_scholink_meal_resolution_actor_snapshots.sql`
- `20261213120000_scholink_require_active_issuer_challenge_membership.sql`

This confirms schema parity for these migrations only. It does not replace the authenticated staging role-boundary test, which remains a separate opt-in test that writes synthetic records and audit history. Do not run it without explicit authorization. Physical-device acceptance also remains required before a pilot or production release.

## Running the staging role-boundary test

Use GitHub Actions → CI → Run workflow. Select the exact release commit/ref and set `allow_staging_writes` to `true` only when authorized to write synthetic test data to isolated staging. The production APK workflow checks that this manual run completed successfully for the exact same commit.

Do not run this test against production. It is not read-only.

## Database deployment

The production APK workflow does not deploy database migrations. Migration deployment requires a separate reviewed change, an explicit deployment authorization, verified migration parity, and a tested rollback/recovery plan. Never infer deployment approval from a successful APK build.

## Current acceptance boundary

A successful CI emulator run is not physical-device acceptance. Camera focus/exposure, CameraX lifecycle and permissions, printed QR readability, card activation, photo retrieval, and two-device offline-to-online behavior still require real-device testing with synthetic records.
