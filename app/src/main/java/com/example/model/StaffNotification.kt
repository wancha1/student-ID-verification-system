package com.example.model

import java.util.UUID

enum class StaffNotificationSeverity { INFO, WARNING, CRITICAL }

data class StaffNotification(
    val id: String = UUID.randomUUID().toString(),
    val eventId: String = UUID.randomUUID().toString(),
    val recipientRole: UserRole,
    val category: String,
    val title: String,
    val message: String,
    val severity: StaffNotificationSeverity = StaffNotificationSeverity.INFO,
    val createdAt: Long = System.currentTimeMillis(),
    val isRead: Boolean = false
)
