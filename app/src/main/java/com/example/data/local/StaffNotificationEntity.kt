package com.example.data.local

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.example.model.StaffNotification
import com.example.model.StaffNotificationSeverity
import com.example.model.UserRole

@Entity(
    tableName = "staff_notifications",
    indices = [
        Index(value = ["recipientRole", "createdAt"]),
        Index(value = ["recipientRole", "isRead"]),
        Index(value = ["eventId"])
    ]
)
data class StaffNotificationEntity(
    @PrimaryKey val id: String,
    val eventId: String,
    val recipientRole: String,
    val category: String,
    val title: String,
    val message: String,
    val severity: String,
    val createdAt: Long,
    val isRead: Boolean
) {
    fun toDomain() = StaffNotification(
        id = id,
        eventId = eventId,
        recipientRole = UserRole.valueOf(recipientRole),
        category = category,
        title = title,
        message = message,
        severity = StaffNotificationSeverity.valueOf(severity),
        createdAt = createdAt,
        isRead = isRead
    )

    companion object {
        fun fromDomain(value: StaffNotification) = StaffNotificationEntity(
            id = value.id,
            eventId = value.eventId,
            recipientRole = value.recipientRole.name,
            category = value.category,
            title = value.title,
            message = value.message,
            severity = value.severity.name,
            createdAt = value.createdAt,
            isRead = value.isRead
        )
    }
}
