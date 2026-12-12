# T3c safety rule: HTTP errors are not rejection receipts

## Change

Android never maps an HTTP status code alone to `REJECTED_BY_SERVER`. HTTP failures remain `RETRYABLE_FAILURE`. A meal enters the rejected-meal review queue only when `scholink_insert_meal_with_receipt` returns an explicit structured `REJECTED_BY_SERVER` result with a non-empty server-issued receipt ID.

## Consequence

Authorization failures (including HTTP 403), expired sessions, rate limits, timeouts and server errors cannot be presented to administrators as confirmed business-rule rejections. Only definitive validation failures handled inside the meal RPC create receipts.

## Verification boundary

Static classifier and response-contract checks are present. Android tests and PostgreSQL receipt tests have not been executed locally. The source workflow is wired to run them in CI; until those runs pass, this behavior is source-reviewed rather than runtime-verified.
