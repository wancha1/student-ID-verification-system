package com.example.data.sync

import com.example.data.local.AttendanceRecordEntity
import com.example.data.local.CardEntity
import com.example.data.local.ExamExceptionEntity
import com.example.data.local.MealRecordEntity
import com.example.data.local.MealResolutionAuditEntity
import com.example.data.local.MealEligibilityEntity
import com.example.data.local.ScanLogEntity
import com.example.data.local.StudentEntity\nimport com.example.data.local.SchoolClassEntity\nimport com.example.data.local.SchoolStreamEntity
import com.example.model.FeeStatus
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Remote cloud backend abstraction (e.g. Firebase Firestore or remote school cluster).
 * Enables offline-first architecture to push logs and pull latest updates when online.
 */
enum class MealRecordSyncStatus { INSERTED, ALREADY_ACCEPTED, DUPLICATE_CONFLICT, REJECTED_BY_SERVER, RETRYABLE_FAILURE }

/**
 * HTTP status alone is never proof of a business-rule rejection.
 * A meal may enter REJECTED_BY_SERVER only after the RPC returns an explicit,
 * authenticated structured rejection outcome with a durable server receipt.
 * Until that contract is deployed, all HTTP failures remain retryable/fail-closed.
 */
internal fun classifyMealHttpStatus(@Suppress("UNUSED_PARAMETER") httpStatus: Int): MealRecordSyncStatus =
    MealRecordSyncStatus.RETRYABLE_FAILURE

internal data class ParsedMealServerOutcome(
    val status: MealRecordSyncStatus,
    val receiptId: String? = null,
    val reason: String? = null
)

internal fun parseMealServerOutcome(serverOutcome: JsonObject): ParsedMealServerOutcome {
    val statusText = serverOutcome["status"]?.jsonPrimitive?.contentOrNull
        ?: throw IllegalStateException("Meal sync response omitted status")
    val status = when (statusText.uppercase()) {
        "INSERTED" -> MealRecordSyncStatus.INSERTED
        "ALREADY_ACCEPTED" -> MealRecordSyncStatus.ALREADY_ACCEPTED
        "DUPLICATE_CONFLICT" -> MealRecordSyncStatus.DUPLICATE_CONFLICT
        "REJECTED_BY_SERVER" -> MealRecordSyncStatus.REJECTED_BY_SERVER
        else -> throw IllegalStateException("Unknown meal sync outcome from server: $statusText")
    }
    val receiptId = serverOutcome["receipt_id"]?.jsonPrimitive?.contentOrNull
    if (status == MealRecordSyncStatus.REJECTED_BY_SERVER && receiptId.isNullOrBlank()) {
        throw IllegalStateException("Server rejection omitted its durable receipt ID")
    }
    return ParsedMealServerOutcome(status, receiptId, serverOutcome["reason"]?.jsonPrimitive?.contentOrNull)
}

data class MealRecordSyncOutcome(
    val recordId: String,
    val status: MealRecordSyncStatus,
    val reason: String? = null,
    val receiptId: String? = null
)

interface RemoteCloudDataSource {\n    suspend fun fetchSchoolClasses(): Result<List<SchoolClassEntity>> = Result.success(emptyList())\n    suspend fun fetchSchoolStreams(): Result<List<SchoolStreamEntity>> = Result.success(emptyList())
    suspend fun fetchStudentsUpdatedSince(timestamp: Long): Result<List<StudentEntity>>
    suspend fun fetchCardsUpdatedSince(timestamp: Long): Result<List<CardEntity>>
    suspend fun fetchGateLogsUpdatedSince(timestamp: Long): Result<List<ScanLogEntity>> = Result.success(emptyList())
    suspend fun fetchAllRemoteMealRecords(): Result<List<MealRecordEntity>>
    suspend fun fetchMealResolutionEvents(): Result<List<com.example.data.local.MealResolutionAuditEntity>> = Result.success(emptyList())
    suspend fun fetchAllRemoteAttendanceRecords(): Result<List<AttendanceRecordEntity>>
    suspend fun fetchAllRemoteExamExceptions(): Result<List<ExamExceptionEntity>>
    suspend fun pushStudentChanges(students: List<StudentEntity>): Result<Unit>
    suspend fun decideStudentRegistration(studentId: String, decision: String, reason: String?): Result<String>
    suspend fun pushCardChanges(cards: List<CardEntity>): Result<Unit>
    suspend fun pushGateLogs(logs: List<ScanLogEntity>): Result<Unit>
    suspend fun pushMealRecords(meals: List<MealRecordEntity>): Result<List<MealRecordSyncOutcome>>
    suspend fun resolveRejectedMeal(originalMeal: MealRecordEntity, resolvedMeal: MealRecordEntity?, action: String, reason: String, requestId: String, receiptId: String): Result<String> =
        Result.failure(UnsupportedOperationException("Server-side rejected-meal resolution is not supported."))
    suspend fun fetchMealEligibility(): Result<List<MealEligibilityEntity>> = Result.success(emptyList())
    suspend fun setMealEligibility(studentIds: List<String>, mealType: String, eligible: Boolean, effectiveFrom: String, effectiveUntil: String?): Result<Unit> =
        Result.failure(UnsupportedOperationException("Meal eligibility management is not supported by this backend."))
    suspend fun pushAttendanceRecords(attendance: List<AttendanceRecordEntity>): Result<Unit>
    suspend fun pushExamExceptions(exceptions: List<ExamExceptionEntity>): Result<Unit>
    /** Downloads all available cloud student photos for existing-device backfill. */
    suspend fun refreshStudentPhotos(): Result<Map<String, String>> = Result.success(emptyMap())
    suspend fun fetchAllRemoteStudents(): Result<List<StudentEntity>>
    suspend fun fetchAllRemoteCards(): Result<List<CardEntity>>
    suspend fun updateRemoteFeeStatus(studentId: String, newStatus: FeeStatus, outstandingAmount: Double, updatedAt: Long): Result<Unit>
    suspend fun deleteRemoteStudent(studentId: String, updatedAt: Long): Result<Unit>
    suspend fun updateRemoteCard(card: CardEntity): Result<Unit>
}

/**
 * In-memory cloud backend for offline simulation & isolated integration tests.
 */
class InMemoryCloudBackend : RemoteCloudDataSource {
    fun resetRemoteState() {
        remoteStudentsMap.clear()
        remoteCardsMap.clear()
        remoteLogsList.clear()
        remoteMealsList.clear()
        remoteAttendanceList.clear()
        remoteExceptionsList.clear()
        remoteMealResolutionEvents.clear()
    }

    private val mutex = Mutex()
    private val remoteStudentsMap = mutableMapOf<String, StudentEntity>()
    private val remoteCardsMap = mutableMapOf<String, CardEntity>()
    private val remoteLogsList = mutableListOf<ScanLogEntity>()
    private val remoteMealsList = mutableListOf<MealRecordEntity>()
    private val remoteAttendanceList = mutableListOf<AttendanceRecordEntity>()
    private val remoteExceptionsList = mutableListOf<ExamExceptionEntity>()
    private val remoteMealResolutionEvents = linkedMapOf<String, MealResolutionAuditEntity>()

    suspend fun seedRemoteMealResolutionEvents(events: List<MealResolutionAuditEntity>) = mutex.withLock {
        events.forEach { event -> remoteMealResolutionEvents[event.id] = event }
    }

    override suspend fun fetchStudentsUpdatedSince(timestamp: Long): Result<List<StudentEntity>> = mutex.withLock {
        delay(50)
        val modified = remoteStudentsMap.values.filter { it.updatedAt > timestamp }
        Result.success(modified)
    }

    override suspend fun fetchCardsUpdatedSince(timestamp: Long): Result<List<CardEntity>> = mutex.withLock {
        delay(50)
        val modified = remoteCardsMap.values.filter { it.updatedAt > timestamp }
        Result.success(modified)
    }

    override suspend fun fetchGateLogsUpdatedSince(timestamp: Long): Result<List<ScanLogEntity>> = mutex.withLock {
        delay(50)
        val modified = remoteLogsList.filter { it.timestamp > timestamp }
        Result.success(modified)
    }

    override suspend fun fetchAllRemoteMealRecords(): Result<List<MealRecordEntity>> = mutex.withLock {
        Result.success(remoteMealsList.toList())
    }

    override suspend fun fetchMealResolutionEvents(): Result<List<MealResolutionAuditEntity>> = mutex.withLock {
        Result.success(remoteMealResolutionEvents.values.toList())
    }

    override suspend fun fetchAllRemoteAttendanceRecords(): Result<List<AttendanceRecordEntity>> = mutex.withLock {
        Result.success(remoteAttendanceList.toList())
    }

    override suspend fun fetchAllRemoteExamExceptions(): Result<List<ExamExceptionEntity>> = mutex.withLock {
        Result.success(remoteExceptionsList.toList())
    }

    override suspend fun pushStudentChanges(students: List<StudentEntity>): Result<Unit> = mutex.withLock {
        delay(50)
        students.forEach { student ->
            val existing = remoteStudentsMap[student.id]
            if (existing == null || student.updatedAt >= existing.updatedAt) {
                remoteStudentsMap[student.id] = student
            }
        }
        Result.success(Unit)
    }

    override suspend fun decideStudentRegistration(studentId: String, decision: String, reason: String?): Result<String> = mutex.withLock {
        if (decision !in setOf("APPROVE", "REJECT")) return@withLock Result.failure(IllegalArgumentException("Unknown registration decision."))
        if (decision == "REJECT" && reason.orEmpty().trim().length < 10) {
            return@withLock Result.failure(IllegalArgumentException("A rejection reason of at least 10 characters is required."))
        }
        val student = remoteStudentsMap[studentId]
            ?: return@withLock Result.failure(NoSuchElementException("Student registration not found in the remote roster."))
        if (student.registrationStatus != "PENDING") {
            return@withLock Result.failure(IllegalStateException("Only pending registrations can be decided."))
        }
        val status = if (decision == "APPROVE") "APPROVED" else "REJECTED"
        remoteStudentsMap[studentId] = student.copy(registrationStatus = status, updatedAt = System.currentTimeMillis())
        Result.success(status)
    }

    override suspend fun pushCardChanges(cards: List<CardEntity>): Result<Unit> = mutex.withLock {
        delay(50)
        cards.forEach { card ->
            val existing = remoteCardsMap[card.id]
            if (existing == null || card.updatedAt >= existing.updatedAt) {
                remoteCardsMap[card.id] = card
            }
        }
        Result.success(Unit)
    }

    override suspend fun pushGateLogs(logs: List<ScanLogEntity>): Result<Unit> = mutex.withLock {
        delay(50)
        logs.forEach { log ->
            if (remoteLogsList.none { it.id == log.id }) {
                remoteLogsList.add(log.copy(isSyncedToCloud = true))
            }
        }
        Result.success(Unit)
    }

    override suspend fun pushMealRecords(meals: List<MealRecordEntity>): Result<List<MealRecordSyncOutcome>> = mutex.withLock {
        delay(50)
        val outcomes = meals.map { meal ->
            when {
                remoteMealsList.any { it.id == meal.id } ->
                    MealRecordSyncOutcome(meal.id, MealRecordSyncStatus.ALREADY_ACCEPTED)
                remoteMealsList.any {
                    it.studentId == meal.studentId &&
                        it.mealType == meal.mealType &&
                        it.mealDate == meal.mealDate
                } -> MealRecordSyncOutcome(
                    meal.id, MealRecordSyncStatus.DUPLICATE_CONFLICT,
                    "Another device already recorded this student's meal for that date"
                )
                meal.status != "SERVED" -> MealRecordSyncOutcome(
                    meal.id, MealRecordSyncStatus.REJECTED_BY_SERVER,
                    "Only completed meal servings can be synchronized",
                    receiptId = java.util.UUID.nameUUIDFromBytes(("memory-receipt:" + meal.id).toByteArray()).toString()
                )
                else -> {
                    remoteMealsList.add(meal.copy(isSyncedToCloud = true, syncStatus = "SYNCED", syncError = null))
                    MealRecordSyncOutcome(meal.id, MealRecordSyncStatus.INSERTED)
                }
            }
        }
        Result.success(outcomes)
    }

    override suspend fun resolveRejectedMeal(originalMeal: MealRecordEntity, resolvedMeal: MealRecordEntity?, action: String, reason: String, requestId: String, receiptId: String): Result<String> = mutex.withLock {
        if (action !in setOf("ACKNOWLEDGE_VOID", "CORRECT_AND_REQUEUE") || reason.trim().length < 5 ||
            receiptId.isBlank() ||
            (action == "CORRECT_AND_REQUEUE" && (resolvedMeal == null || resolvedMeal.id == originalMeal.id)) ||
            (action == "ACKNOWLEDGE_VOID" && resolvedMeal != null)) {
            return@withLock Result.failure(IllegalArgumentException("A valid resolution action and reason are required."))
        }
        Result.success(requestId)
    }

    override suspend fun pushAttendanceRecords(attendance: List<AttendanceRecordEntity>): Result<Unit> = mutex.withLock {
        delay(50)
        attendance.forEach { att ->
            if (remoteAttendanceList.none { it.id == att.id }) {
                remoteAttendanceList.add(att.copy(isSyncedToCloud = true))
            }
        }
        Result.success(Unit)
    }

    override suspend fun pushExamExceptions(exceptions: List<ExamExceptionEntity>): Result<Unit> = mutex.withLock {
        delay(50)
        exceptions.forEach { ex ->
            val existing = remoteExceptionsList.indexOfFirst { it.id == ex.id }
            if (existing >= 0) {
                remoteExceptionsList[existing] = ex.copy(isSyncedToCloud = true)
            } else {
                remoteExceptionsList.add(ex.copy(isSyncedToCloud = true))
            }
        }
        Result.success(Unit)
    }

    override suspend fun fetchAllRemoteStudents(): Result<List<StudentEntity>> = mutex.withLock {
        Result.success(remoteStudentsMap.values.toList())
    }

    override suspend fun fetchAllRemoteCards(): Result<List<CardEntity>> = mutex.withLock {
        Result.success(remoteCardsMap.values.toList())
    }

    override suspend fun updateRemoteFeeStatus(
        studentId: String,
        newStatus: FeeStatus,
        outstandingAmount: Double,
        updatedAt: Long
    ): Result<Unit> = mutex.withLock {
        val existing = remoteStudentsMap[studentId]
        if (existing != null) {
            remoteStudentsMap[studentId] = existing.copy(
                feesStatus = newStatus.name,
                outstandingAmount = outstandingAmount,
                updatedAt = updatedAt
            )
        }
        Result.success(Unit)
    }

    override suspend fun deleteRemoteStudent(studentId: String, updatedAt: Long): Result<Unit> = mutex.withLock {
        val existing = remoteStudentsMap[studentId]
        if (existing != null) {
            remoteStudentsMap[studentId] = existing.copy(isDeleted = true, updatedAt = updatedAt)
        }
        Result.success(Unit)
    }

    override suspend fun updateRemoteCard(card: CardEntity): Result<Unit> = mutex.withLock {
        remoteCardsMap[card.id] = card
        Result.success(Unit)
    }
}
