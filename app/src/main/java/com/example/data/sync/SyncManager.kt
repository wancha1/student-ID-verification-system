package com.example.data.sync

import com.example.data.local.AppDatabase
import com.example.data.local.PendingChangeEntity
import com.example.data.local.MealRecordEntity
import com.example.data.local.MealResolutionAuditEntity
import com.example.data.local.SyncEntityType
import com.example.data.local.SyncOperationType
import com.example.data.local.StudentProfileEntity
import com.example.data.local.SyncMetadataEntity
import com.example.model.SyncInfo
import com.example.model.SyncStatus
import com.example.model.SyncSummary
import com.example.model.FeeStatus
import com.example.model.UserRole
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class SyncManager(
    private val database: AppDatabase,
    private val remoteCloudDataSource: RemoteCloudDataSource = InMemoryCloudBackend(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {

    private val syncMutex = Mutex()
    private val _syncInfo = MutableStateFlow(
        SyncInfo(
            status = SyncStatus.SYNCED,
            lastSyncTimestamp = System.currentTimeMillis(),
            isOnline = true,
            pendingLogsCount = 0
        )
    )
    val syncInfo: StateFlow<SyncInfo> = _syncInfo.asStateFlow()

    private var lastSuccessfulSyncTime: Long = 0L
    @Volatile
    private var activeRole: UserRole? = null
    @Volatile
    private var activeHasFinanceAccess: Boolean = false

    fun setActiveRole(role: UserRole?, hasFinanceAccess: Boolean = false) {
        activeRole = role
        activeHasFinanceAccess = (role == UserRole.ADMINISTRATOR && hasFinanceAccess)
    }

    suspend fun resolveRejectedMeal(
        originalMeal: MealRecordEntity, resolvedMeal: MealRecordEntity?, action: String, reason: String, requestId: String, receiptId: String
    ): Result<String> = withContext(ioDispatcher) {
        if (!_syncInfo.value.isOnline) {
            return@withContext Result.failure(IllegalStateException("Connect to the internet before resolving a rejected meal."))
        }
        remoteCloudDataSource.resolveRejectedMeal(originalMeal, resolvedMeal, action, reason, requestId, receiptId)
    }

    suspend fun initialize() = withContext(ioDispatcher) {
        val savedTimeStr = database.syncMetadataDao().getValue("last_sync_timestamp")
        lastSuccessfulSyncTime = savedTimeStr?.toLongOrNull() ?: 0L
        val pendingCount = calculatePendingCount()
        _syncInfo.value = _syncInfo.value.copy(
            lastSyncTimestamp = lastSuccessfulSyncTime,
            pendingLogsCount = pendingCount,
            status = when {
                !_syncInfo.value.isOnline -> SyncStatus.OFFLINE
                pendingCount > 0 -> SyncStatus.NEEDS_SYNC
                else -> SyncStatus.SYNCED
            }
        )
    }

    private suspend fun calculatePendingCount(): Int {
        return database.scanLogDao().getUnsyncedLogsCount() +
                database.mealRecordDao().getUnsynced().size +
                database.mealRecordDao().getSyncConflictCount() +
                database.attendanceRecordDao().getUnsynced().size +
                database.examExceptionDao().getUnsynced().size +
                database.pendingChangeDao().getPendingCount()
    }

    fun setNetworkConnectivity(isOnline: Boolean) {
        val pending = _syncInfo.value.pendingLogsCount
        _syncInfo.value = _syncInfo.value.copy(
            isOnline = isOnline,
            status = if (isOnline) {
                if (pending > 0) SyncStatus.NEEDS_SYNC else SyncStatus.SYNCED
            } else {
                SyncStatus.OFFLINE
            }
        )
    }

    suspend fun notifyLocalLogAdded() = withContext(ioDispatcher) {
        val pending = calculatePendingCount()
        _syncInfo.value = _syncInfo.value.copy(
            pendingLogsCount = pending,
            status = if (!_syncInfo.value.isOnline) SyncStatus.OFFLINE else SyncStatus.NEEDS_SYNC
        )
        // If online, auto-sync in background
        if (_syncInfo.value.isOnline) {
            syncNow()
        }
    }

    suspend fun syncNow(): Result<SyncSummary> = withContext(ioDispatcher) {
        if (!_syncInfo.value.isOnline) {
            _syncInfo.value = _syncInfo.value.copy(
                status = SyncStatus.OFFLINE,
                errorMessage = "Device is offline. Using local cached data."
            )
            return@withContext Result.failure(IllegalStateException("Cannot sync while offline"))
        }

        syncMutex.withLock {
            _syncInfo.value = _syncInfo.value.copy(status = SyncStatus.SYNCING, errorMessage = null)
            try {
                // 1. Upload unsynced local gate verification logs to cloud
                val unsyncedLogs = database.scanLogDao().getUnsyncedLogs()
                var logsUploadedCount = 0
                if (unsyncedLogs.isNotEmpty()) {
                    val uploadResult = remoteCloudDataSource.pushGateLogs(unsyncedLogs)
                    if (uploadResult.isSuccess) {
                        database.scanLogDao().markLogsAsSynced(unsyncedLogs.map { it.id })
                        logsUploadedCount += unsyncedLogs.size
                    }
                }

                // 2. Upload meal records independently. Terminal server rejection is saved
                // on that row only. Transport failures remain pending and never stop the
                // student outbox or remote pull later in this sync cycle.
                var mealSyncWarning: String? = null
                var rejectedMealCount = 0
                var firstMealRejectionReason: String? = null
                val unsyncedMeals = database.mealRecordDao().getDueForSync(System.currentTimeMillis())
                if (unsyncedMeals.isNotEmpty()) {
                    val mealUpload = remoteCloudDataSource.pushMealRecords(unsyncedMeals)
                    if (mealUpload.isSuccess) {
                        for (outcome in mealUpload.getOrThrow()) {
                            when (outcome.status) {
                                MealRecordSyncStatus.INSERTED,
                                MealRecordSyncStatus.ALREADY_ACCEPTED -> {
                                    database.mealRecordDao().markSynced(listOf(outcome.recordId))
                                    logsUploadedCount++
                                }
                                MealRecordSyncStatus.DUPLICATE_CONFLICT -> {
                                    database.mealRecordDao().markSyncConflict(
                                        listOf(outcome.recordId),
                                        outcome.reason ?: "Another device already recorded this student's meal for that date"
                                    )
                                }
                                MealRecordSyncStatus.REJECTED_BY_SERVER -> {
                                    val reason = outcome.reason ?: "The server rejected this meal record"
                                    database.mealRecordDao().markRejectedByServer(outcome.recordId, reason, outcome.receiptId ?: throw IllegalStateException("Server rejection omitted receipt ID"))
                                    rejectedMealCount++
                                    if (firstMealRejectionReason == null) firstMealRejectionReason = reason
                                }
                                MealRecordSyncStatus.RETRYABLE_FAILURE -> {
                                    val source = unsyncedMeals.firstOrNull { it.id == outcome.recordId }
                                    if (source != null) scheduleMealRetry(source, outcome.reason ?: "Temporary or unknown server outcome")
                                    if (mealSyncWarning == null) mealSyncWarning = outcome.reason
                                }
                            }
                        }
                        val returnedIds = mealUpload.getOrThrow().map { it.recordId }.toSet()
                        val omittedOutcomes = unsyncedMeals.filter { it.id !in returnedIds }
                        omittedOutcomes.forEach { scheduleMealRetry(it, "The server returned no outcome for this meal; it needs another attempt.") }
                        if (omittedOutcomes.isNotEmpty() && mealSyncWarning == null) {
                            mealSyncWarning = "Some meal uploads had no server outcome and remain pending."
                        }
                    } else {
                        val reason = mealUpload.exceptionOrNull()?.localizedMessage
                            ?: "Meal upload failed temporarily; records will be retried"
                        unsyncedMeals.forEach { scheduleMealRetry(it, reason) }
                        mealSyncWarning = reason
                    }
                }

                // 3. Upload unsynced classroom attendance records.
                val unsyncedAttendance = database.attendanceRecordDao().getUnsynced()
                if (unsyncedAttendance.isNotEmpty()) {
                    val result = remoteCloudDataSource.pushAttendanceRecords(unsyncedAttendance)
                    if (result.isSuccess) {
                        database.attendanceRecordDao().markSynced(unsyncedAttendance.map { it.id })
                        logsUploadedCount += unsyncedAttendance.size
                    }
                }

                // 4. Upload bursar requests / leadership approvals for exam exceptions.
                val unsyncedExceptions = database.examExceptionDao().getUnsynced()
                if (unsyncedExceptions.isNotEmpty()) {
                    val result = remoteCloudDataSource.pushExamExceptions(unsyncedExceptions)
                    if (result.isSuccess) {
                        database.examExceptionDao().markSynced(unsyncedExceptions.map { it.id })
                        logsUploadedCount += unsyncedExceptions.size
                    }
                }

                // Dispatch local outbox mutations before pulling remote state, so a remote
                // snapshot cannot overwrite a local change that has not yet been uploaded.
                val queueAttemptTime = System.currentTimeMillis()
                val pendingChanges = database.pendingChangeDao().getPendingChanges() // Includes PENDING and FAILED for retry
                val batchedStudentChanges = pendingChanges.filter {
                    it.entityType == SyncEntityType.STUDENT && it.operationType != SyncOperationType.DELETE
                }
                val handledStudentChangeIds = batchedStudentChanges.map { it.changeId }.toSet()
                val studentChangesById = batchedStudentChanges.groupBy { it.recordId }
                // Upload student registrations in bounded batches instead of one network request per student.
                for (group in studentChangesById.entries.chunked(100)) {
                    val studentsToUpload = mutableListOf<com.example.data.local.StudentEntity>()
                    val changesForUpload = mutableListOf<PendingChangeEntity>()
                    for ((studentId, changes) in group) {
                        val student = database.studentDao().getStudentById(studentId)
                        if (student == null) {
                            changes.forEach { change ->
                                database.pendingChangeDao().recordFailure(change.changeId, "Queued student $studentId is missing locally", queueAttemptTime)
                            }
                        } else {
                            studentsToUpload.add(student)
                            changesForUpload.addAll(changes)
                        }
                    }
                    if (studentsToUpload.isNotEmpty()) {
                        val dispatchResult = remoteCloudDataSource.pushStudentChanges(studentsToUpload)
                        changesForUpload.forEach { change ->
                            if (dispatchResult.isSuccess) {
                                database.pendingChangeDao().markSynced(change.changeId, queueAttemptTime)
                            } else {
                                database.pendingChangeDao().recordFailure(
                                    change.changeId,
                                    dispatchResult.exceptionOrNull()?.localizedMessage ?: "Remote student batch upload failed",
                                    queueAttemptTime
                                )
                            }
                        }
                    }
                }
                for (change in pendingChanges.filterNot { it.changeId in handledStudentChangeIds }) {
                    val dispatchResult = dispatchPendingChange(change)
                    if (dispatchResult.isSuccess) {
                        database.pendingChangeDao().markSynced(change.changeId, queueAttemptTime)
                    } else {
                        database.pendingChangeDao().recordFailure(
                            change.changeId,
                            dispatchResult.exceptionOrNull()?.localizedMessage ?: "Remote dispatch failed",
                            queueAttemptTime
                        )
                    }
                }

                if (activeRole == UserRole.ADMINISTRATOR && activeHasFinanceAccess) {
                    val pendingFeeChanges = database.pendingChangeDao().getPendingFeeChanges()
                    for (feeChange in pendingFeeChanges) {
                        val dispatchResult = dispatchPendingChange(feeChange)
                        if (dispatchResult.isSuccess) {
                            database.pendingChangeDao().markSynced(feeChange.changeId, queueAttemptTime)
                        } else {
                            database.pendingChangeDao().recordFailure(
                                feeChange.changeId,
                                dispatchResult.exceptionOrNull()?.localizedMessage ?: "Remote fee update failed",
                                queueAttemptTime
                            )
                        }
                    }
                }

                // Refresh the school catalogue before roster records so registration can use
                // server-issued permanent IDs while offline.
                val classCatalogueResult = remoteCloudDataSource.fetchSchoolClasses()
                if (classCatalogueResult.isFailure) {
                    throw classCatalogueResult.exceptionOrNull() ?: IllegalStateException("Failed to fetch school classes")
                }
                val streamCatalogueResult = remoteCloudDataSource.fetchSchoolStreams()
                if (streamCatalogueResult.isFailure) {
                    throw streamCatalogueResult.exceptionOrNull() ?: IllegalStateException("Failed to fetch school streams")
                }
                val classCatalogue = classCatalogueResult.getOrThrow()
                val streamCatalogue = streamCatalogueResult.getOrThrow()
                if (classCatalogue.isNotEmpty()) database.schoolClassDao().upsertClasses(classCatalogue)
                if (streamCatalogue.isNotEmpty()) database.schoolClassDao().upsertStreams(streamCatalogue)

                // 5. Fetch modified student records from cloud (since last sync time)
                val fetchStudentsResult = remoteCloudDataSource.fetchStudentsUpdatedSince((lastSuccessfulSyncTime - 5000).coerceAtLeast(-1L))
                if (fetchStudentsResult.isFailure) {
                    throw fetchStudentsResult.exceptionOrNull() ?: IllegalStateException("Failed to fetch remote students")
                }
                var studentsDownloadedCount = 0
                var studentsUpdatedCount = 0
                run {
                    val remoteStudents = fetchStudentsResult.getOrThrow()
                    studentsDownloadedCount = remoteStudents.size
                    for (remoteStudent in remoteStudents) {
                        val local = database.studentDao().getStudentById(remoteStudent.id)
                        // Conflict resolution: Last-Write-Wins based on updatedAt
                        if (local == null || remoteStudent.updatedAt >= local.updatedAt) {
                            // A Storage download may be unavailable until this staff account
                            // receives its custom claims. Never replace a working local photo
                            // with null during an otherwise successful roster sync.
                            val studentWithPhotoFallback = remoteStudent.copy(
                                photoUrl = remoteStudent.photoUrl ?: local?.photoUrl
                            )
                            database.studentDao().insertOrUpdateStudent(studentWithPhotoFallback)
                            database.studentProfileDao().insertOrUpdateProfile(
                                StudentProfileEntity.fromStudent(studentWithPhotoFallback.toDomain())
                            )
                            studentsUpdatedCount++
                        }
                    }
                }

                // One-time backfill for existing installations. Unlike the normal
                // incremental student query, this explicitly retries every stored photo
                // until Storage access succeeds for all cloud photos.
                val photoRefreshMarker = database.syncMetadataDao().getValue("last_student_photo_refresh_timestamp")
                if (photoRefreshMarker == null) {
                    val photoRefreshResult = remoteCloudDataSource.refreshStudentPhotos()
                    if (photoRefreshResult.isSuccess) {
                        for ((studentId, localPhotoUri) in photoRefreshResult.getOrThrow()) {
                            val localStudent = database.studentDao().getStudentById(studentId)
                            if (localStudent != null && localStudent.photoUrl != localPhotoUri) {
                                val updatedLocal = localStudent.copy(photoUrl = localPhotoUri)
                                database.studentDao().insertOrUpdateStudent(updatedLocal)
                                database.studentProfileDao().insertOrUpdateProfile(
                                    StudentProfileEntity.fromStudent(updatedLocal.toDomain())
                                )
                            }
                        }
                        val refreshedAt = System.currentTimeMillis()
                        database.syncMetadataDao().setValue(
                            SyncMetadataEntity("last_student_photo_refresh_timestamp", refreshedAt.toString(), refreshedAt)
                        )
                    }
                    // On failure, leave the marker unset so a later sync retries.
                    // Photo refresh does not block access-record synchronization.
                }

                // 6. Fetch the school card snapshot from cloud.
                // Card lifecycle changes must reach offline verifiers even when device clocks
                // differ: client-written updated_at_ms values are not a safe cross-device cursor.
                // Card sets are bounded by issued credentials and the fetch implementation pages
                // results; monotonic revocation handling below prevents stale ACTIVE rows reviving
                // locally revoked credentials.
                val fetchCardsResult = remoteCloudDataSource.fetchAllRemoteCards()
                if (fetchCardsResult.isFailure) {
                    throw fetchCardsResult.exceptionOrNull() ?: IllegalStateException("Failed to fetch remote cards")
                }
                run {
                    val remoteCards = fetchCardsResult.getOrThrow()
                    for (remoteCard in remoteCards) {
                        val local = database.cardDao().getCardByIdIncludingDeleted(remoteCard.id)
                        // Revocation is monotonic: an ACTIVE copy must never overwrite a revoked/deleted card.
                        val localIsRevoked = local != null && (local.status in listOf("LOST", "REPLACED", "DEACTIVATED") || local.isDeleted)
                        val remoteIsRevoked = remoteCard.status in listOf("LOST", "REPLACED", "DEACTIVATED") || remoteCard.isDeleted
                        val remoteIsActive = remoteCard.status == "ACTIVE" && !remoteCard.isDeleted
                        if (localIsRevoked && remoteIsActive) continue

                        // A remote revocation wins over a stale local ACTIVE copy, regardless of device clock skew.
                        if (remoteIsRevoked && local != null && local.status == "ACTIVE" && !local.isDeleted) {
                            database.cardDao().insertOrUpdateCard(remoteCard)
                            continue
                        }

                        if (local == null || remoteCard.updatedAt >= local.updatedAt) {
                            database.cardDao().insertOrUpdateCard(remoteCard)
                        }
                    }
                }

                // 7. Pull remote gate logs, meals, and role-permitted department records.
                val role = activeRole
                val shouldPullGateLogs = role == null || role in setOf(
                    UserRole.ADMINISTRATOR,
                    UserRole.HEAD_TEACHER_MANAGEMENT,
                    UserRole.GATE_STAFF
                )
                if (shouldPullGateLogs) {
                    val remoteGateLogsResult = remoteCloudDataSource.fetchGateLogsUpdatedSince(
                        (lastSuccessfulSyncTime - 5000).coerceAtLeast(-1L)
                    )
                    if (remoteGateLogsResult.isFailure) {
                        throw remoteGateLogsResult.exceptionOrNull()
                            ?: IllegalStateException("Failed to fetch remote gate logs")
                    }
                    val newRemoteLogs = remoteGateLogsResult.getOrThrow().mapNotNull { remoteLog ->
                        val local = database.scanLogDao().getScanLogById(remoteLog.id)
                        if (local != null) {
                            null
                        } else {
                            val resolvedGrade = remoteLog.gradeClass.ifBlank {
                                remoteLog.studentId?.let { database.studentDao().getStudentById(it)?.gradeClass }.orEmpty()
                            }
                            remoteLog.copy(gradeClass = resolvedGrade, isSyncedToCloud = true)
                        }
                    }
                    if (newRemoteLogs.isNotEmpty()) {
                        database.scanLogDao().insertLogs(newRemoteLogs)
                    }
                }

                val shouldPullMeals = role == null || role in setOf(
                    UserRole.ADMINISTRATOR,
                    UserRole.HEAD_TEACHER_MANAGEMENT,
                    UserRole.MEAL_SERVING_STAFF
                )
                if (shouldPullMeals) {
                    val remoteMealsResult = remoteCloudDataSource.fetchAllRemoteMealRecords()
                    if (remoteMealsResult.isFailure) {
                        throw remoteMealsResult.exceptionOrNull()
                            ?: IllegalStateException("Failed to fetch remote meal records")
                    }
                    for (remoteMeal in remoteMealsResult.getOrThrow()) {
                        val local = database.mealRecordDao().findServing(
                            remoteMeal.studentId, remoteMeal.mealType, remoteMeal.mealDate
                        )
                        if (local == null || remoteMeal.timestamp >= local.timestamp) {
                            database.mealRecordDao().insertOrUpdate(
                                remoteMeal.copy(
                                    studentNumber = remoteMeal.studentNumber.ifBlank { local?.studentNumber.orEmpty() },
                                    studentName = remoteMeal.studentName.ifBlank { local?.studentName.orEmpty() },
                                    gradeClass = remoteMeal.gradeClass.ifBlank { local?.gradeClass.orEmpty() },
                                    isSyncedToCloud = true
                                )
                            )
                        }
                    }
                }

                // Server-authoritative rejected-meal resolution history is readable only
                // by school leadership. RLS independently enforces the same boundary.
                val shouldPullMealResolutionEvents = role in setOf(
                    UserRole.ADMINISTRATOR,
                    UserRole.HEAD_TEACHER_MANAGEMENT
                )
                if (shouldPullMealResolutionEvents) {
                    val remoteResolutionEventsResult = remoteCloudDataSource.fetchMealResolutionEvents()
                    if (remoteResolutionEventsResult.isFailure) {
                        throw remoteResolutionEventsResult.exceptionOrNull()
                            ?: IllegalStateException("Failed to fetch remote meal resolution history")
                    }
                    val remoteResolutionEvents = remoteResolutionEventsResult.getOrThrow()
                    if (remoteResolutionEvents.isNotEmpty()) {
                        database.mealResolutionAuditDao().upsertAll(remoteResolutionEvents)
                    }
                }

                val shouldPullAttendance = role == null || role == UserRole.TEACHERS
                if (shouldPullAttendance) {
                    val remoteAttendanceResult = remoteCloudDataSource.fetchAllRemoteAttendanceRecords()
                    if (remoteAttendanceResult.isFailure) {
                        throw remoteAttendanceResult.exceptionOrNull()
                            ?: IllegalStateException("Failed to fetch remote attendance records")
                    }
                    for (remoteRecord in remoteAttendanceResult.getOrThrow()) {
                        val local = database.attendanceRecordDao().findAttendance(
                            remoteRecord.studentId, remoteRecord.lessonDate, remoteRecord.sessionName
                        )
                        if (local == null || remoteRecord.timestamp >= local.timestamp) {
                            database.attendanceRecordDao().insertOrUpdate(
                                remoteRecord.copy(isSyncedToCloud = true)
                            )
                        }
                    }
                }

                val shouldPullExceptions = role == null || role in setOf(
                    UserRole.ADMINISTRATOR,
                    UserRole.HEAD_TEACHER_MANAGEMENT,
                    UserRole.EXAMINATION_STAFF,
                    UserRole.BURSAR_FINANCE
                )
                if (shouldPullExceptions) {
                    val remoteExceptionsResult = remoteCloudDataSource.fetchAllRemoteExamExceptions()
                    if (remoteExceptionsResult.isFailure) {
                        throw remoteExceptionsResult.exceptionOrNull()
                            ?: IllegalStateException("Failed to fetch remote exam exceptions")
                    }
                    for (remoteRecord in remoteExceptionsResult.getOrThrow()) {
                        val local = database.examExceptionDao().findException(
                            remoteRecord.studentId, remoteRecord.examCode
                        )
                        val remoteUpdatedAt = remoteRecord.updatedAt
                        val localUpdatedAt = local?.updatedAt ?: Long.MIN_VALUE
                        if (local == null || remoteUpdatedAt >= localUpdatedAt) {
                            database.examExceptionDao().insertOrUpdate(
                                remoteRecord.copy(isSyncedToCloud = true)
                            )
                        }
                    }
                }

                val now = System.currentTimeMillis()

                // 8. Only advance the sync watermark when all local outbox/log records
                // are confirmed uploaded. Failed items remain visible and retryable.
                val pendingAfter = calculatePendingCount()
                if (pendingAfter == 0) {
                    lastSuccessfulSyncTime = now
                    database.syncMetadataDao().setValue(
                        SyncMetadataEntity("last_sync_timestamp", now.toString(), now)
                    )
                    _syncInfo.value = _syncInfo.value.copy(
                        status = SyncStatus.SYNCED,
                        lastSyncTimestamp = now,
                        pendingLogsCount = 0,
                        errorMessage = null
                    )
                } else {
                    // Surface the actual first failed outbox item. A generic pending count
                    // made permission, configuration, and connectivity failures impossible
                    // to distinguish during on-device troubleshooting.
                    val firstFailure = database.pendingChangeDao().getFailedChanges().firstOrNull()
                    val failureDetail = firstFailure?.let { change ->
                        "${change.entityType} ${change.operationType} (${change.recordId}): ${change.lastError ?: "Remote write failed"}"
                    }
                    val mealConflictCount = database.mealRecordDao().getSyncConflictCount()
                    val rejectedMealTotal = database.mealRecordDao().getRejectedByServerCount()
                    val needsAttentionCount = database.mealRecordDao().getNeedsAttentionCount()
                    val persistentRejectionReason = firstMealRejectionReason
                        ?: database.mealRecordDao().getLatestServerRejectionReason()
                    val needsAttentionReason = database.mealRecordDao().getLatestNeedsAttentionReason()
                    val message = when {
                        rejectedMealTotal > 0 -> "$rejectedMealTotal meal record(s) need management review: ${persistentRejectionReason.orEmpty()}"
                        needsAttentionCount > 0 -> "$needsAttentionCount meal record(s) need attention. Automatic retries stopped: ${needsAttentionReason.orEmpty()}"
                        mealConflictCount > 0 -> "$mealConflictCount meal serving conflict(s): another device already recorded this student’s meal for that date. Review the flagged entries."
                        mealSyncWarning != null -> mealSyncWarning!!
                        else -> failureDetail ?: "$pendingAfter local change(s) remain unsynchronized; they will be retried."
                    }
                    _syncInfo.value = _syncInfo.value.copy(
                        status = SyncStatus.SYNC_FAILED,
                        pendingLogsCount = pendingAfter,
                        errorMessage = message
                    )
                    return@withLock Result.failure(IllegalStateException(message))
                }

                val summary = SyncSummary(
                    studentsDownloaded = studentsDownloadedCount,
                    studentsUpdated = studentsUpdatedCount,
                    logsUploaded = logsUploadedCount,
                    timestamp = now
                )
                Result.success(summary)
            } catch (e: Exception) {
                _syncInfo.value = _syncInfo.value.copy(
                    status = SyncStatus.SYNC_FAILED,
                    errorMessage = e.localizedMessage ?: "Synchronization failed"
                )
                Result.failure(e)
            }
        }
    }

    private suspend fun scheduleMealRetry(meal: com.example.data.local.MealRecordEntity, reason: String) {
        val schedule = MealRetryPolicy.next(meal.retryCount, System.currentTimeMillis())
        database.mealRecordDao().recordRetryFailure(
            id = meal.id,
            retryCount = schedule.retryCount,
            nextRetryAt = schedule.nextRetryAt,
            needsAttention = schedule.needsAttention,
            reason = reason.take(500)
        )
    }

    private suspend fun dispatchPendingChange(change: PendingChangeEntity): Result<Unit> {
        return when (change.entityType) {
            SyncEntityType.STUDENT -> {
                if (change.operationType == SyncOperationType.DELETE) {
                    remoteCloudDataSource.deleteRemoteStudent(change.recordId, change.createdAt)
                } else {
                    val student = database.studentDao().getStudentById(change.recordId)
                        ?: return Result.failure(IllegalStateException("Queued student ${change.recordId} is missing locally"))
                    remoteCloudDataSource.pushStudentChanges(listOf(student))
                }
            }

            SyncEntityType.CARD -> {
                if (change.operationType == SyncOperationType.DELETE) {
                    Result.failure(IllegalArgumentException("Card deletion is not a supported sync operation"))
                } else {
                    val card = database.cardDao().getCardById(change.recordId)
                        ?: return Result.failure(IllegalStateException("Queued card ${change.recordId} is missing locally"))
                    // Upsert the full current local state; this is idempotent and also
                    // handles a retry where the remote card has not been created yet.
                    remoteCloudDataSource.pushCardChanges(listOf(card))
                }
            }

            SyncEntityType.FEE_STATUS -> {
                val student = database.studentDao().getStudentById(change.recordId)
                    ?: return Result.failure(IllegalStateException("Queued fee update has no local student ${change.recordId}"))
                val feeStatus = try {
                    FeeStatus.valueOf(student.feesStatus)
                } catch (e: Exception) {
                    return Result.failure(IllegalStateException("Unknown fee status '${student.feesStatus}' for ${change.recordId}", e))
                }
                remoteCloudDataSource.updateRemoteFeeStatus(
                    studentId = student.id,
                    newStatus = feeStatus,
                    outstandingAmount = student.outstandingAmount,
                    updatedAt = student.updatedAt
                )
            }

            SyncEntityType.SCAN_LOG -> {
                val log = database.scanLogDao().getScanLogById(change.recordId)
                    ?: return Result.failure(IllegalStateException("Queued scan log ${change.recordId} is missing locally"))
                remoteCloudDataSource.pushGateLogs(listOf(log))
            }

            else -> Result.failure(IllegalArgumentException("Unsupported queued entity type '${change.entityType}'"))
        }
    }

    fun getLastSyncTimestamp(): Long = lastSuccessfulSyncTime

    fun getRemoteCloudBackend(): RemoteCloudDataSource = remoteCloudDataSource
}
