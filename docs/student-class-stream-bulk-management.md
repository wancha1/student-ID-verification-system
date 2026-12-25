# Scholink V1: Classes, streams and bulk student management

## Confirmed academic structure

- O-Level: S1, S2, S3 and S4; each class has streams A, B, C and D.
- A-Level: S5 and S6; each class has Science 1, Science 2 and Arts.
- Class and stream records have permanent UUID primary keys scoped to a school.
- A student references a class ID and a stream ID. The database enforces that the stream belongs to the same school and class.

## Migration strategy

Migration `20261222100000_scholink_school_classes_and_streams.sql` is additive. It creates normalized class and stream tables, seeds the standard structure for existing schools, adds nullable student references, and backfills only unambiguous legacy values. Existing text columns and historical migrations are retained.

The nullable references are deliberate for a safe rollout: existing records with missing or non-standard legacy stream values remain readable and can be reconciled. Do not make the references mandatory or remove legacy columns until the Android registration, edit, sync, import and export paths have been migrated and unresolved legacy rows have been reported.

## Required Android follow-up

1. Add Room entities/DAOs and a versioned Room migration for class and stream records.
2. Sync class/stream catalogues before registration; cache them for offline use.
3. Replace free-text class entry with a class dropdown and dependent stream dropdown.
4. Ensure changing class clears the selected stream.
5. Persist class/stream IDs in student domain, Room, Supabase payloads and outbox snapshots while retaining display labels for older records.
6. Add roster filters and stable sorting by class, stream, admission number and name.
7. Implement CSV/XLSX template import with preview, row-level validation, duplicate admission-number detection, idempotent batch IDs, resumable batches and a final success/failure report. Never silently skip rows.
8. Do not import student photos through the spreadsheet; photo attachment remains a separate protected workflow.

## Future versions (not part of V1)

Timetables, teacher accounts, subject allocation, reminders, chat and alerts are explicitly deferred.
