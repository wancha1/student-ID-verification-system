package com.example.data.sync

import com.example.data.local.PendingChangeEntity
import com.example.data.local.SyncEntityType
import com.example.data.local.SyncOperationType
import org.junit.Assert.assertEquals
import org.junit.Test

class PendingChangeCoalescingTest {

    @Test
    fun latestDesiredStatePerRecordIsSelectedByLocalSequence() {
        val older = change("student-1", SyncEntityType.STUDENT, "student", 100L, 1L)
        val latest = change("student-2", SyncEntityType.STUDENT, "student", 200L, 2L)

        val selected = selectOutboxDispatchCandidates(listOf(older, latest))

        assertEquals(listOf(latest), selected)
    }

    @Test
    fun equalSequencesUseStableCreatedAtAndChangeIdTieBreaker() {
        val first = change("change-a", SyncEntityType.CARD, "card-1", 100L, 7L)
        val second = change("change-b", SyncEntityType.CARD, "card-1", 100L, 7L)

        val selected = selectOutboxDispatchCandidates(listOf(second, first))

        assertEquals(listOf(second), selected)
    }

    @Test
    fun laterMutationWinsEvenWhenDeviceClockMovesBackward() {
        val earlier = change("earlier", SyncEntityType.STUDENT, "student-clock", 900L, 11L)
        val later = change("later", SyncEntityType.STUDENT, "student-clock", 100L, 12L)

        assertEquals(listOf(later), selectOutboxDispatchCandidates(listOf(earlier, later)))
    }

    @Test
    fun appendOnlyGateLogsAreNeverCoalesced() {
        val first = change("log-1", SyncEntityType.SCAN_LOG, "log-1", 100L)
        val second = change("log-2", SyncEntityType.SCAN_LOG, "log-2", 100L)

        val selected = selectOutboxDispatchCandidates(listOf(first, second))

        assertEquals(listOf(first, second), selected)
    }

    @Test
    fun entityTypesAreCoalescedIndependently() {
        val student = change("student-change", SyncEntityType.STUDENT, "same-id", 100L)
        val fee = change("fee-change", SyncEntityType.FEE_STATUS, "same-id", 200L)
        val card = change("card-change", SyncEntityType.CARD, "same-id", 300L)

        val selected = selectOutboxDispatchCandidates(listOf(student, fee, card))

        assertEquals(listOf(student, fee, card), selected)
    }

    @Test
    fun unsupportedTypesRemainIndividuallyDispatchable() {
        val first = change("other-1", "FUTURE_TYPE", "record-1", 100L)
        val second = change("other-2", "FUTURE_TYPE", "record-1", 200L)

        val selected = selectOutboxDispatchCandidates(listOf(first, second))

        assertEquals(listOf(first, second), selected)
    }

    private fun change(
        id: String,
        entityType: String,
        recordId: String,
        createdAt: Long,
        localSequence: Long = 0L
    ) = PendingChangeEntity(
        changeId = id,
        entityType = entityType,
        recordId = recordId,
        operationType = SyncOperationType.UPDATE,
        createdAt = createdAt,
        localSequence = localSequence
    )
}
