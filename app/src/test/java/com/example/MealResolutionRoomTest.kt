package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import com.example.data.local.MealRecordEntity
import com.example.data.local.MealResolutionAuditEntity
import com.example.data.sync.MealRetryPolicy
import com.example.data.sync.MealRecordSyncStatus
import com.example.data.sync.classifyMealHttpStatus
import com.example.data.sync.InMemoryCloudBackend
import com.example.data.sync.SyncManager
import com.example.model.UserRole
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MealResolutionRoomTest {
    private lateinit var db: AppDatabase

    @Before
    fun setup() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun close() {
        db.close()
    }

    private fun rejectedMeal() = MealRecordEntity(
        id = "meal-rejected-1",
        studentId = "student-old",
        studentNumber = "LTC-OLD-001",
        studentName = "Old Student",
        gradeClass = "S1",
        mealType = "LUNCH",
        mealDate = "2026-12-08",
        timestamp = 1_765_000_000_000L,
        serverName = "Dining Hall",
        status = "SERVED",
        syncConflict = true,
        syncStatus = "REJECTED_BY_SERVER",
        syncError = "Student not eligible for this meal",
        rejectionReceiptId = "receipt-001"
    )

    @Test
    fun rejectionReceiptSurvivesRoomDomainRoundTrip() {
        val original = rejectedMeal()
        val restored = MealRecordEntity.fromDomain(original.toDomain())
        assertEquals(original.rejectionReceiptId, restored.rejectionReceiptId)
        assertEquals(original.id, restored.id)
    }

    @Test
    fun transientFiveHundredAndUnauthorizedFailuresRemainPending() = runBlocking {
        assertEquals(MealRecordSyncStatus.RETRYABLE_FAILURE, classifyMealHttpStatus(503))
        assertEquals(MealRecordSyncStatus.RETRYABLE_FAILURE, classifyMealHttpStatus(401))
        val now = System.currentTimeMillis()
        val rows = listOf(
            rejectedMeal().copy(id = "meal-503", syncStatus = "PENDING", syncConflict = false, syncError = null),
            rejectedMeal().copy(id = "meal-401", studentId = "student-401", syncStatus = "PENDING", syncConflict = false, syncError = null)
        )
        db.mealRecordDao().insertAll(rows)

        rows.forEach { row ->
            val schedule = MealRetryPolicy.next(0, now)
            db.mealRecordDao().recordRetryFailure(
                id = row.id,
                retryCount = schedule.retryCount,
                nextRetryAt = schedule.nextRetryAt,
                needsAttention = schedule.needsAttention,
                reason = if (row.id == "meal-503") "HTTP 503" else "HTTP 401"
            )
        }

        val pending = db.mealRecordDao().getUnsynced().associateBy { it.id }
        assertEquals(2, pending.size)
        assertEquals("PENDING", pending.getValue("meal-503").syncStatus)
        assertEquals("PENDING", pending.getValue("meal-401").syncStatus)
        assertTrue(pending.values.all { it.nextRetryAt!! > now && !it.needsAttention })
        assertTrue(db.mealRecordDao().getDueForSync(now).isEmpty())
    }

    @Test
    fun acknowledgeVoidAndAuditArePersisted() = runBlocking {
        db.mealRecordDao().insertOrUpdate(rejectedMeal())

        val changed = db.mealRecordDao().acknowledgeRejectedMeal("meal-rejected-1")
        db.mealResolutionAuditDao().insert(
            MealResolutionAuditEntity(
                id = "audit-1",
                mealRecordId = "meal-rejected-1",
                action = "ACKNOWLEDGED_VOID",
                actorName = "Synthetic Admin",
                actorRole = "ADMINISTRATOR",
                occurredAt = 1_765_000_100_000L,
                rejectionReceiptId = "receipt-001"
            )
        )

        assertEquals(1, changed)
        val row = db.mealRecordDao().findServing("student-old", "LUNCH", "2026-12-08")
        assertEquals("VOIDED", row?.syncStatus)
        assertTrue(row?.isSyncedToCloud == true)
        val audit = db.mealResolutionAuditDao().getForMeal("meal-rejected-1").single()
        assertEquals("Synthetic Admin", audit.actorName)
        assertEquals("ACKNOWLEDGED_VOID", audit.action)
        assertEquals("receipt-001", audit.rejectionReceiptId)
    }

    @Test
    fun correctedMealCanBeRequeuedWithRetryStateReset() = runBlocking {
        db.mealRecordDao().insertOrUpdate(rejectedMeal())

        val changed = db.mealRecordDao().correctAndRequeueRejectedMeal(
            id = "meal-rejected-1",
            newId = "meal-requeued-1",
            studentId = "student-correct",
            studentNumber = "LTC-CORRECT-001",
            studentName = "Correct Student",
            gradeClass = "S2",
            mealType = "DINNER",
            mealDate = "2026-12-09",
            notes = "Corrected against the roster"
        )

        assertEquals(1, changed)
        val row = db.mealRecordDao().findServing("student-correct", "DINNER", "2026-12-09")
        assertEquals("PENDING", row?.syncStatus)
        assertEquals(0, row?.retryCount)
        assertNull(row?.nextRetryAt)
        assertEquals("Correct Student", row?.studentName)
        assertEquals("meal-requeued-1", row?.id)
        assertNull(row?.rejectionReceiptId)
        assertNull(db.mealRecordDao().getRejectedById("meal-rejected-1"))

        db.mealResolutionAuditDao().insert(
            MealResolutionAuditEntity(
                id = "audit-correction-1",
                mealRecordId = "meal-rejected-1",
                action = "CORRECTED_AND_REQUEUED",
                actorName = "Synthetic Admin",
                actorRole = "ADMINISTRATOR",
                occurredAt = 1_765_000_200_000L,
                rejectionReceiptId = "receipt-001",
                resolvedMealRecordId = "meal-requeued-1"
            )
        )
        assertEquals("audit-correction-1", db.mealResolutionAuditDao().getForMeal("meal-rejected-1").single().id)
        assertEquals("audit-correction-1", db.mealResolutionAuditDao().getForMeal("meal-requeued-1").single().id)
    }
    @Test
    fun leadershipDevicesPullServerResolutionAuditIdempotently() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val server = InMemoryCloudBackend()
        val serverEvent = MealResolutionAuditEntity(
            id = "server-event-cross-device-001",
            mealRecordId = "meal-rejected-cross-device",
            action = "ACKNOWLEDGED_VOID",
            actorName = "Synthetic Admin on Device A",
            actorRole = "ADMINISTRATOR",
            occurredAt = 1_765_000_300_000L,
            correctionSummary = "Acknowledged after server rejection review",
            rejectionReceiptId = "receipt-cross-device-001"
        )
        server.seedRemoteMealResolutionEvents(listOf(serverEvent))

        val adminDevice = AppDatabase.createInMemory(context)
        val headTeacherDevice = AppDatabase.createInMemory(context)
        try {
            val adminSync = SyncManager(adminDevice, server)
            adminSync.initialize()
            adminSync.setActiveRole(UserRole.ADMINISTRATOR)
            assertTrue("Admin device must complete its remote pull", adminSync.syncNow().isSuccess)

            val headTeacherSync = SyncManager(headTeacherDevice, server)
            headTeacherSync.initialize()
            headTeacherSync.setActiveRole(UserRole.HEAD_TEACHER_MANAGEMENT)
            assertTrue("Head Teacher device must complete its remote pull", headTeacherSync.syncNow().isSuccess)

            val adminCopy = adminDevice.mealResolutionAuditDao()
                .getForMeal(serverEvent.mealRecordId).single()
            val headTeacherCopy = headTeacherDevice.mealResolutionAuditDao()
                .getForMeal(serverEvent.mealRecordId).single()
            assertEquals(serverEvent.id, adminCopy.id)
            assertEquals(serverEvent.id, headTeacherCopy.id)
            assertEquals(serverEvent.actorName, headTeacherCopy.actorName)
            assertEquals(serverEvent.rejectionReceiptId, headTeacherCopy.rejectionReceiptId)

            assertTrue("Repeated sync must remain successful", headTeacherSync.syncNow().isSuccess)
            assertEquals(
                "Repeated pulls must upsert by stable server event ID, not duplicate the audit event",
                1,
                headTeacherDevice.mealResolutionAuditDao().getForMeal(serverEvent.mealRecordId).size
            )
        } finally {
            adminDevice.close()
            headTeacherDevice.close()
        }
    }

}
