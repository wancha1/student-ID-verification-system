package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.RoomStudentRepository
import com.example.data.local.AppDatabase
import com.example.model.GuardianNotification
import com.example.model.NotificationType
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GuardianNotificationPersistenceTest {
    private lateinit var context: Context
    private lateinit var databaseName: String
    private var database: AppDatabase? = null

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        databaseName = "guardian-notifications-${UUID.randomUUID()}.db"
        database = openDatabase()
    }

    @After
    fun tearDown() {
        database?.close()
        context.deleteDatabase(databaseName)
    }

    private fun openDatabase(): AppDatabase =
        Room.databaseBuilder(context, AppDatabase::class.java, databaseName).build()

    @Test
    fun guardianAlertSurvivesDatabaseCloseAndReopen() = runBlocking {
        val firstDatabase = database!!
        val firstRepository = RoomStudentRepository(firstDatabase)
        val alert = GuardianNotification(
            studentId = "student-001",
            studentNumber = "LTC-TEST-0001",
            studentName = "Synthetic Student",
            guardianName = "Synthetic Guardian",
            guardianPhone = "+256700000000",
            type = NotificationType.ARRIVAL,
            message = "Arrival alert prepared."
        )

        assertEquals(true, firstRepository.sendGuardianNotification(alert).isSuccess)
        assertEquals(1, firstRepository.guardianNotificationsFlow.first().size)

        firstDatabase.close()
        database = null

        val reopenedDatabase = openDatabase()
        database = reopenedDatabase
        val reopenedRepository = RoomStudentRepository(reopenedDatabase)
        val persisted = reopenedRepository.guardianNotificationsFlow.first()

        assertEquals(1, persisted.size)
        assertEquals(alert.id, persisted.first().id)
        assertEquals(alert.studentId, persisted.first().studentId)
        assertFalse(persisted.first().isDelivered)
    }
}
