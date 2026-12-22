package com.example.data.local

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "school_classes_local",
    indices = [Index(value = ["schoolId", "name"], unique = true)]
)
data class SchoolClassEntity(
    @PrimaryKey val id: String,
    val schoolId: String,
    val name: String,
    val academicLevel: String,
    @ColumnInfo(defaultValue = "1") val isActive: Boolean = true,
    val updatedAt: Long = System.currentTimeMillis()
)
