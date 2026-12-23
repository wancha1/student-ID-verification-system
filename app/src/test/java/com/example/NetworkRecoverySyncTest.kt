package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.RoomStudentRepository
import com.example.data.local.AppDatabase
import com.example.data.local.MealRecordEntity
import com.example.data.local.StudentEntity
import com.example.data.sync.InMemoryCloudBackend
import com.example.data.sync.RemoteCloudDataSource
import com.example.model.AccessStatus
import com.example.model.DayScholarStatus
import com.example.model.FeeStatus
import com.example.model.Student
import com.example.ui.MainViewModel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NetworkRecoverySyncTest {

    @Test
    fun reconnectingNetworkAutomaticallyDispatchesDurableOutbox() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = AppDatabase.createInMemory(context)
        try {
            val backend = InMemoryCloudBackend()
            val repository = RoomStudentRepository(database, backend)
            repository.initialize()
            repository.setNetworkOnline(false)

            val student = Student(
                id = "STU-NETWORK-RECOVERY",
                studentNumber = "LTC-2026-9898",
                firstName = "Grace",
                lastName = "Auma",
                gradeClass = "Senior 4",
                isDayScholar = true,
                dayScholarType = DayScholarStatus.DAY_SCHOLAR_WALK,
                feesStatus = FeeStatus.CLEARED,
                outstandingAmount = 0.0,
                accessStatus = AccessStatus.APPROVED
            )
            assertTrue(repository.addStudent(student).isSuccess)
            assertTrue(repository.pendingCountFlow.first() > 0)

            val viewModel = MainViewModel(repository)
            viewModel.toggleNetworkOnline(true)

            withTimeout(10_000) {
                repository.pendingCountFlow.first { it == 0 }
            }
            val remoteStudents = backend.fetchAllRemoteStudents().getOrThrow()
            assertTrue(
                "Reconnect must upload the queued student to the shared backend",
                remoteStudents.any { it.id == student.id }
            )
        } finally {
            database.close()
        }
    }

    @Test
    fun rejectedMealDoesNotAbortStudentOutboxOrRemotePull() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = AppDatabase.createInMemory(context)
        try {
            val backend = InMemoryCloudBackend()
            val repository = RoomStudentRepository(database, backend)
            repository.initialize()
            repository.setNetworkOnline(false)

            val localStudent = Student(
                id = "STU-T3-OUTBOX",
                studentNumber = "LTC-T3-001",
                firstName = "Synthetic",
                lastName = "Local",
                gradeClass = "Senior 1-A",
                isDayScholar = true,
                dayScholarType = DayScholarStatus.DAY_SCHOLAR_WALK,
                feesStatus = FeeStatus.CLEARED,
                outstandingAmount = 0.0
            )
            assertTrue(repository.addStudent(localStudent).isSuccess)

            val remoteStudent = localStudent.copy(
                id = "STU-T3-PULL",
                studentNumber = "LTC-T3-002",
                firstName = "Synthetic",
                lastName = "Remote",
                updatedAt = System.currentTimeMillis() + 5_000
            )
            backend.pushStudentChanges(listOf(StudentEntity.fromDomain(remoteStudent))).getOrThrow()

            val validMeal = MealRecordEntity(
                id = "MEAL-T3-VALID",
                studentId = localStudent.id,
                studentNumber = localStudent.studentNumber,
                studentName = localStudent.name,
                gradeClass = localStudent.gradeClass,
                mealType = "LUNCH",
                mealDate = "2026-12-08",
                timestamp = System.currentTimeMillis(),
                serverName = "T3 synthetic station",
                status = "SERVED"
            )
            val rejectedMeal = validMeal.copy(
                id = "MEAL-T3-REJECTED",
                mealType = "DINNER",
                status = "POLICY_PENDING"
            )
            database.mealRecordDao().insertAll(listOf(validMeal, rejectedMeal))

            repository.setNetworkOnline(true)
            val syncResult = repository.syncWithCloud()

            assertTrue("A terminal meal rejection must be surfaced after the cycle completes", syncResult.isFailure)
            val storedValid = database.mealRecordDao().findServing(
                validMeal.studentId, validMeal.mealType, validMeal.mealDate
            )
            assertNotNull(storedValid)
            assertTrue("The valid meal must be accepted and marked synced", storedValid!!.isSyncedToCloud)
            assertEquals("SYNCED", storedValid.syncStatus)

            val storedRejected = database.mealRecordDao().findServing(
                rejectedMeal.studentId, rejectedMeal.mealType, rejectedMeal.mealDate
            )
            assertNotNull(storedRejected)
            assertEquals("REJECTED_BY_SERVER", storedRejected!!.syncStatus)
            assertEquals(
                "Only completed meal servings can be synchronized",
                storedRejected.syncError
            )

            val remoteStudents = backend.fetchAllRemoteStudents().getOrThrow()
            assertTrue("Student edit outbox must still dispatch", remoteStudents.any { it.id == localStudent.id })
            assertNotNull(
                "Remote student pull must still complete",
                database.studentDao().getStudentById(remoteStudent.id)
            )
            assertTrue(
                "The student outbox item must no longer be pending",
                database.pendingChangeDao().getPendingChanges().none { it.recordId == localStudent.id }
            )

            val laterSync = repository.syncWithCloud()
            assertTrue("A terminal rejection remains an operator-review item", laterSync.isFailure)
            assertTrue(
                "The server rejection reason must remain visible on later sync cycles",
                repository.syncInfoFlow.first().errorMessage.orEmpty()
                    .contains("Only completed meal servings can be synchronized")
            )
        } finally {
            database.close()
        }
    }

    private class RecordingBatchBackend(
        private val delegate: InMemoryCloudBackend,
        private var failuresRemaining: Int
    ) : RemoteCloudDataSource by delegate {
        val batchSizes = mutableListOf<Int>()

        suspend fun fetchAllRemoteStudents() = delegate.fetchAllRemoteStudents()

        override suspend fun pushStudentChanges(students: List<StudentEntity>): Result<Unit> {
            batchSizes += students.size
            if (failuresRemaining > 0) {
                failuresRemaining--
                return Result.failure(IllegalStateException("Synthetic temporary batch failure"))
            }
            return delegate.pushStudentChanges(students)
        }
    }

    @Test
    fun retriesOneThousandStudentBatchesAfterTemporaryCloudFailures() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = AppDatabase.createInMemory(context)
        try {
            val backend = RecordingBatchBackend(InMemoryCloudBackend(), failuresRemaining = 10)
            val repository = RoomStudentRepository(database, backend)
            repository.initialize()
            repository.setNetworkOnline(false)

            val students = (1..1_000).map { index ->
                Student(
                    id = "sync-bulk-student-$index",
                    studentNumber = "LTC-SYNC-${index.toString().padStart(4, '0')}",
                    firstName = "Student$index",
                    lastName = "Synthetic$index",
                    gradeClass = "S1-A",
                    classId = "class-s1",
                    streamId = "stream-s1-a"
                )
            }
            val saved = repository.addStudents(students)
            assertTrue("The synthetic batch must save locally: ${saved.exceptionOrNull()}", saved.isSuccess)

            repository.setNetworkOnline(true)
            repository.syncWithCloud()

            assertEquals("1,000 students must be dispatched in ten bounded batches", List(10) { 100 }, backend.batchSizes)
            assertEquals("Failed cloud batches must remain queued for retry", 1_000, repository.pendingCountFlow.first())
            assertTrue(backend.fetchAllRemoteStudents().getOrThrow().isEmpty())

            val retry = repository.syncWithCloud()
            assertTrue("The retry cycle must complete: ${retry.exceptionOrNull()?.message}", retry.isSuccess)
            assertEquals(List(20) { 100 }, backend.batchSizes)
            assertEquals(0, repository.pendingCountFlow.first())
            assertEquals(1_000, backend.fetchAllRemoteStudents().getOrThrow().size)
        } finally {
            database.close()
        }
    }

}
