package com.example.data.local

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "school_streams_local",
    indices = [
        Index(value = ["schoolId", "classId", "name"], unique = true),
        Index(value = ["classId", "isActive"])
    ]
)
data class SchoolStreamEntity(
    @PrimaryKey val id: String,
    val schoolId: String,
    val classId: String,
    val name: String,
    val isActive: Boolean = true,
    val updatedAt: Long = System.currentTimeMillis()
)
