# LTC Student Access — Device Acceptance Checklist

## Test environment

The app's current Android minimum SDK is 26 (Android 8.0). Use at least two physical Android devices, preferably on different Android versions and with different screen sizes. Use test accounts only; do not use real student personal data during acceptance.

Record device model, Android version, app version, APK SHA-256, signing certificate fingerprint, date, tester, and result for each test.

## Automated QR decoder coverage

The Android instrumentation suite also runs the production `QrCodeGenerator` output through Google ML Kit's QR-only barcode decoder, the same decoder library used by `QrBarcodeAnalyzer`. It checks exact payload recovery for the production 500 px QR and the 280 px printed-card resolution, both without a center logo.

This is an image-decoder integration check on the CI emulator. It does **not** establish camera focus/exposure, CameraX frame delivery, permission handling, scan-to-student lookup, card activation, printed-card readability, or physical-device reliability. Those checks below remain mandatory.

## Camera failure and recovery checks

- [ ] Deny camera permission on first request; verify the permission explanation and Grant Camera Permission action appear without a crash.
- [ ] Grant permission after initially denying it; verify the scanner attempts camera startup.
- [ ] Revoke camera permission in Android Settings while the app is backgrounded; return to the scanner and verify it updates to the permission-required state.
- [ ] Cause camera startup/provider failure (for example, another app holds the camera); verify a generic, actionable error appears and no raw exception or stack detail is shown.
- [ ] Cause camera binding failure where reproducible; verify the same safe error state appears.
- [ ] Tap Retry camera after the failure condition is removed; verify provider initialization and camera binding are attempted again.
- [ ] Toggle flashlight on a device with and without a flash unit; verify unsupported flash does not crash scanning.
- [ ] Navigate away from the scanner during preview/analysis; verify camera use stops and no analyzer callback is delivered after disposal.
- [ ] Repeat scanner open/close at least 10 times; verify no camera-in-use lockup, executor leak symptoms, or crash.

## Required tests

### Installation and identity
- [ ] Fresh install succeeds on Android 8.0+.
- [ ] App launches without a crash.
- [ ] Package identity is `com.scholink.app`.
- [ ] App icon, name, school branding, and version are correct.
- [ ] Production APK signature is valid.
- [ ] Installing a newer APK signed by the same key updates the existing install without clearing Room data.

### Authentication and session security
- [ ] Valid Admin credentials open only the Admin interface.
- [ ] Valid Head Teacher credentials open the Head Teacher interface.
- [ ] Valid Gate Officer credentials open the Gate interface.
- [ ] Valid Meal Staff credentials open the Dining interface.
- [ ] Invalid password is rejected with a useful message.
- [ ] Unknown, inactive, and wrong-school memberships are rejected.
- [ ] Logout clears the authenticated session.
- [ ] Revoking a staff membership blocks access after the next server validation.
- [ ] Login fields remain readable in both light and dark system themes.
- [ ] Forgot-password assistance opens the configured administrator contact path and does not expose passwords.

### Role boundaries
- [ ] Admin can manage student records and cards.
- [ ] Head Teacher sees oversight information and cannot perform restricted Admin actions.
- [ ] Gate Officer can scan and record gate decisions but cannot manage student records or cards.
- [ ] Meal Staff can record meal service but cannot access Admin-only student management.
- [ ] A role cannot gain additional permissions by changing local UI state or client metadata.

### QR and gate operation
- [ ] Valid active card is identified correctly.
- [ ] Invalid QR is rejected.
- [ ] Unknown student/card is rejected.
- [ ] Lost, replaced, revoked, or deactivated card is rejected.
- [ ] Gate decision records the correct officer, time, direction/location, and reason.
- [ ] Offline scan uses the last successful local sync and clearly indicates offline decision state.

### Meal operation
- [ ] Meal Staff can record a valid serving.
- [ ] Duplicate serving for the same student, meal type, and date is blocked across two devices.
- [ ] Meal Staff cannot edit student records or card status.
- [ ] Meal history synchronizes to the second device after network recovery.

### Offline and multi-device behaviour
- [ ] Download/sync the roster on Device A.
- [ ] Disconnect Device A from the network and verify an authorized test card.
- [ ] Confirm the event is queued locally and no data is silently lost.
- [ ] Reconnect and confirm queued events upload once.
- [ ] Device B receives the synced records.
- [ ] Conflict handling does not overwrite newer server data with stale data.
- [ ] Photo upload/download works with a private bucket and authorized staff only.

### Accessibility and reliability
- [ ] Login fields, labels, hints, and buttons are readable in light and dark themes.
- [ ] QR scanner permission denial is handled without a crash.
- [ ] Camera scanning works in normal indoor lighting.
- [ ] Navigation, Android Back, lock, and logout behave consistently.
- [ ] App survives process death and restores only a server-validated staff session.
- [ ] No critical crash, ANR, or unhandled exception during the test run.

## Acceptance rule

Do not mark a test as passed based only on source-code inspection or GitHub emulator CI. Physical-device tests must be performed on actual devices, and the results must be recorded. Any failed security-boundary test blocks release.
