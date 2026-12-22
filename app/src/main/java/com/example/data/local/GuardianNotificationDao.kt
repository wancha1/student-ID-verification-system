package com.example.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface GuardianNotificationDao {
    @Query("SELECT * FROM guardian_notifications ORDER BY timestamp DESC")
    fun observeAll(): Flow<List<GuardianNotificationEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(notification: GuardianNotificationEntity)

    @Query("DELETE FROM guardian_notifications")
    suspend fun clearAll()
}
