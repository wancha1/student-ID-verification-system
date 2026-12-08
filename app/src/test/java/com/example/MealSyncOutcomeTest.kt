package com.example

import com.example.data.local.MealRecordEntity
import com.example.data.sync.InMemoryCloudBackend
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
