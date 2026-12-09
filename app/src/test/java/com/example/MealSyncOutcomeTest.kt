package com.example

import com.example.data.local.MealRecordEntity
import com.example.data.sync.InMemoryCloudBackend
import com.example.data.sync.MealRetryPolicy
import com.example.data.sync.classifyMealHttpStatus
import com.example.data.sync.parseMealServerOutcome
import com.example.data.sync.MealRecordSyncStatus
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MealSyncOutcomeTest {
    private fun meal(id: String) = MealRecordEntity(
        id = id,
        studentId = "student-01",
        studentNumber = "LTC-TEST-001",
        studentName = "Synthetic Student",
        gradeClass = "Senior 1-A",
        mealType = "LUNCH",
        mealDate = "2026-12-02",
        timestamp = 1_765_000_000_000L,
        serverName = "Test Station",
        status = "SERVED"
    )

    @Test
    fun mealRetryPolicyUsesExponentialBackoffAndStopsAtCap() {
        val first = MealRetryPolicy.next(0, 1_000L)
        val second = MealRetryPolicy.next(1, 1_000L)
        val final = MealRetryPolicy.next(4, 1_000L)

        assertEquals(31_000L, first.nextRetryAt)
        assertEquals(61_000L, second.nextRetryAt)
        assertEquals(5, final.retryCount)
        assertEquals(null, final.nextRetryAt)
        assertTrue(final.needsAttention)
    }

    @Test
    fun transientServerErrorsAndUnauthorizedRemainRetryable() {
        assertEquals(MealRecordSyncStatus.RETRYABLE_FAILURE, classifyMealHttpStatus(503))
        assertEquals(MealRecordSyncStatus.RETRYABLE_FAILURE, classifyMealHttpStatus(500))
        assertEquals(MealRecordSyncStatus.RETRYABLE_FAILURE, classifyMealHttpStatus(401))
        assertEquals(MealRecordSyncStatus.RETRYABLE_FAILURE, classifyMealHttpStatus(429))
    }

    @Test
    fun definitiveClientErrorRejectsOnlyTheAffectedRecord() {
        assertEquals(MealRecordSyncStatus.REJECTED_BY_SERVER, classifyMealHttpStatus(400))
        assertEquals(MealRecordSyncStatus.REJECTED_BY_SERVER, classifyMealHttpStatus(403))
        assertEquals(MealRecordSyncStatus.RETRYABLE_FAILURE, classifyMealHttpStatus(408))
        assertEquals(MealRecordSyncStatus.RETRYABLE_FAILURE, classifyMealHttpStatus(425))
    }

    @Test
    fun unknownServerOutcomeIsNotAcceptedAsSuccess() {
        assertTrue(runCatching { parseMealServerOutcome("SOMETHING_NEW") }.isFailure)
    }

    @Test
    fun oneValidAndOneInvalidMealProduceIndependentOutcomes() = runBlocking {
        val backend = InMemoryCloudBackend()
        val valid = meal("valid-meal").copy(studentId = "student-valid")
        val invalid = meal("invalid-meal").copy(studentId = "student-invalid", status = "POLICY_PENDING")

        val outcomes = backend.pushMealRecords(listOf(valid, invalid)).getOrThrow().associateBy { it.recordId }

        assertEquals(MealRecordSyncStatus.INSERTED, outcomes.getValue("valid-meal").status)
        assertEquals(MealRecordSyncStatus.REJECTED_BY_SERVER, outcomes.getValue("invalid-meal").status)
        assertEquals(1, backend.fetchAllRemoteMealRecords().getOrThrow().size)
    }

    @Test
    fun insertReplayAndDifferentDeviceDuplicateHaveDistinctOutcomes() = runBlocking {
        val backend = InMemoryCloudBackend()
        val firstEvent = meal("event-device-a")

        val inserted = backend.pushMealRecords(listOf(firstEvent)).getOrThrow().single()
        assertEquals(MealRecordSyncStatus.INSERTED, inserted.status)

        val replayed = backend.pushMealRecords(listOf(firstEvent)).getOrThrow().single()
        assertEquals(MealRecordSyncStatus.ALREADY_ACCEPTED, replayed.status)

        val competingDevice = backend.pushMealRecords(listOf(meal("event-device-b"))).getOrThrow().single()
        assertEquals(MealRecordSyncStatus.DUPLICATE_CONFLICT, competingDevice.status)

        val canonicalRecords = backend.fetchAllRemoteMealRecords().getOrThrow()
        assertEquals(1, canonicalRecords.size)
        assertEquals("event-device-a", canonicalRecords.single().id)
        assertTrue(canonicalRecords.single().isSyncedToCloud)
        assertEquals("SYNCED", canonicalRecords.single().syncStatus)
    }
}
