package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import com.example.data.local.StaffNotificationEntity
import com.example.model.StaffNotification
import com.example.model.StaffNotificationSeverity
import com.example.model.UserRole
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StaffNotificationPersistenceTest {
    private lateinit var database: AppDatabase

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun notificationsAreIsolatedByRecipientRoleAndReadStateIsPersistent() = runBlocking {
        val eventId = UUID.randomUUID().toString()
        val gate = StaffNotification(
            id = "$eventId-GATE_STAFF",
            eventId = eventId,
            recipientRole = UserRole.GATE_STAFF,
            category = "SCANNER_SECURITY",
            title = "Invalid QR",
            message = "A card failed verification.",
            severity = StaffNotificationSeverity.CRITICAL
        )
        val admin = gate.copy(
            id = "$eventId-ADMINISTRATOR",
            recipientRole = UserRole.ADMINISTRATOR
        )

        database.staffNotificationDao().insert(StaffNotificationEntity.fromDomain(gate))
        database.staffNotificationDao().insert(StaffNotificationEntity.fromDomain(admin))

        val gateRows = database.staffNotificationDao().observeForRole(UserRole.GATE_STAFF.name).first()
        val adminRows = database.staffNotificationDao().observeForRole(UserRole.ADMINISTRATOR.name).first()
        val mealRows = database.staffNotificationDao().observeForRole(UserRole.MEAL_SERVING_STAFF.name).first()

        assertEquals(1, gateRows.size)
        assertEquals(1, adminRows.size)
        assertTrue(mealRows.isEmpty())
        assertFalse(gateRows.single().isRead)

        database.staffNotificationDao().markRead(gate.id, UserRole.GATE_STAFF.name)

        val gateAfterRead = database.staffNotificationDao().observeForRole(UserRole.GATE_STAFF.name).first()
        val adminAfterRead = database.staffNotificationDao().observeForRole(UserRole.ADMINISTRATOR.name).first()
        assertTrue(gateAfterRead.single().isRead)
        assertFalse(adminAfterRead.single().isRead)
    }
}
