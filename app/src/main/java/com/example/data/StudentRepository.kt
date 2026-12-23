package com.example.data

import com.example.model.Card
import com.example.data.local.MealEligibilityEntity
import com.example.model.ExeatPass
import com.example.model.FeeStatus
import com.example.model.GuardianNotification
import com.example.model.StaffNotification
import com.example.model.UserRole
import com.example.model.ScanLog
import com.example.model.Student
import com.example.model.StudentScanResult
import com.example.model.SyncInfo
import com.example.model.SyncSummary
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

/**
 * Repository interface for student ID verification & access management.
 * Abstracts the Room local database and cloud synchronization layer.
 */
interface StudentRepository {
    val studentsFlow: Flow<List<Student>>
    val scanLogsFlow: Flow<List<ScanLog>>
    val syncInfoFlow: Flow<SyncInfo>
    val guardianNotificationsFlow: Flow<List<GuardianNotification>>
    fun observeStaffNotifications(role: UserRole): Flow<List<StaffNotification>> = flowOf(emptyList())
    suspend fun saveStaffNotification(notification: StaffNotification): Result<Unit> = Result.failure(UnsupportedOperationException("Staff notifications are not supported by this repository."))
    suspend fun markStaffNotificationRead(id: String, role: UserRole): Result<Unit> = Result.failure(UnsupportedOperationException("Staff notifications are not supported by this repository."))
    suspend fun markAllStaffNotificationsRead(role: UserRole): Result<Unit> = Result.failure(UnsupportedOperationException("Staff notifications are not supported by this repository."))
    val exeatPassesFlow: Flow<List<ExeatPass>>
    val mealEligibilityFlow: Flow<List<MealEligibilityEntity>> get() = flowOf(emptyList())

    suspend fun getStudentById(id: String): Student?
    suspend fun getStudentByStudentNumber(studentNumber: String): Student?
    suspend fun getStudentByCardIdentifier(cardIdentifier: String): Student?

    /**
     * Core Gate Scanning Verification:
     * Parses QR code -> searches local Room DB -> verifies Card lifecycle (ACTIVE vs LOST/REPLACED/DEACTIVATED)
     * -> evaluates fee & day-scholar status -> returns typed result.
     */
    suspend fun verifyStudentByQr(rawQrCode: String): StudentScanResult

    // Student CRUD
    suspend fun updateFeeStatus(studentId: String, newStatus: FeeStatus, outstandingAmount: Double = 0.0): Result<Unit>
    suspend fun refreshMealEligibility(): Result<List<MealEligibilityEntity>> = Result.success(emptyList())
    suspend fun setMealEligibility(studentIds: List<String>, mealType: String, eligible: Boolean, effectiveFrom: String, effectiveUntil: String? = null): Result<Unit> = Result.failure(UnsupportedOperationException("Meal eligibility is not supported by this repository."))
    suspend fun addStudent(student: Student): Result<Unit>
    suspend fun addStudents(students: List<Student>): Result<Unit> = runCatching {
        require(students.isNotEmpty()) { "No student records were supplied." }
        students.forEach { addStudent(it).getOrThrow() }
    }
    suspend fun updateStudent(student: Student): Result<Unit>
    suspend fun decideStudentRegistration(studentId: String, decision: String, reason: String? = null): Result<Unit>
    suspend fun deleteStudent(studentId: String): Result<Unit>

    // Card Lifecycle Management
    fun getCardsForStudentFlow(studentId: String): Flow<List<Card>>
    suspend fun getCardsForStudent(studentId: String): List<Card>
    suspend fun getActiveCardForStudent(studentId: String): Card?
    suspend fun issueCard(studentId: String, customIdentifier: String? = null, reason: String = "Initial issuance"): Result<Card>
    suspend fun reportCardLost(studentId: String, cardId: String, reason: String = "Reported lost by student/guardian"): Result<Card>
    suspend fun issueReplacementCard(studentId: String, oldCardId: String, reason: String = "Replacement card issued"): Result<Card>
    suspend fun deactivateCard(studentId: String, cardId: String, reason: String = "Deactivated by Administrator"): Result<Unit>
    suspend fun reissueCardToSecureV2(studentId: String): Result<Card>

    // Audit Logging
    suspend fun logVerificationScan(log: ScanLog)
    suspend fun clearScanLogs()

    // Cloud Sync
    suspend fun syncWithCloud(): Result<SyncSummary>
    fun setNetworkOnline(isOnline: Boolean)

    // Exeat & Gate Passes
    suspend fun issueExeatPass(pass: ExeatPass): Result<Unit>
    suspend fun markExeatPassUsed(passId: String): Result<Unit>

    // Guardian Notifications
    suspend fun sendGuardianNotification(notification: GuardianNotification): Result<Unit>

    // Maintenance & Sample Data
    suspend fun resetToSampleData()
    fun getLastSyncTimestamp(): Long
    suspend fun allocateNextStudentNumber(year: Int = 2026): String
}

// Multi-Department Extensions
val StudentRepository.database: com.example.data.local.AppDatabase?
    get() = (this as? com.example.data.RoomStudentRepository)?.getAppDatabase()

val StudentRepository.syncManagerInstance: com.example.data.sync.SyncManager?
    get() = (this as? com.example.data.RoomStudentRepository)?.getSyncManager()
