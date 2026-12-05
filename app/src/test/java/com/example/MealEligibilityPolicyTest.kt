package com.example

import com.example.data.local.MealEligibilityEntity
import com.example.util.QrUnifiedVerifier
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MealEligibilityPolicyTest {
    private fun entitlement(
        isEligible: Boolean = true,
        effectiveFrom: String = "2026-12-01",
        effectiveUntil: String? = null,
        lastSyncedAt: Long = 1_000_000L
    ) = MealEligibilityEntity(
        schoolId = BuildConfig.SCHOLINK_SCHOOL_ID,
        studentId = "student-test-01",
        mealType = "LUNCH",
        isEligible = isEligible,
        effectiveFrom = effectiveFrom,
        effectiveUntil = effectiveUntil,
        updatedBy = "admin-test",
        updatedAt = "2026-12-01T08:00:00Z",
        lastSyncedAt = lastSyncedAt
    )

    @Test
    fun missingSnapshotIsNeverFresh() {
        assertFalse(QrUnifiedVerifier.isMealEntitlementSnapshotFresh(null, now = 1_000_000L))
    }

    @Test
    fun snapshotAtFifteenMinuteBoundaryIsFresh() {
        val now = 1_000_000L
        assertTrue(
            QrUnifiedVerifier.isMealEntitlementSnapshotFresh(
                entitlement(lastSyncedAt = now - QrUnifiedVerifier.MEAL_ENTITLEMENT_MAX_AGE_MS),
                now
            )
        )
    }

    @Test
    fun snapshotOlderThanFifteenMinutesIsStale() {
        val now = 1_000_000L
        assertFalse(
            QrUnifiedVerifier.isMealEntitlementSnapshotFresh(
                entitlement(lastSyncedAt = now - QrUnifiedVerifier.MEAL_ENTITLEMENT_MAX_AGE_MS - 1L),
                now
            )
        )
    }

    @Test
    fun futureDatedSnapshotIsRejected() {
        assertFalse(
            QrUnifiedVerifier.isMealEntitlementSnapshotFresh(
                entitlement(lastSyncedAt = 1_000_001L),
                now = 1_000_000L
            )
        )
    }

    @Test
    fun eligibilityIncludesBothEffectiveDateBoundaries() {
        val startsToday = entitlement(effectiveFrom = "2026-12-01", effectiveUntil = "2026-12-05")
        val endsToday = entitlement(effectiveFrom = "2026-11-20", effectiveUntil = "2026-12-01")
        assertTrue(QrUnifiedVerifier.isMealEntitlementActiveOn(startsToday, "2026-12-01"))
        assertTrue(QrUnifiedVerifier.isMealEntitlementActiveOn(endsToday, "2026-12-01"))
    }

    @Test
    fun futureAndExpiredEligibilityAreRejected() {
        assertFalse(
            QrUnifiedVerifier.isMealEntitlementActiveOn(
                entitlement(effectiveFrom = "2026-12-02"),
                "2026-12-01"
            )
        )
        assertFalse(
            QrUnifiedVerifier.isMealEntitlementActiveOn(
                entitlement(effectiveUntil = "2026-11-30"),
                "2026-12-01"
            )
        )
    }

    @Test
    fun revokedEligibilityIsRejected() {
        assertFalse(
            QrUnifiedVerifier.isMealEntitlementActiveOn(
                entitlement(isEligible = false),
                "2026-12-01"
            )
        )
    }

    @Test
    fun openEndedEligibilityRemainsActiveAfterStartDate() {
        assertTrue(
            QrUnifiedVerifier.isMealEntitlementActiveOn(
                entitlement(effectiveFrom = "2026-11-20", effectiveUntil = null),
                "2026-12-01"
            )
        )
    }
}
