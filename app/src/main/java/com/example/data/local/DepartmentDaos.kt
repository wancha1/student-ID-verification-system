package com.example.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface MealRecordDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertOrUpdate(record: MealRecordEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(records: List<MealRecordEntity>)

    @Query("SELECT * FROM meal_records WHERE studentId = :studentId AND mealType = :mealType AND mealDate = :mealDate LIMIT 1")
    suspend fun findServing(studentId: String, mealType: String, mealDate: String): MealRecordEntity?

    @Query("SELECT * FROM meal_records WHERE studentId = :studentId AND mealType = :mealType AND mealDate = :mealDate AND id <> :excludedId LIMIT 1")
    suspend fun findServingExcludingId(studentId: String, mealType: String, mealDate: String, excludedId: String): MealRecordEntity?

    @Query("SELECT * FROM meal_records ORDER BY timestamp DESC")
    fun observeAll(): Flow<List<MealRecordEntity>>

    @Query("SELECT * FROM meal_records WHERE mealDate = :mealDate ORDER BY timestamp DESC")
    fun observeByDate(mealDate: String): Flow<List<MealRecordEntity>>

    @Query("SELECT * FROM meal_records WHERE isSyncedToCloud = 0 AND syncStatus = 'PENDING' AND needsAttention = 0 AND (nextRetryAt IS NULL OR nextRetryAt <= :now) ORDER BY timestamp ASC")
    suspend fun getDueForSync(now: Long): List<MealRecordEntity>

    @Query("SELECT * FROM meal_records WHERE isSyncedToCloud = 0 AND syncStatus = 'PENDING'")
    suspend fun getUnsynced(): List<MealRecordEntity>

    @Query("UPDATE meal_records SET retryCount = :retryCount, nextRetryAt = :nextRetryAt, needsAttention = :needsAttention, syncError = :reason WHERE id = :id AND syncStatus = 'PENDING'")
    suspend fun recordRetryFailure(id: String, retryCount: Int, nextRetryAt: Long?, needsAttention: Boolean, reason: String)

    @Query("SELECT * FROM meal_records WHERE id = :id AND syncStatus = 'REJECTED_BY_SERVER' LIMIT 1")
    suspend fun getRejectedById(id: String): MealRecordEntity?

    @Query("SELECT * FROM meal_records WHERE syncStatus = 'REJECTED_BY_SERVER' AND mealDate = :date ORDER BY timestamp DESC")
    suspend fun getRejectedByDate(date: String): List<MealRecordEntity>

    @Query("SELECT * FROM meal_records WHERE syncStatus = 'REJECTED_BY_SERVER' ORDER BY mealDate DESC, timestamp DESC")
    fun observeRejectedMeals(): Flow<List<MealRecordEntity>>

    @Query("UPDATE meal_records SET syncStatus = 'VOIDED', syncConflict = 0, isSyncedToCloud = 1, needsAttention = 0, nextRetryAt = NULL WHERE id = :id AND syncStatus = 'REJECTED_BY_SERVER'")
    suspend fun acknowledgeRejectedMeal(id: String): Int

    @Query("UPDATE meal_records SET id = :newId, studentId = :studentId, studentNumber = :studentNumber, studentName = :studentName, gradeClass = :gradeClass, mealType = :mealType, mealDate = :mealDate, notes = :notes, syncStatus = 'PENDING', syncConflict = 0, isSyncedToCloud = 0, syncError = NULL, retryCount = 0, nextRetryAt = NULL, needsAttention = 0, rejectionReceiptId = NULL WHERE id = :id AND syncStatus = 'REJECTED_BY_SERVER'")
    suspend fun correctAndRequeueRejectedMeal(id: String, newId: String, studentId: String, studentNumber: String, studentName: String, gradeClass: String, mealType: String, mealDate: String, notes: String): Int

    @Query("UPDATE meal_records SET isSyncedToCloud = 1, syncConflict = 0, syncStatus = 'SYNCED', syncError = NULL, retryCount = 0, nextRetryAt = NULL, needsAttention = 0 WHERE id IN (:ids)")
    suspend fun markSynced(ids: List<String>)

    @Query("UPDATE meal_records SET syncConflict = 1, syncStatus = 'DUPLICATE_CONFLICT', syncError = :reason WHERE id IN (:ids)")
    suspend fun markSyncConflict(ids: List<String>, reason: String = "Another device already recorded this student's meal for that date")

    @Query("UPDATE meal_records SET syncConflict = 1, syncStatus = 'REJECTED_BY_SERVER', syncError = :reason, rejectionReceiptId = :receiptId WHERE id = :id")
    suspend fun markRejectedByServer(id: String, reason: String, receiptId: String)

    @Query("SELECT COUNT(*) FROM meal_records WHERE syncConflict = 1")
    suspend fun getSyncConflictCount(): Int

    @Query("SELECT COUNT(*) FROM meal_records WHERE syncStatus = 'REJECTED_BY_SERVER'")
    suspend fun getRejectedByServerCount(): Int

    @Query("SELECT COUNT(*) FROM meal_records WHERE needsAttention = 1 AND syncStatus = 'PENDING'")
    suspend fun getNeedsAttentionCount(): Int

    @Query("SELECT syncError FROM meal_records WHERE needsAttention = 1 AND syncStatus = 'PENDING' ORDER BY timestamp DESC LIMIT 1")
    suspend fun getLatestNeedsAttentionReason(): String?

    @Query("SELECT syncError FROM meal_records WHERE syncStatus = 'REJECTED_BY_SERVER' ORDER BY timestamp DESC LIMIT 1")
    suspend fun getLatestServerRejectionReason(): String?
}

@Dao
interface MealResolutionAuditDao {
    @Insert
    suspend fun insert(event: MealResolutionAuditEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(events: List<MealResolutionAuditEntity>)

    @Query("SELECT * FROM meal_resolution_audit WHERE mealRecordId = :mealRecordId OR resolvedMealRecordId = :mealRecordId ORDER BY occurredAt DESC")
    suspend fun getForMeal(mealRecordId: String): List<MealResolutionAuditEntity>

    @Query("SELECT * FROM meal_resolution_audit ORDER BY occurredAt DESC")
    fun observeAll(): Flow<List<MealResolutionAuditEntity>>
}

@Dao
interface AttendanceRecordDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertOrUpdate(record: AttendanceRecordEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(records: List<AttendanceRecordEntity>)

    @Query("SELECT * FROM attendance_records WHERE studentId = :studentId AND lessonDate = :lessonDate AND sessionName = :sessionName LIMIT 1")
    suspend fun findAttendance(studentId: String, lessonDate: String, sessionName: String): AttendanceRecordEntity?

    @Query("SELECT * FROM attendance_records ORDER BY timestamp DESC")
    fun observeAll(): Flow<List<AttendanceRecordEntity>>

    @Query("SELECT * FROM attendance_records WHERE lessonDate = :lessonDate AND gradeClass = :gradeClass ORDER BY timestamp DESC")
    fun observeByClassAndDate(gradeClass: String, lessonDate: String): Flow<List<AttendanceRecordEntity>>

    @Query("SELECT * FROM attendance_records WHERE isSyncedToCloud = 0")
    suspend fun getUnsynced(): List<AttendanceRecordEntity>

    @Query("UPDATE attendance_records SET isSyncedToCloud = 1 WHERE id IN (:ids)")
    suspend fun markSynced(ids: List<String>)
}

@Dao
interface ExamExceptionDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertOrUpdate(record: ExamExceptionEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(records: List<ExamExceptionEntity>)

    @Query("SELECT * FROM exam_exceptions WHERE studentId = :studentId AND examCode = :examCode LIMIT 1")
    suspend fun findException(studentId: String, examCode: String): ExamExceptionEntity?

    @Query("SELECT * FROM exam_exceptions ORDER BY requestedAt DESC")
    fun observeAll(): Flow<List<ExamExceptionEntity>>

    @Query("SELECT * FROM exam_exceptions WHERE isSyncedToCloud = 0")
    suspend fun getUnsynced(): List<ExamExceptionEntity>

    @Query("UPDATE exam_exceptions SET isSyncedToCloud = 1 WHERE id IN (:ids)")
    suspend fun markSynced(ids: List<String>)
}


@Dao
interface MealEligibilityDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entitlements: List<MealEligibilityEntity>)

    @Query("SELECT * FROM meal_entitlements WHERE schoolId = :schoolId AND studentId = :studentId ORDER BY mealType")
    suspend fun getForStudent(schoolId: String, studentId: String): List<MealEligibilityEntity>

    @Query("SELECT * FROM meal_entitlements WHERE schoolId = :schoolId ORDER BY studentId, mealType")
    fun observeForSchool(schoolId: String): Flow<List<MealEligibilityEntity>>

    @Query("DELETE FROM meal_entitlements WHERE schoolId = :schoolId")
    suspend fun clearSchoolSnapshot(schoolId: String)

    @Query("SELECT * FROM meal_entitlements ORDER BY schoolId, studentId, mealType")
    fun observeAll(): Flow<List<MealEligibilityEntity>>

    @Query("DELETE FROM meal_entitlements")
    suspend fun clearAll()
}
