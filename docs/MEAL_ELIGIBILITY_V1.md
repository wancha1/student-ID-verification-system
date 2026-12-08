# Scholink V1 — Admin-controlled meal eligibility

## Product decision

Scholink V1 supports exactly two serving types: LUNCH and DINNER.
Meal-period configuration is deferred to V1.2.

The Administrator is the sole authority for deciding which students may receive each meal. Meal Staff may verify and record a serving, but may not grant, revoke, or edit eligibility.

Eligibility is independent of school-fee status and boarding/day-scholar status. The app must never infer meal entitlement from either field.

## Admin workflow

1. Open Meal Eligibility from the Administrator area.
2. Search/filter the student register by name, admission number, class, and stream.
3. Select one student or a group of students.
4. Assign Lunch, Dinner, or both. An explicit action is required; no student is eligible by default.
5. Optionally set an effective start date and end date.
6. Review the impact and confirm the assignment.
7. Revoke or amend an assignment later. Preserve the previous decision in an immutable audit history.

Bulk assignment must apply only to the explicitly selected students. It must not silently include newly enrolled students or an entire class unless the Admin explicitly selects that class/group.

## Meal Staff workflow

1. Sign in with the Meal Staff role.
2. Select Lunch or Dinner.
3. Scan the student's active signed V2 card.
4. The verifier checks identity, card lifecycle, current meal entitlement, and duplicate-serving status.
5. Record the serving only when all checks pass.
6. Show a clear denial reason for ineligible students, expired assignments, invalid cards, or duplicate servings.

Meal Staff has read-only access to the entitlement decision. The UI is not the security boundary: server-side authorization must reject entitlement writes from Meal Staff even if a modified client calls the API directly.

## Data and authorization contract

Use a dedicated school-scoped entitlement table, separate from students, student_finances, and meals.

Each entitlement must identify:
- school ID;
- student ID;
- meal type (LUNCH or DINNER);
- eligibility state;
- effective-from and optional effective-until dates;
- actor user ID that made the latest decision;
- decision timestamp;
- sync state in the local Room cache.

Use a unique key on (school_id, student_id, meal_type) for the current entitlement. Keep changes in an append-only event/audit table so revocation or amendment never erases who made the earlier decision.

Required backend operations:
- Admin-only, school-scoped entitlement assignment/revocation operation.
- Meal Staff/Admin read access to current entitlements needed for verification.
- Server-side meal-serving operation that independently checks the active entitlement and the existing unique serving key (school_id, student_id, meal_type, meal_date).
- Server-side actor attribution from auth.uid(); never trust an actor ID supplied by the Android client.

Do not grant direct authenticated INSERT/UPDATE/DELETE on entitlement or audit tables. Use narrowly scoped RPCs with explicit role checks and fixed search_path.

## Offline behaviour

- Room stores a local entitlement snapshot for offline verification.
- Admin changes made offline must be visibly pending and must not be represented as cloud-approved until the server confirms them.
- Meal Staff can only use the latest successfully synchronized entitlement snapshot; show its last-sync time when offline.
- A serving recorded offline is queued with its original student, meal type, date, timestamp, and staff identity.
- On reconnection, the server revalidates entitlement and uniqueness. A rejected event must be surfaced for Admin review; it must not be silently marked synced.
- Do not claim offline revocation is instantaneous. A device that has not synchronized cannot know about a later server-side revocation.

The school must approve the maximum age of an offline entitlement snapshot before production use. Until then, stale or missing entitlement data fails closed.

## Acceptance tests

### Admin authorization
- Admin can assign Lunch to one student.
- Admin can assign Dinner to one student.
- Admin can assign both meals.
- Admin can bulk-assign only the explicitly selected students.
- Admin can amend and revoke an entitlement.
- Every decision records the authenticated Admin and timestamp.
- Head Teacher, Gate Staff, and Meal Staff cannot create, amend, or revoke entitlements through UI or direct API/RPC calls.
- One school's Admin cannot change another school's entitlements.

### Meal Staff verification
- Eligible student can be served Lunch once per school day.
- Eligible student can be served Dinner once per school day.
- Lunch eligibility does not imply Dinner eligibility, and vice versa.
- Ineligible student is denied with no meal record written.
- Expired or not-yet-effective entitlement is denied.
- Duplicate serving is denied across two devices by the database unique key.
- Invalid, unsigned, expired, revoked, or unknown QR credentials are denied.
- Meal Staff cannot change eligibility from the scanner screen or any direct backend call.

### Offline and audit
- Cached eligible student can be evaluated offline according to the school-approved cache-age policy.
- Missing/stale entitlement cache fails closed.
- Offline serving remains visibly pending until server acknowledgement.
- A server-side rejection is visible to Admin and is not counted as a confirmed serving.
- Eligibility history remains available after amendment or revocation.

## Explicit V1 boundary

Included in V1:
- Fixed Lunch and Dinner types.
- Individual and explicit bulk eligibility assignment by Admin.
- Effective dates, revocation, audit history, Meal Staff verification, duplicate prevention, and sync status.

Deferred to V1.2:
- School-configurable meal periods, labels, and schedules.
- Arbitrary additional meal types.

## Release gate

Do not enable meal serving in a production school until the school has approved eligibility ownership, offline cache-age rules, serving correction procedure, and the final meal policy. Passing automated tests alone is not school policy approval.
