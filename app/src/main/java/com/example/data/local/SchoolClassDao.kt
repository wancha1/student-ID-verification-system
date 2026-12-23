package com.example.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface SchoolClassDao {
    @Query("SELECT * FROM school_classes_local WHERE schoolId = :schoolId AND isActive = 1 ORDER BY name")
    fun observeClasses(schoolId: String): Flow<List<SchoolClassEntity>>

    @Query("SELECT * FROM school_streams_local WHERE schoolId = :schoolId AND isActive = 1 ORDER BY classId, name")
    fun observeAllStreams(schoolId: String): Flow<List<SchoolStreamEntity>>

    @Query("SELECT * FROM school_streams_local WHERE schoolId = :schoolId AND classId = :classId AND isActive = 1 ORDER BY name")
    fun observeStreams(schoolId: String, classId: String): Flow<List<SchoolStreamEntity>>

    @Query("SELECT * FROM school_classes_local WHERE schoolId = :schoolId AND id = :classId AND isActive = 1 LIMIT 1")
    suspend fun getClass(schoolId: String, classId: String): SchoolClassEntity?

    @Query("SELECT * FROM school_streams_local WHERE schoolId = :schoolId AND id = :streamId AND classId = :classId AND isActive = 1 LIMIT 1")
    suspend fun getStream(schoolId: String, classId: String, streamId: String): SchoolStreamEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertClasses(classes: List<SchoolClassEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertStreams(streams: List<SchoolStreamEntity>)

    @Query("DELETE FROM school_streams_local WHERE schoolId = :schoolId")
    suspend fun clearStreams(schoolId: String)

    @Query("DELETE FROM school_classes_local WHERE schoolId = :schoolId")
    suspend fun clearClasses(schoolId: String)
}
