# Scholink V1 Gate Policy

Status: V1 product default approved by the project owner on 2026-12-24.
Scope: LTC pilot; this policy does not replace school leadership's authority or existing safeguarding procedures.

## Decision

Scholink Gate is an identity-verification and movement-audit tool in V1. It does not independently decide who may leave or enter school grounds.

For a scan to be recorded as a verified identity, the system must:
- authenticate the signed V2 QR credential and trusted issuer;
- confirm that the card is active and the student record exists and is active;
- enforce the authenticated Gate role and school-tenant boundary;
- record the direction (ENTRY or EXIT), timestamp, student/card references, officer, station, and online/offline state.

A successful identity check records the movement event and presents the officer with an identity-verified result. The officer follows LTC's existing entry, exit, boarding, safeguarding, and visitor procedures for the actual movement decision.

## Explicit prohibitions

- Fee status, outstanding balances, day-scholar/boarder classification, and meal eligibility must not automatically deny Gate verification or movement.
- A valid QR identity check must not be presented as proof that school leadership has granted an exception or special permission.
- Invalid, expired, revoked, inactive, or untrusted credentials must fail closed and be referred to Administration.
- Gate officers cannot change student records, fee status, meal eligibility, or issuer trust.

## Audit semantics

The app must distinguish identity verification from a human movement decision. Gate logs should state that identity was verified and movement was recorded for audit; they must not label the event as an automatic institutional permission decision. ENTRY and EXIT must be stored as separate direction values.

Offline scans may be recorded locally and marked pending synchronization. They must retain the same credential, card-lifecycle, role, and tenant checks; offline status must be visible to the officer.

## Future policy configuration

A later version may implement explicit school-configured movement rules (for example, boarding-house exeat checks or approved time windows). Such rules require documented LTC leadership approval, server-side enforcement, an auditable policy version, and tests for both online and offline behavior. They are not implicit V1 defaults.
