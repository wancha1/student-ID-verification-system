package com.example.data.local

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.example.model.AttendanceRecord
import com.example.model.ExamException
import com.example.model.MealRecord
import com.example.model.MealServingStatus
import com.example.model.MealType

@Entity(
    tableName = "meal_records",
    indices = [
        Index(value = ["studentId", "mealType", "mealDate"], unique = true),
        Index(value = ["mealDate"]),
        Index(value = ["isSyncedToCloud"])
    ]
)
data class MealRecordEntity(
    @PrimaryKey
    val id: String,
    val studentId: String,
    val studentNumber: String,
    val studentName: String,
    val gradeClass: String,
    val mealType: String,
    val mealDate: String,
    val timestamp: Long,
    val serverName: String,
    val status: String,
    val notes: String = "",
    val isSyncedToCloud: Boolean = false,
    @ColumnInfo(defaultValue = "0") val syncConflict: Boolean = false,
    @ColumnInfo(defaultValue = "'PENDING'") val syncStatus: String = "PENDING",
    val syncError: String? = null,
    @ColumnInfo(defaultValue = "0") val retryCount: Int = 0,
    val nextRetryAt: Long? = null,
    @ColumnInfo(defaultValue = "0") val needsAttention: Boolean = false,
    val rejectionReceiptId: String? = null
) {
    fun toDomain(): MealRecord = MealRecord(
        id = id,
        studentId = studentId,
        studentNumber = studentNumber,
        studentName = studentName,
        gradeClass = gradeClass,
        mealType = try { MealType.valueOf(mealType) } catch (_: Exception) { MealType.LUNCH },
        mealDate = mealDate,
        timestamp = timestamp,
        serverName = serverName,
        status = try { MealServingStatus.valueOf(status) } catch (_: Exception) { MealServingStatus.SERVED },
        notes = notes,
        syncConflict = syncConflict,
        syncStatus = try { com.example.model.MealSyncState.valueOf(syncStatus) } catch (_: Exception) { com.example.model.MealSyncState.PENDING },
        syncError = syncError,
        retryCount = retryCount,
        nextRetryAt = nextRetryAt,
        needsAttention = needsAttention,
        rejectionReceiptId = rejectionReceiptId
    )

    companion object {
        fun fromDomain(m: MealRecord, isSynced: Boolean = false): MealRecordEntity = MealRecordEntity(
            id = m.id,
            studentId = m.studentId,
            studentNumber = m.studentNumber,
            studentName = m.studentName,
            gradeClass = m.gradeClass,
            mealType = m.mealType.name,
            mealDate = m.mealDate,
            timestamp = m.timestamp,
            serverName = m.serverName,
            status = m.status.name,
            notes = m.notes,
            isSyncedToCloud = isSynced,
            syncConflict = m.syncConflict,
            syncStatus = if (isSynced) "SYNCED" else m.syncStatus.name,
            syncError = if (isSynced) null else m.syncError,
            retryCount = m.retryCount,
            nextRetryAt = m.nextRetryAt,
            needsAttention = m.needsAttention,
            rejectionReceiptId = m.rejectionReceiptId
        )
    }
}

@Entity(
    tableName = "meal_resolution_audit",
    indices = [Index(value = ["mealRecordId"]), Index(value = ["resolvedMealRecordId"]), Index(value = ["occurredAt"])]
)
data class MealResolutionAuditEntity(
    @PrimaryKey val id: String,
    val mealRecordId: String,
    val action: String,
    val actorName: String,
    val actorRole: String,
    val occurredAt: Long,
    val correctionSummary: String? = null,
    val rejectionReceiptId: String? = null,
    val resolvedMealRecordId: String? = null
)

@Entity(
    tableName = "attendance_records",
    indices = [
        Index(value = ["studentId", "lessonDate", "sessionName"], unique = true),
        Index(value = ["gradeClass", "lessonDate"]),
        Index(value = ["isSyncedToCloud"])
    ]
)
data class AttendanceRecordEntity(
    @PrimaryKey
    val id: String,
    val studentId: String,
    val studentNumber: String,
    val studentName: String,
    val gradeClass: String,
    val subject: String,
    val sessionName: String,
    val lessonDate: String,
    val timestamp: Long,
    val teacherName: String,
    val isPresent: Boolean,
    val notes: String = "",
    val isCorrection: Boolean = false,
    val correctedBy: String? = null,
    val isSyncedToCloud: Boolean = false
) {
    fun toDomain(): AttendanceRecord = AttendanceRecord(
        id = id,
        studentId = studentId,
        studentNumber = studentNumber,
        studentName = studentName,
        gradeClass = gradeClass,
        subject = subject,
        sessionName = sessionName,
        lessonDate = lessonDate,
        timestamp = timestamp,
        teacherName = teacherName,
        isPresent = isPresent,
        notes = notes,
        isCorrection = isCorrection,
        correctedBy = correctedBy
    )

    companion object {
        fun fromDomain(a: AttendanceRecord, isSynced: Boolean = false): AttendanceRecordEntity = AttendanceRecordEntity(
            id = a.id,
            studentId = a.studentId,
            studentNumber = a.studentNumber,
            studentName = a.studentName,
            gradeClass = a.gradeClass,
            subject = a.subject,
            sessionName = a.sessionName,
            lessonDate = a.lessonDate,
            timestamp = a.timestamp,
            teacherName = a.teacherName,
            isPresent = a.isPresent,
            notes = a.notes,
            isCorrection = a.isCorrection,
            correctedBy = a.correctedBy,
            isSyncedToCloud = isSynced
        )
    }
}

@Entity(
    tableName = "exam_exceptions",
    indices = [
        Index(value = ["studentId", "examCode"], unique = true),
        Index(value = ["isApproved"]),
        Index(value = ["isSyncedToCloud"])
    ]
)
data class ExamExceptionEntity(
    @PrimaryKey
    val id: String,
    val studentId: String,
    val studentNumber: String,
    val studentName: String,
    val examCode: String,
    val requestedByBursar: String,
    val recommendationReason: String,
    val isApproved: Boolean,
    val approvedByHeadTeacher: String? = null,
    val requestedAt: Long,
    val approvedAt: Long? = null,
    val isSyncedToCloud: Boolean = false,
    val decisionStatus: String = if (isApproved) "APPROVED" else "PENDING",
    val decisionReason: String? = null,
    val updatedAt: Long = approvedAt ?: requestedAt
) {
    fun toDomain(): ExamException = ExamException(
        id = id,
        studentId = studentId,
        studentNumber = studentNumber,
        studentName = studentName,
        examCode = examCode,
        requestedByBursar = requestedByBursar,
        recommendationReason = recommendationReason,
        isApproved = isApproved,
        approvedByHeadTeacher = approvedByHeadTeacher,
        requestedAt = requestedAt,
        approvedAt = approvedAt,
        decisionStatus = try {
            com.example.model.ExamExceptionDecisionStatus.valueOf(decisionStatus)
        } catch (_: Exception) {
            if (isApproved) com.example.model.ExamExceptionDecisionStatus.APPROVED
            else com.example.model.ExamExceptionDecisionStatus.PENDING
        },
        decisionReason = decisionReason,
        updatedAt = updatedAt
    )

    companion object {
        fun fromDomain(e: ExamException, isSynced: Boolean = false): ExamExceptionEntity = ExamExceptionEntity(
            id = e.id,
            studentId = e.studentId,
            studentNumber = e.studentNumber,
            studentName = e.studentName,
            examCode = e.examCode,
            requestedByBursar = e.requestedByBursar,
            recommendationReason = e.recommendationReason,
            isApproved = e.isApproved,
            approvedByHeadTeacher = e.approvedByHeadTeacher,
            requestedAt = e.requestedAt,
            approvedAt = e.approvedAt,
            isSyncedToCloud = isSynced,
            decisionStatus = e.decisionStatus.name,
            decisionReason = e.decisionReason,
            updatedAt = e.updatedAt
        )
    }
}


/** Last server-confirmed entitlement snapshot; local rows are never treated as authority. */
@Entity(
    tableName = "meal_entitlements",
    primaryKeys = ["schoolId", "studentId", "mealType"],
    indices = [
        Index(value = ["schoolId", "studentId"]),
        Index(value = ["schoolId", "mealType"])
    ]
)
data class MealEligibilityEntity(
    val schoolId: String,
    val studentId: String,
    val mealType: String,
    val isEligible: Boolean,
    val effectiveFrom: String,
    val effectiveUntil: String?,
    val updatedBy: String,
    val updatedAt: String,
    val lastSyncedAt: Long
)
