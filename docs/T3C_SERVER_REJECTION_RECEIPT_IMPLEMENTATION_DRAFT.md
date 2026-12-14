# T3c server rejection receipt implementation — superseded draft

This document records the initial implementation boundary and is retained for history. Its statements that Android integration and receipt-bound resolution are incomplete are superseded by the current source state described in `T3C_REJECTED_MEAL_RESOLUTION.md`.

The source now includes:

- `scholink_insert_meal_with_receipt(jsonb)` and append-only `meal_sync_rejection_receipts`;
- explicit server-generated `REJECTED_BY_SERVER` outcomes with receipt IDs;
- Android structured-response parsing and Room receipt persistence;
- `scholink_resolve_rejected_meal` receipt validation and a foreign-key reference from the resolution event;
- deterministic new event IDs for corrected/requeued meals;
- CI migration and synthetic SQL test wiring.

Static checks have passed, but PostgreSQL migrations/tests and Android Gradle tests have not been executed for this revision. No live database deployment is authorized by this source change.
