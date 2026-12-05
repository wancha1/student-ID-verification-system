# Scholink issuer proof-of-possession

This workflow completes the approval-to-trusted-key step. It does not make an issuer key trusted merely because Android generated it.

## Protocol

1. Android creates or reuses its non-exportable Keystore key before the request. An active Admin or Head Teacher submits the request through `scholink_request_issuer_enrollment`; the server stores both the SHA-256 device fingerprint and the exact public key plus its SHA-256 fingerprint. Approval is therefore bound to that key.
2. A different leadership role approves the request. The emergency single-Admin exception remains explicitly lower assurance.
3. On the requesting device, `IssuerEnrollmentCoordinator` creates an ECDSA P-256 key in Android Keystore if no issuer alias exists. Existing aliases are never overwritten.
4. The Android client submits the X.509 SubjectPublicKeyInfo public key to `scholink_issue_issuer_enrollment_challenge`.
5. Postgres issues a cryptographically random 32-byte nonce with a 120-second expiry. The row binds the challenge to request ID, school ID, device fingerprint and SHA-256 fingerprint of the public-key DER bytes. Issuing a new challenge consumes older unconsumed challenges for that request.
6. Android signs the domain-separated UTF-8 message:

   ```text
   SCHOLINK-ISSUER-ENROLLMENT-V1
   <challenge_id>
   <request_id>
   <school_id>
   <device_fingerprint_sha256>
   <public_key_fingerprint_sha256>
   <nonce_base64>
   <expires_at_unix_seconds>
   ```

7. The `issuer-enrollment-proof` Edge Function validates the bearer token with Supabase Auth, re-checks the active staff membership and approved request, checks every challenge binding and expiry, then verifies ECDSA P-256 / SHA-256.
8. Android JCA emits ASN.1 DER ECDSA signatures. The Edge Function strictly parses DER and converts the two 32-byte integers to WebCrypto's 64-byte P1363 `r || s` format.
9. The Edge Function calls `scholink_complete_issuer_enrollment_proof` with its service-role credential. Execution is restricted by PostgreSQL function ACLs to `service_role`; authenticated and anonymous roles have no execute privilege. The SQL function locks the challenge and request, rechecks the nonce hash and all bindings, consumes the challenge, inserts the trusted issuer, updates the request to `ENROLLED`, and appends audit events in one transaction.
10. Android activates local card signing only after the server returns the same key ID as its Keystore signer.

## Edge Function secrets

Set these as Supabase Edge Function secrets (never put the service-role key in Android):

- `SUPABASE_URL`
- `SUPABASE_SERVICE_ROLE_KEY`
- `SUPABASE_PUBLISHABLE_KEY` (or `SUPABASE_ANON_KEY`)

The Edge Function is configured for authenticated invocation. It independently validates the access token with Supabase Auth; gateway JWT validation is not treated as the sole authorization check.

## Local verification

- Cryptographic vectors: `deno test --no-check supabase/functions/issuer-enrollment-proof/index_test.ts`
- Canonical database replay: `supabase db reset --local`
- Android: `gradle testDebugUnitTest assembleDebug`
- Staging end-to-end: `node scripts/issuer-enrollment-staging-smoke.mjs` (requires the isolated Admin and Head Teacher CI credentials and the deployed staging migration/function). The script performs dual-role approval, proof completion, replay rejection, V2 QR signing/verification, and revokes its synthetic test key afterward.

The tests cover valid DER signature verification, malformed/non-canonical DER, wrong-key signatures, expired challenges, consumed/replayed challenges, and challenge binding changes.

## Remaining release gates

- Run the Deno tests and full CI on this branch.
- Execute authenticated staging tests using synthetic Admin and Head Teacher accounts and a disposable school tenant. Verify dual-role approval, emergency approval, challenge issuance, key enrollment, duplicate/replay rejection, cross-school denial, and revocation.
- Deploy the Edge Function and apply the migration only to an explicitly authorized staging Supabase project.
- On a physical Android 11 device, request approval, complete proof, issue a signed V2 card, print it, scan it on a separate verifier device, and confirm revocation blocks verification.
- Confirm the school has a recovery and key-rotation procedure before production.

No live Supabase migration or Edge Function deployment is performed by this repository change.
