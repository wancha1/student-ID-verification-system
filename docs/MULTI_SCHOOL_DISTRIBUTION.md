# Scholink multi-school distribution

## Operating model

Scholink is being prepared for one shared Android codebase and one shared Supabase project serving multiple school tenants. Each school's records must remain separated by the `school_id` boundary enforced by PostgreSQL policies and authenticated staff membership. **This is not yet an approved multi-school production service:** the current production project is documented as the Lira Town College deployment and contains only the LTC tenant. Do not onboard another school until the consolidated release candidate passes the cross-school tests and production tenant provisioning is reviewed.

The current distribution mode is **one school-configured APK per school**, built from the same source repository. It is not a separate codebase or Supabase project per school.

## Academic catalogues

The class catalogue must support both Ugandan primary and secondary schools:

- Primary: P1–P7, with stream labels configured by each school. A–D are seeded as a starting set; schools may use their own labels.
- O-Level: S1–S4, streams A–D.
- A-Level: S5–S6, streams Science 1, Science 2 and Arts.

Class and stream UUIDs are school-scoped. The app must resolve student class/stream references from the authenticated school's catalogue; it must not infer authorization from a class name or school ID embedded in the APK.

## Build a school-specific APK

Release builds must explicitly supply both the provisioned school ID and the school's display name. There is deliberately no production fallback to the staging tenant.

```bash
./gradlew assembleRelease \
  -Pscholink.schoolId=ltc_school_01 \
  -Pscholink.schoolName="Lira Town College"
```

Example for another school after its tenant has been provisioned:

```bash
./gradlew assembleRelease \
  -Pscholink.schoolId=school_002 \
  -Pscholink.schoolName="Example Primary School"
```

The school ID is embedded in `BuildConfig.SCHOLINK_SCHOOL_ID` and used by both staff membership validation and cloud data access. The display name is embedded in `BuildConfig.SCHOLINK_SCHOOL_NAME` and used as the installed Android app label. Debug builds without explicit properties use only the isolated `staging_school_01` tenant and the label `Scholink Staging School`.

## Production release workflow

For a manual production build, use **Actions → Production APK → Run workflow** and enter the provisioned `school_id` and school display name. The workflow builds against the shared production Supabase project and embeds those values in the APK. It still requires successful CI and authenticated staging validation for the exact release commit, plus the existing signing-certificate checks.

For a version-tag release, configure the repository variables `SCHOLINK_RELEASE_SCHOOL_ID` and `SCHOLINK_RELEASE_SCHOOL_NAME` before creating the tag. The workflow fails closed if either value is missing or malformed.

The workflow does not create the school tenant, staff accounts, or subscription. It only builds an APK for an already provisioned tenant.

## Provisioning requirements before distributing an APK

A school-specific APK is not sufficient to create or authorize a tenant. Before distribution, an authorized platform operator must:

1. Create the school row in the shared Supabase project's `public.schools` table using a unique, permanent school ID.
2. Provision the school's Admin and staff Auth accounts.
3. Create active `staff_memberships` rows for those accounts, scoped to that exact school ID and approved roles.
4. Create the school's academic catalogue (P1–P7 or S1–S6, plus its streams) in `school_classes` and `school_streams`. Existing migrations seed schools present at migration time; they do not automatically seed classes for tenants created later.
5. Configure the school's own issuer enrollment and complete cryptographic proof-of-possession on its device.
6. Confirm the school is active and verify that each role can access only its own school's records.
7. Record the subscription status in the platform's billing process. Subscription enforcement is not implemented by this build configuration.

Never put a Supabase service-role or secret key in the APK. The intended shared deployment uses one project URL and publishable key for all schools; PostgreSQL RLS and server-side membership checks remain the security boundary. The current production project URL is still the LTC-configured project, so this build configuration alone does not convert its production tenant setup or authorize onboarding.

## Important limitations

- The current app build is pinned to one school ID. Changing that ID requires building and distributing that school's APK.
- This change does not add a public school registration portal, runtime school switching, self-service tenant provisioning, subscription billing, or school-specific logo/colour themes.
- The Android application ID remains the same. Installing another school's APK over an existing installation updates/replaces the same app package; it does not create a second independent installation on that device.
- A tenant ID in the APK is configuration, not authorization. Never weaken RLS or trust the configured ID without checking the authenticated user's active membership.
- Do not onboard a second school until the shared-project cross-school RLS and authenticated role-boundary tests pass on the release candidate SHA.
