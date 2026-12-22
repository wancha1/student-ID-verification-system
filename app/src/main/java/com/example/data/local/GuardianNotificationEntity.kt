package com.example.data.local

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.example.model.GuardianNotification
import com.example.model.NotificationChannel
import com.example.model.NotificationType

@Entity(
    tableName = "guardian_notifications",
    indices = [Index(value = ["timestamp"]), Index(value = ["studentId"]), Index(value = ["type"])]
)
data class GuardianNotificationEntity(
    @PrimaryKey val id: String,
    val studentId: String,
    val studentNumber: String,
    val studentName: String,
    val guardianName: String,
    val guardianPhone: String,
    val type: String,
    val channel: String,
    val message: String,
    val timestamp: Long,
    val isDelivered: Boolean,
    val gateLocation: String
) {
    fun toDomain() = GuardianNotification(
        id = id,
        studentId = studentId,
        studentNumber = studentNumber,
        studentName = studentName,
        guardianName = guardianName,
        guardianPhone = guardianPhone,
        type = NotificationType.valueOf(type),
        channel = NotificationChannel.valueOf(channel),
        message = message,
        timestamp = timestamp,
        isDelivered = isDelivered,
        gateLocation = gateLocation
    )

    companion object {
        fun fromDomain(value: GuardianNotification) = GuardianNotificationEntity(
            id = value.id,
            studentId = value.studentId,
            studentNumber = value.studentNumber,
            studentName = value.studentName,
            guardianName = value.guardianName,
            guardianPhone = value.guardianPhone,
            type = value.type.name,
            channel = value.channel.name,
            message = value.message,
            timestamp = value.timestamp,
            isDelivered = value.isDelivered,
            gateLocation = value.gateLocation
        )
    }
}
