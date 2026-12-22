package com.example.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface StaffNotificationDao {
    @Query("SELECT * FROM staff_notifications WHERE recipientRole = :role ORDER BY createdAt DESC LIMIT 250")
    fun observeForRole(role: String): Flow<List<StaffNotificationEntity>>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(notification: StaffNotificationEntity)

    @Query("UPDATE staff_notifications SET isRead = 1 WHERE id = :id AND recipientRole = :role")
    suspend fun markRead(id: String, role: String)

    @Query("UPDATE staff_notifications SET isRead = 1 WHERE recipientRole = :role AND isRead = 0")
    suspend fun markAllRead(role: String)
}
