# Scholink V1: Classes, streams and bulk student management

## Supported Ugandan academic structure

- Primary: P1–P7. Primary stream labels are school-configurable (for example A, B, C, D or locally used names); the migration seeds A–D as a starting catalogue.
- O-Level: S1, S2, S3 and S4; each class has streams A, B, C and D.
- A-Level: S5 and S6; each class has Science 1, Science 2 and Arts.
- Class and stream records have permanent UUID primary keys scoped to a school.
- A student references a class ID and a stream ID. The database enforces that the stream belongs to the same school and class.

The academic level is catalogue metadata, not an authorization boundary. School IDs, active staff memberships and PostgreSQL RLS remain the security boundary.

## Migration strategy

Migration `20261222100000_scholink_school_classes_and_streams.sql` creates normalized class and stream tables, seeds the standard secondary structure for existing schools, adds nullable student references, and backfills only unambiguous legacy values. Migration `20261228100000_scholink_primary_school_classes.sql` adds the PRIMARY academic level, seeds P1–P7 for schools that exist when it is applied, and allows school-specific primary stream labels. Both migrations are additive; existing text columns and historical migrations are retained.

The nullable student references are deliberate for a safe rollout: existing records with missing or non-standard legacy stream values remain readable and can be reconciled. Do not make the references mandatory or remove legacy columns until unresolved legacy rows have been reported and the full registration, edit, sync, import and export paths have been validated.

**Provisioning note:** the P1–P7 seed applies to schools that exist when the migration runs. A future tenant-provisioning workflow must create its primary catalogue explicitly; creating a school row alone does not seed its classes.

## Android and data-flow requirements

1. Sync the school's class/stream catalogue before registration; cache it for offline use.
2. Use the same class and dependent-stream selectors for primary and secondary catalogues. Do not hardcode S1–S6 in the Android form or import validator.
3. Ensure changing class clears the selected stream.
4. Persist class/stream IDs in student domain, Room, Supabase payloads and outbox snapshots while retaining display labels for older records.
5. Add roster filters and stable sorting by class, stream, admission number and name.
6. CSV/XLSX import must resolve class and stream against the active school's catalogue, with preview, row-level validation, duplicate admission-number detection, idempotent batch IDs, resumable batches and a final success/failure report. Never silently skip rows.
7. Do not import student photos through the spreadsheet; photo attachment remains a separate protected workflow.
8. Verify that class-wise exports preserve the selected class and student class/stream labels.

## Future versions (not part of V1)

Timetables, teacher accounts, subject allocation, reminders, chat and alerts are explicitly deferred.
