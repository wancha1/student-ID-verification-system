package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.RoomStudentRepository
import com.example.data.local.AppDatabase
import com.example.model.GuardianNotification
import com.example.model.NotificationType
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GuardianNotificationPersistenceTest {
    private lateinit var database: AppDatabase

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = AppDatabase.createInMemory(context)
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun guardianAlertRemainsAvailableAfterRepositoryRecreation() = runBlocking {
        val firstRepository = RoomStudentRepository(database)
        val alert = GuardianNotification(
            studentId = "student-001",
            studentNumber = "LTC-2026-0001",
            studentName = "Test Student",
            guardianName = "Test Guardian",
            guardianPhone = "+256700000000",
            type = NotificationType.ARRIVAL,
            message = "Arrival alert prepared."
        )

        assertEquals(true, firstRepository.sendGuardianNotification(alert).isSuccess)

        val recreatedRepository = RoomStudentRepository(database)
        val persisted = recreatedRepository.guardianNotificationsFlow.first()
        assertEquals(1, persisted.size)
        assertEquals(alert.id, persisted.first().id)
        assertEquals(false, persisted.first().isDelivered)
    }
}
