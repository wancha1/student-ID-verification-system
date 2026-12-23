package com.example.data

import com.example.BuildConfig

import androidx.room.withTransaction
import com.example.data.local.AppDatabase
import com.example.data.local.CardEntity
import com.example.data.local.GuardianNotificationEntity
import com.example.data.local.StaffNotificationEntity
import com.example.data.local.MealEligibilityEntity
import com.example.data.local.PendingChangeEntity
import com.example.data.local.ScanLogEntity
import com.example.data.local.StudentEntity
import com.example.data.local.StudentProfileEntity
import com.example.data.local.SyncEntityType
import com.example.data.local.SyncOperationType
import com.example.data.sync.InMemoryCloudBackend
import com.example.data.sync.RemoteCloudDataSource
import com.example.data.sync.SyncManager
import com.example.model.AccessStatus
import com.example.model.Card
import com.example.model.CardStatus
import com.example.model.DayScholarStatus
import com.example.model.FeeStatus
import com.example.model.GateVerificationDecision
import com.example.model.ScanLog
import com.example.model.GuardianNotification
import com.example.model.StaffNotification
import com.example.model.UserRole
import com.example.model.Student
import com.example.model.StudentScanResult
import com.example.model.SyncInfo
import com.example.model.SyncSummary
import com.example.crypto.CardDateUtils
import com.example.crypto.ValidityCheckResult
import com.example.crypto.TrustedIssuerRegistry
import com.example.util.CardCryptoManager
import com.example.util.QrCodeUtils
import com.example.util.QrParseResult
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

class RoomStudentRepository(
    private val database: AppDatabase,
    private val remoteCloudDataSource: RemoteCloudDataSource = InMemoryCloudBackend(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : StudentRepository {

    private val syncManager = SyncManager(database, remoteCloudDataSource, ioDispatcher)

    fun getAppDatabase(): AppDatabase = database
    fun getSyncManager(): SyncManager = syncManager


    override val studentsFlow: Flow<List<Student>> = database.studentDao().getAllActiveStudents()
        .map { entities -> entities.map { it.toDomain() } }

    override val scanLogsFlow: Flow<List<ScanLog>> = database.scanLogDao().getAllLogsFlow()
        .map { entities -> entities.map { it.toDomain() } }

    val allCardsFlow: Flow<List<Card>> = database.cardDao().getAllCardsFlow()
        .map { entities -> entities.map { it.toDomain() } }

    override val guardianNotificationsFlow: Flow<List<GuardianNotification>> =
        database.guardianNotificationDao().observeAll().map { rows -> rows.map { it.toDomain() } }

    override fun observeStaffNotifications(role: UserRole): Flow<List<StaffNotification>> =
        database.staffNotificationDao().observeForRole(role.name).map { rows -> rows.map { it.toDomain() } }

    override suspend fun saveStaffNotification(notification: StaffNotification): Result<Unit> = withContext(ioDispatcher) {
        runCatching { database.staffNotificationDao().insert(StaffNotificationEntity.fromDomain(notification)) }
    }

    override suspend fun markStaffNotificationRead(id: String, role: UserRole): Result<Unit> = withContext(ioDispatcher) {
        runCatching { database.staffNotificationDao().markRead(id, role.name) }
    }

    override suspend fun markAllStaffNotificationsRead(role: UserRole): Result<Unit> = withContext(ioDispatcher) {
        runCatching { database.staffNotificationDao().markAllRead(role.name) }
    }

    private val _exeatPasses = kotlinx.coroutines.flow.MutableStateFlow<List<com.example.model.ExeatPass>>(emptyList())
    override val exeatPassesFlow: Flow<List<com.example.model.ExeatPass>> = _exeatPasses

    override val syncInfoFlow: Flow<SyncInfo> = syncManager.syncInfo
    override val mealEligibilityFlow: Flow<List<MealEligibilityEntity>> = database.mealEligibilityDao().observeAll()

    val pendingChangesFlow: Flow<List<PendingChangeEntity>> = database.pendingChangeDao().getPendingChangesFlow()
    val pendingCountFlow: Flow<Int> = database.pendingChangeDao().getPendingCountFlow()

    internal var testFailureInterceptor: ((operation: String) -> Unit)? = null

    suspend fun initialize() = withContext(ioDispatcher) {
        syncManager.initialize()
        // Fictional fixtures are strictly for debug builds. Never create sample
        // student records or cards automatically in a release installation.
        if (BuildConfig.DEBUG) seedInitialDataIfEmpty()
    }

    override suspend fun getStudentById(id: String): Student? = withContext(ioDispatcher) {
        database.studentDao().getStudentById(id)?.toDomain()
    }

    override suspend fun getStudentByStudentNumber(studentNumber: String): Student? = withContext(ioDispatcher) {
        database.studentDao().getStudentByStudentNumber(studentNumber.trim().uppercase())?.toDomain()
    }

    override suspend fun getStudentByCardIdentifier(cardIdentifier: String): Student? = withContext(ioDispatcher) {
        val cleanCardId = cardIdentifier.trim().uppercase()
        val cardEntity = database.cardDao().getCardByIdentifier(cleanCardId)
            ?: database.cardDao().getCardById(cleanCardId)
            ?: return@withContext null

        val studentEntity = database.studentDao().getStudentById(cardEntity.studentId)
            ?: database.studentDao().getStudentByStudentNumber(cardEntity.studentNumber)
            ?: return@withContext null

        if (studentEntity.isDeleted) return@withContext null
        studentEntity.toDomain()
    }

    /**
     * Complete Hierarchical Gate Verification Decision Tree:
     * 1. QR valid format? -> NO: INVALID QR CODE
     * 2. Cryptographic signature authentic? -> NO: INVALID QR CODE
     * 3. QR recognized (Exact Card record found)? -> NO: STUDENT NOT FOUND / UNREGISTERED CARD
     * 4. Card active? -> NO: CARD INACTIVE (LOST, REPLACED, DEACTIVATED) - NO fallback to another card!
     * 5. Associated student active and not deleted? -> NO: STUDENT NOT FOUND
     * 6. Student day scholar eligible? -> NO: NOT APPROVED
     * 7. Fees cleared? -> NO: NOT APPROVED (OUTSTANDING)
     * 8. Everything valid? -> YES: ENTRY APPROVED
     */
    override suspend fun verifyStudentByQr(rawQrCode: String): StudentScanResult = withContext(ioDispatcher) {
        val lastSync = syncManager.getLastSyncTimestamp()
        val isOffline = !syncManager.syncInfo.value.isOnline

        val parseResult = QrCodeUtils.parseQrCode(rawQrCode)
        when (parseResult) {
            is QrParseResult.Invalid -> {
                StudentScanResult.InvalidQr(
                    rawScannedString = rawQrCode,
                    errorReason = "This QR code could not be read. Make sure the full student ID is visible and try again. If it keeps failing, refer the student to Administration."
                )
            }
            is QrParseResult.LegacyUnsigned -> {
                StudentScanResult.InvalidQr(
                    rawScannedString = rawQrCode,
                    errorReason = "This is an older student ID card that this scanner cannot accept. Please ask Administration to issue a new card."
                )
            }
            is QrParseResult.ValidV2Card -> {
                // 1. Enforce credential date validity
                when (val dateCheck = CardDateUtils.checkValidity(parseResult.validFrom, parseResult.validUntil)) {
                    is ValidityCheckResult.NotYetValid -> {
                        return@withContext StudentScanResult.InvalidQr(
                            rawScannedString = rawQrCode,
                            errorReason = "This student ID card is not active yet. Please ask Administration to confirm its validity."
                        )
                    }
                    is ValidityCheckResult.Expired -> {
                        return@withContext StudentScanResult.InvalidQr(
                            rawScannedString = rawQrCode,
                            errorReason = "This student ID card has expired. Please refer the student to Administration for renewal."
                        )
                    }
                    is ValidityCheckResult.MalformedDates -> {
                        return@withContext StudentScanResult.InvalidQr(
                            rawScannedString = rawQrCode,
                            errorReason = "This student ID card has invalid validity information. Please refer the student to Administration."
                        )
                    }
                    is ValidityCheckResult.Valid -> { /* Valid date range */ }
                }

                // 2. Cryptographically verify signature using trusted public key
                val isAuthentic = CardCryptoManager.verifyCardSignature(
                    kid = parseResult.kid,
                    cardId = parseResult.cardId,
                    validFrom = parseResult.validFrom,
                    validUntil = parseResult.validUntil,
                    signatureBase64Url = parseResult.signature
                )
                if (!isAuthentic) {
                    val isUntrustedIssuer = !TrustedIssuerRegistry.isTrusted(parseResult.kid)
                    val errorReason = if (isUntrustedIssuer) {
                        "This student ID was issued by a device this scanner does not recognize. Ask the administrator to refresh this scanner's security keys, then scan again. Do not proceed until the ID is verified."
                    } else {
                        "This student ID could not be verified. The code may be damaged or altered. Ask the student to present another ID or contact the administrator."
                    }
                    return@withContext StudentScanResult.InvalidQr(
                        rawScannedString = rawQrCode,
                        errorReason = errorReason
                    )
                }

                // 2. Query exact card record corresponding to the scanned cardId
                val cardEntity = database.cardDao().getCardByIdentifier(parseResult.cardId)
                    ?: database.cardDao().getCardById(parseResult.cardId)

                if (cardEntity == null) {
                    return@withContext StudentScanResult.StudentNotFound(
                        parsedIdentifier = parseResult.cardId,
                        reason = "We could not find this student ID in the school's current records. The terminal has refreshed its roster; ask Administration to check the card before proceeding.",
                        isOfflineData = isOffline,
                        lastSyncTimestamp = lastSync
                    )
                }

                val card = cardEntity.toDomain()

                // 3. Card MUST be ACTIVE. Absolutely NO fallback to another active card!
                if (card.status != CardStatus.ACTIVE) {
                    val studentEntity = database.studentDao().getStudentById(card.studentId)
                        ?: database.studentDao().getStudentByStudentNumber(card.studentNumber)
                    val student = studentEntity?.toDomain() ?: Student(
                        id = card.studentId,
                        studentNumber = card.studentNumber,
                        firstName = "Student",
                        lastName = "Cardholder",
                        gradeClass = "Unknown"
                    )

                    val dateFormat = SimpleDateFormat("dd MMM yyyy", Locale.US)
                    val dateStr = dateFormat.format(Date(card.deactivationDate ?: card.updatedAt))
                    val reason = when (card.status) {
                        CardStatus.LOST -> "Card ${card.cardIdentifier} was reported LOST on $dateStr. Access Denied."
                        CardStatus.REPLACED -> "Card ${card.cardIdentifier} was REPLACED on $dateStr. Access Denied. Please present newly issued active card."
                        CardStatus.DEACTIVATED -> "Card ${card.cardIdentifier} has been DEACTIVATED (${card.reason ?: "Administrative lock"}). Access Denied."
                        CardStatus.ACTIVE -> "Card status unverified."
                    }
                    return@withContext StudentScanResult.CardInactive(
                        student = student,
                        card = card,
                        cardStatus = card.status,
                        reason = reason,
                        isOfflineData = isOffline,
                        lastSyncTimestamp = lastSync
                    )
                }

                // 4. Retrieve associated student and ensure active/not deleted
                val studentEntity = database.studentDao().getStudentById(card.studentId)
                    ?: database.studentDao().getStudentByStudentNumber(card.studentNumber)

                if (studentEntity == null || studentEntity.isDeleted) {
                    return@withContext StudentScanResult.StudentNotFound(
                        parsedIdentifier = parseResult.cardId,
                        reason = "Associated student record (${card.studentNumber}) was not found or has been deactivated/deleted.",
                        isOfflineData = isOffline,
                        lastSyncTimestamp = lastSync
                    )
                }

                val student = studentEntity.toDomain()

                // Gate policy is not approved/configured. This verifier confirms identity only;
                // fee and boarding attributes must never authorize or deny gate movement.
                val reason = if (student.registrationStatus != "APPROVED") {
                    "Student identity and active card verified. Registration status is ${student.registrationStatus}; refer to Administration. No gate movement authorization was issued."
                } else {
                    "Student identity and active card verified. Gate policy is pending school approval. No movement authorization was issued."
                }
                StudentScanResult.Success(
                    student = student,
                    card = card,
                    isApproved = false,
                    reason = reason,
                    isOfflineData = isOffline,
                    lastSyncTimestamp = lastSync,
                    isPolicyPending = true
                )
            }
        }
    }

    private suspend fun evaluateStudentAndCardAccess(
        student: Student,
        isOffline: Boolean,
        lastSync: Long,
        scannedCardIdentifier: String? = null
    ): StudentScanResult {
        // Retrieve cards for this student
        val cards = database.cardDao().getCardsForStudent(student.id).map { it.toDomain() }

        // If a specific card was scanned, check its exact status first
        if (scannedCardIdentifier != null) {
            val specificCard = database.cardDao().getCardByIdentifier(scannedCardIdentifier)?.toDomain()
                ?: cards.firstOrNull { it.cardIdentifier.equals(scannedCardIdentifier, ignoreCase = true) }

            if (specificCard != null && specificCard.status != CardStatus.ACTIVE) {
                val dateFormat = SimpleDateFormat("dd MMM yyyy", Locale.US)
                val dateStr = dateFormat.format(Date(specificCard.deactivationDate ?: specificCard.updatedAt))
                val reason = when (specificCard.status) {
                    CardStatus.LOST -> "Card ${specificCard.cardIdentifier} was reported LOST on $dateStr. Access Denied."
                    CardStatus.REPLACED -> "Card ${specificCard.cardIdentifier} was REPLACED on $dateStr. Please present the newly issued active card."
                    CardStatus.DEACTIVATED -> "Card ${specificCard.cardIdentifier} has been DEACTIVATED (${specificCard.reason ?: "Administrative lock"})."
                    CardStatus.ACTIVE -> "Card status unverified."
                }

                return StudentScanResult.CardInactive(
                    student = student,
                    card = specificCard,
                    cardStatus = specificCard.status,
                    reason = reason,
                    isOfflineData = isOffline,
                    lastSyncTimestamp = lastSync
                )
            }
        }

        val activeCard = if (scannedCardIdentifier != null) {
            val specificCard = database.cardDao().getCardByIdentifier(scannedCardIdentifier)?.toDomain()
            if (specificCard?.status == CardStatus.ACTIVE) specificCard else cards.firstOrNull { it.status == CardStatus.ACTIVE }
        } else {
            cards.firstOrNull { it.status == CardStatus.ACTIVE }
        }

        // If no active card, check inactive card status
        if (activeCard == null) {
            val latestCard = cards.maxByOrNull { it.issueDate }
            val dateFormat = SimpleDateFormat("dd MMM yyyy", Locale.US)

            return if (latestCard != null) {
                val dateStr = dateFormat.format(Date(latestCard.deactivationDate ?: latestCard.updatedAt))
                val reason = when (latestCard.status) {
                    CardStatus.LOST -> "Card ${latestCard.cardIdentifier} was reported LOST on $dateStr. Access Denied."
                    CardStatus.REPLACED -> "Card ${latestCard.cardIdentifier} was REPLACED on $dateStr. Please present the newly issued active card."
                    CardStatus.DEACTIVATED -> "Card ${latestCard.cardIdentifier} has been DEACTIVATED (${latestCard.reason ?: "Administrative lock"})."
                    CardStatus.ACTIVE -> "Card status unverified."
                }

                StudentScanResult.CardInactive(
                    student = student,
                    card = latestCard,
                    cardStatus = latestCard.status,
                    reason = reason,
                    isOfflineData = isOffline,
                    lastSyncTimestamp = lastSync
                )
            } else {
                // No card record found for this registered student
                val dummyCard = Card(
                    cardIdentifier = "NO-CARD",
                    studentId = student.id,
                    studentNumber = student.studentNumber,
                    status = CardStatus.DEACTIVATED,
                    reason = "No physical card ever issued"
                )
                StudentScanResult.CardInactive(
                    student = student,
                    card = dummyCard,
                    cardStatus = CardStatus.DEACTIVATED,
                    reason = "No active physical ID card is registered for student ${student.studentNumber}. Direct to Administration.",
                    isOfflineData = isOffline,
                    lastSyncTimestamp = lastSync
                )
            }
        }

        // The card and student identity are valid. Gate policy remains pending regardless
        // of fee or boarding attributes; no movement authorization is issued.
        val reason = if (student.registrationStatus != "APPROVED") {
            "Student identity found; registration status is ${student.registrationStatus}. No gate movement authorization was issued."
        } else {
            "Student identity and active card found. Gate policy is pending school approval. No movement authorization was issued."
        }
        return StudentScanResult.Success(
            student = student,
            card = activeCard,
            isApproved = false,
            reason = reason,
            isOfflineData = isOffline,
            lastSyncTimestamp = lastSync,
            isPolicyPending = true
        )
    }

    override suspend fun refreshMealEligibility(): Result<List<MealEligibilityEntity>> {
        val result = remoteCloudDataSource.fetchMealEligibility()
        result.onSuccess { rows ->
            database.withTransaction {
                database.mealEligibilityDao().clearAll()
                if (rows.isNotEmpty()) database.mealEligibilityDao().upsertAll(rows)
            }
        }
        return result
    }

    override suspend fun setMealEligibility(
        studentIds: List<String>,
        mealType: String,
        eligible: Boolean,
        effectiveFrom: String,
        effectiveUntil: String?
    ): Result<Unit> {
        val result = remoteCloudDataSource.setMealEligibility(
            studentIds, mealType, eligible, effectiveFrom, effectiveUntil
        )
        if (result.isSuccess) refreshMealEligibility()
        return result
    }

    override suspend fun updateFeeStatus(
        studentId: String,
        newStatus: FeeStatus,
        outstandingAmount: Double
    ): Result<Unit> = withContext(ioDispatcher) {
        val now = System.currentTimeMillis()
        try {
            val student = database.studentDao().getStudentById(studentId)?.toDomain()
            val newAccessStatus = if (student != null) {
                AccessStatus.evaluate(student.isDayScholar, newStatus)
            } else {
                if (newStatus == FeeStatus.CLEARED) AccessStatus.APPROVED else AccessStatus.RESTRICTED_FEES
            }

            database.withTransaction {
                database.studentDao().updateFeeStatus(
                    studentId = studentId,
                    newStatus = newStatus.name,
                    outstandingAmount = outstandingAmount,
                    updatedAt = now
                )
                database.studentDao().updateAccessStatus(
                    studentId = studentId,
                    newStatus = newAccessStatus.name,
                    updatedAt = now
                )
                database.studentProfileDao().updateAccessStatus(
                    studentId = studentId,
                    newStatus = newAccessStatus.name,
                    updatedAt = now
                )

                testFailureInterceptor?.invoke("updateFeeStatus_afterLocalWrites")

                // Durable offline tracking: Record fee status mutation in pending queue
                database.pendingChangeDao().enqueueChange(
                    PendingChangeEntity(
                        changeId = UUID.randomUUID().toString(),
                        entityType = SyncEntityType.FEE_STATUS,
                        recordId = studentId,
                        operationType = SyncOperationType.STATUS_CHANGE,
                        payloadJson = "{\"feesStatus\":\"${newStatus.name}\",\"outstandingAmount\":$outstandingAmount}",
                        createdAt = now
                    )
                )
            }

            syncManager.notifyLocalLogAdded()

            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun syncFeeStatusToCloud(
        studentId: String,
        newStatus: FeeStatus,
        outstandingAmount: Double
    ): Result<Unit> = withContext(ioDispatcher) {
        if (!syncManager.syncInfo.value.isOnline) {
            return@withContext Result.failure(IllegalStateException("Device is offline"))
        }
        val now = System.currentTimeMillis()
        val remoteResult = remoteCloudDataSource.updateRemoteFeeStatus(
            studentId = studentId,
            newStatus = newStatus,
            outstandingAmount = outstandingAmount,
            updatedAt = now
        )
        if (remoteResult.isSuccess) {
            val pendingFees = database.pendingChangeDao().getPendingFeeChanges()
                .filter { it.recordId == studentId }
            pendingFees.forEach { change ->
                database.pendingChangeDao().markSynced(change.changeId, now)
            }
        }
        remoteResult
    }

    override suspend fun addStudent(student: Student): Result<Unit> = withContext(ioDispatcher) {
        val now = System.currentTimeMillis()
        val studentWithTimestamp = student.copy(updatedAt = now)
        val entity = StudentEntity.fromDomain(studentWithTimestamp)

        // Student registration and credential issuance are separate operations.
        // Saving a student must never silently create or activate an access card.
        try {
            database.withTransaction {
                database.studentDao().insertOrUpdateStudent(entity)
                database.studentProfileDao().insertOrUpdateProfile(StudentProfileEntity.fromStudent(studentWithTimestamp))
                testFailureInterceptor?.invoke("addStudent_afterLocalWrites")

                // Durable offline tracking: Record only the student registration.
                // A CARD outbox item is created only by the explicit Issue Card action.
                database.pendingChangeDao().enqueueChange(
                    PendingChangeEntity(
                        changeId = UUID.randomUUID().toString(),
                        entityType = SyncEntityType.STUDENT,
                        recordId = student.id,
                        operationType = SyncOperationType.CREATE,
                        createdAt = now
                    )
                )
            }

            syncManager.notifyLocalLogAdded()
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun addStudents(students: List<Student>): Result<Unit> = withContext(ioDispatcher) {
        if (students.isEmpty()) return@withContext Result.failure(IllegalArgumentException("No student records were supplied."))
        val now = System.currentTimeMillis()
        val timestamped = students.map { it.copy(updatedAt = now) }
        val entities = timestamped.map { StudentEntity.fromDomain(it) }
        val changes = timestamped.map { student ->
            PendingChangeEntity(
                changeId = UUID.randomUUID().toString(),
                entityType = SyncEntityType.STUDENT,
                recordId = student.id,
                operationType = SyncOperationType.CREATE,
                createdAt = now
            )
        }
        try {
            database.withTransaction {
                // ABORT semantics protect existing admission numbers; any collision rolls back the entire batch.
                entities.forEach { database.studentDao().insertStudent(it) }
                database.studentProfileDao().insertOrUpdateProfiles(timestamped.map { StudentProfileEntity.fromStudent(it) })
                database.pendingChangeDao().enqueueChanges(changes)
                testFailureInterceptor?.invoke("addStudents_afterLocalWrites")
            }
            // The caller performs one cloud sync for the complete batch.
            Result.success(Unit)
        } catch (error: Exception) {
            Result.failure(error)
        }
    }

    override suspend fun updateStudent(student: Student): Result<Unit> = withContext(ioDispatcher) {
        val now = System.currentTimeMillis()
        val studentWithTimestamp = student.copy(updatedAt = now)
        val entity = StudentEntity.fromDomain(studentWithTimestamp)

        try {
            database.withTransaction {
                database.studentDao().insertOrUpdateStudent(entity)
                database.studentProfileDao().insertOrUpdateProfile(StudentProfileEntity.fromStudent(studentWithTimestamp))

                testFailureInterceptor?.invoke("updateStudent_afterLocalWrites")

                // Durable offline tracking: Record student update
                database.pendingChangeDao().enqueueChange(
                    PendingChangeEntity(
                        changeId = UUID.randomUUID().toString(),
                        entityType = SyncEntityType.STUDENT,
                        recordId = student.id,
                        operationType = SyncOperationType.UPDATE,
                        createdAt = now
                    )
                )
            }

            syncManager.notifyLocalLogAdded()
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun decideStudentRegistration(
        studentId: String,
        decision: String,
        reason: String?
    ): Result<Unit> = withContext(ioDispatcher) {
        val normalizedDecision = decision.trim().uppercase()
        if (normalizedDecision !in setOf("APPROVE", "REJECT")) {
            return@withContext Result.failure(IllegalArgumentException("Choose APPROVE or REJECT."))
        }
        if (normalizedDecision == "REJECT" && reason.orEmpty().trim().length < 10) {
            return@withContext Result.failure(IllegalArgumentException("A rejection reason of at least 10 characters is required."))
        }
        val current = database.studentDao().getStudentById(studentId)
            ?: return@withContext Result.failure(NoSuchElementException("Student registration not found on this device."))
        if (current.registrationStatus != "PENDING") {
            return@withContext Result.failure(IllegalStateException("Only pending registrations can be decided."))
        }

        // The server RPC is authoritative. Never queue a local status change while offline.
        val remote = remoteCloudDataSource.decideStudentRegistration(studentId, normalizedDecision, reason?.trim())
        if (remote.isFailure) return@withContext Result.failure(
            remote.exceptionOrNull() ?: IllegalStateException("The server did not confirm the decision.")
        )
        val confirmedStatus = remote.getOrThrow()
        if (confirmedStatus !in setOf("APPROVED", "REJECTED")) {
            return@withContext Result.failure(IllegalStateException("The server returned an unknown registration status."))
        }
        database.studentDao().updateRegistrationStatus(studentId, confirmedStatus, System.currentTimeMillis())
        Result.success(Unit)
    }

    override suspend fun deleteStudent(studentId: String): Result<Unit> = withContext(ioDispatcher) {
        val now = System.currentTimeMillis()
        try {
            database.withTransaction {
                database.studentDao().softDeleteStudent(studentId, now)
                database.studentProfileDao().deleteProfileById(studentId)

                testFailureInterceptor?.invoke("deleteStudent_afterLocalWrites")

                // Durable offline tracking: Record soft deletion
                database.pendingChangeDao().enqueueChange(
                    PendingChangeEntity(
                        changeId = UUID.randomUUID().toString(),
                        entityType = SyncEntityType.STUDENT,
                        recordId = studentId,
                        operationType = SyncOperationType.DELETE,
                        createdAt = now
                    )
                )
            }

            syncManager.notifyLocalLogAdded()
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // Card Lifecycle Management
    override fun getCardsForStudentFlow(studentId: String): Flow<List<Card>> {
        return database.cardDao().getCardsForStudentFlow(studentId)
            .map { list -> list.map { it.toDomain() } }
    }

    override suspend fun getCardsForStudent(studentId: String): List<Card> = withContext(ioDispatcher) {
        database.cardDao().getCardsForStudent(studentId).map { it.toDomain() }
    }

    override suspend fun getActiveCardForStudent(studentId: String): Card? = withContext(ioDispatcher) {
        database.cardDao().getActiveCardForStudent(studentId)?.toDomain()
    }

    override suspend fun issueCard(
        studentId: String,
        customIdentifier: String?,
        reason: String
    ): Result<Card> = withContext(ioDispatcher) {
        val student = database.studentDao().getStudentById(studentId)
            ?: return@withContext Result.failure(NoSuchElementException("Student $studentId not found"))

        if (student.registrationStatus != "APPROVED") {
            return@withContext Result.failure(
                SecurityException("Student registration must be approved before an active ID card can be issued.")
            )
        }

        val now = System.currentTimeMillis()
        if (!customIdentifier.isNullOrBlank()) {
            return@withContext Result.failure(
                IllegalArgumentException("Custom card identifiers are disabled. Card IDs must be generated randomly.")
            )
        }
        val cardIdentifier = CardCryptoManager.generateSecureRandomCardId()
        val signedPayload = try {
            CardCryptoManager.signCardPayload(cardIdentifier, academicYear = student.academicYear)
        } catch (e: Exception) {
            return@withContext Result.failure(e)
        }

        val newCard = Card(
            id = UUID.randomUUID().toString(),
            cardIdentifier = cardIdentifier,
            studentId = student.id,
            studentNumber = student.studentNumber,
            qrPayload = signedPayload,
            status = CardStatus.ACTIVE,
            issueDate = now,
            activationDate = now,
            reason = reason,
            updatedAt = now
        )

        try {
            database.withTransaction {
                // Replacements are two-sided: publish revocation of every old ACTIVE
                // card as well as creation of the new credential. Without the old-card
                // outbox entries, another terminal could keep accepting a stale badge.
                val previousActiveCardIds = database.cardDao().getCardsForStudent(student.id)
                    .filter { it.status == CardStatus.ACTIVE.name && !it.isDeleted }
                    .map { it.id }

                database.cardDao().markActiveCardsReplaced(
                    studentId = student.id,
                    newCardId = newCard.id,
                    deactivationDate = now,
                    reason = "Replaced by new card $cardIdentifier",
                    updatedAt = now
                )

                previousActiveCardIds.forEach { previousCardId ->
                    val replacedCard = database.cardDao().getCardById(previousCardId)
                        ?: throw IllegalStateException("Replaced card $previousCardId disappeared during issuance.")
                    database.pendingChangeDao().enqueueChange(
                        PendingChangeEntity(
                            changeId = UUID.randomUUID().toString(),
                            entityType = SyncEntityType.CARD,
                            recordId = replacedCard.id,
                            operationType = SyncOperationType.STATUS_CHANGE,
                            createdAt = now
                        )
                    )
                }

                database.cardDao().insertOrUpdateCard(CardEntity.fromDomain(newCard))
                testFailureInterceptor?.invoke("issueCard_afterLocalWrites")

                database.pendingChangeDao().enqueueChange(
                    PendingChangeEntity(
                        changeId = UUID.randomUUID().toString(),
                        entityType = SyncEntityType.CARD,
                        recordId = newCard.id,
                        operationType = SyncOperationType.CREATE,
                        createdAt = now
                    )
                )
            }

            syncManager.notifyLocalLogAdded()
            Result.success(newCard)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun reportCardLost(
        studentId: String,
        cardId: String,
        reason: String
    ): Result<Card> = withContext(ioDispatcher) {
        val now = System.currentTimeMillis()
        val cardEntity = database.cardDao().getCardById(cardId)
            ?: return@withContext Result.failure(NoSuchElementException("Card $cardId not found"))

        if (cardEntity.studentId != studentId) {
            return@withContext Result.failure(
                SecurityException("The selected card does not belong to this student.")
            )
        }
        if (cardEntity.status != CardStatus.ACTIVE.name) {
            return@withContext Result.failure(IllegalStateException("Only an active card can be reported lost."))
        }

        try {
            val updated = database.withTransaction {
                val current = database.cardDao().getCardById(cardId)
                    ?: throw NoSuchElementException("Card $cardId not found")
                if (current.studentId != studentId) {
                    throw SecurityException("The selected card does not belong to this student.")
                }
                if (current.status != CardStatus.ACTIVE.name) {
                    throw IllegalStateException("Only an active card can be reported lost.")
                }
                val changed = current.copy(
                    status = CardStatus.LOST.name,
                    deactivationDate = now,
                    reason = reason,
                    updatedAt = now
                )
                database.cardDao().insertOrUpdateCard(changed)
                testFailureInterceptor?.invoke("reportCardLost_afterLocalWrites")
                database.pendingChangeDao().enqueueChange(
                    PendingChangeEntity(
                        changeId = UUID.randomUUID().toString(),
                        entityType = SyncEntityType.CARD,
                        recordId = cardId,
                        operationType = SyncOperationType.STATUS_CHANGE,
                        payloadJson = "{\"status\":\"LOST\",\"reason\":\"$reason\"}",
                        createdAt = now
                    )
                )
                changed
            }
            syncManager.notifyLocalLogAdded()
            Result.success(updated.toDomain())
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun issueReplacementCard(
        studentId: String,
        oldCardId: String,
        reason: String
    ): Result<Card> = withContext(ioDispatcher) {
        val student = database.studentDao().getStudentById(studentId)
            ?: return@withContext Result.failure(NoSuchElementException("Student $studentId not found"))
        val oldCard = database.cardDao().getCardById(oldCardId)
            ?: return@withContext Result.failure(NoSuchElementException("Card $oldCardId not found"))

        if (oldCard.studentId != studentId) {
            return@withContext Result.failure(
                SecurityException("The selected card does not belong to this student.")
            )
        }
        if (oldCard.status !in setOf(CardStatus.ACTIVE.name, CardStatus.LOST.name)) {
            return@withContext Result.failure(
                IllegalStateException("Only an active or lost card can be replaced.")
            )
        }
        if (student.registrationStatus != "APPROVED") {
            return@withContext Result.failure(
                SecurityException("Student registration must be approved before an active ID card can be issued.")
            )
        }

        val now = System.currentTimeMillis()
        val newCardIdentifier = CardCryptoManager.generateSecureRandomCardId()
        val signedPayload = try {
            CardCryptoManager.signCardPayload(newCardIdentifier, academicYear = student.academicYear)
        } catch (e: Exception) {
            return@withContext Result.failure(e)
        }

        val newCard = Card(
            id = UUID.randomUUID().toString(),
            cardIdentifier = newCardIdentifier,
            studentId = student.id,
            studentNumber = student.studentNumber,
            qrPayload = signedPayload,
            status = CardStatus.ACTIVE,
            issueDate = now,
            activationDate = now,
            reason = "Replacement card issued (replacing $oldCardId: $reason)",
            notes = "Issued on ${SimpleDateFormat("dd MMM yyyy", Locale.US).format(Date(now))}",
            updatedAt = now
        )

        try {
            database.withTransaction {
                val currentOldCard = database.cardDao().getCardById(oldCardId)
                    ?: throw NoSuchElementException("Card $oldCardId not found")
                if (currentOldCard.studentId != studentId) {
                    throw SecurityException("The selected card does not belong to this student.")
                }
                if (currentOldCard.status !in setOf(CardStatus.ACTIVE.name, CardStatus.LOST.name)) {
                    throw IllegalStateException("Only an active or lost card can be replaced.")
                }
                // Update old card status to REPLACED or LOST
                database.cardDao().updateCardStatus(
                    cardId = oldCardId,
                    newStatus = CardStatus.REPLACED.name,
                    deactivationDate = now,
                    replacedByCardId = newCard.id,
                    reason = reason,
                    updatedAt = now
                )

                database.cardDao().insertOrUpdateCard(CardEntity.fromDomain(newCard))

                testFailureInterceptor?.invoke("issueReplacementCard_afterLocalWrites")

                // Durable offline tracking: Record replacement card and previous card status change
                database.pendingChangeDao().enqueueChange(
                    PendingChangeEntity(
                        changeId = UUID.randomUUID().toString(),
                        entityType = SyncEntityType.CARD,
                        recordId = oldCardId,
                        operationType = SyncOperationType.STATUS_CHANGE,
                        payloadJson = "{\"status\":\"REPLACED\",\"replacedBy\":\"${newCard.id}\"}",
                        createdAt = now
                    )
                )
                database.pendingChangeDao().enqueueChange(
                    PendingChangeEntity(
                        changeId = UUID.randomUUID().toString(),
                        entityType = SyncEntityType.CARD,
                        recordId = newCard.id,
                        operationType = SyncOperationType.CREATE,
                        createdAt = now
                    )
                )
            }

            syncManager.notifyLocalLogAdded()
            Result.success(newCard)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun reissueCardToSecureV2(studentId: String): Result<Card> = withContext(ioDispatcher) {
        val student = database.studentDao().getStudentById(studentId)
            ?: return@withContext Result.failure(NoSuchElementException("Student $studentId not found"))

        if (student.registrationStatus != "APPROVED") {
            return@withContext Result.failure(
                SecurityException("Student registration must be approved before an active ID card can be issued.")
            )
        }

        val now = System.currentTimeMillis()
        val newCardIdentifier = CardCryptoManager.generateSecureRandomCardId()
        val signedPayload = try {
            CardCryptoManager.signCardPayload(newCardIdentifier, academicYear = student.academicYear)
        } catch (e: Exception) {
            return@withContext Result.failure(e)
        }

        val newCard = Card(
            id = UUID.randomUUID().toString(),
            cardIdentifier = newCardIdentifier,
            studentId = student.id,
            studentNumber = student.studentNumber,
            qrPayload = signedPayload,
            status = CardStatus.ACTIVE,
            issueDate = now,
            activationDate = now,
            reason = "Reissued to cryptographically authentic V2 card",
            notes = "Issued with ECDSA P-256 digital signature",
            updatedAt = now
        )

        try {
            database.withTransaction {
                val previousActiveCardIds = database.cardDao().getCardsForStudent(student.id)
                    .filter { it.status == CardStatus.ACTIVE.name && !it.isDeleted }
                    .map { it.id }

                database.cardDao().markActiveCardsReplaced(
                    studentId = student.id,
                    newCardId = newCard.id,
                    deactivationDate = now,
                    reason = "Upgraded to secure V2 card $newCardIdentifier",
                    updatedAt = now
                )

                previousActiveCardIds.forEach { previousCardId ->
                    val replacedCard = database.cardDao().getCardById(previousCardId)
                        ?: throw IllegalStateException("Replaced card $previousCardId disappeared during reissue.")
                    database.pendingChangeDao().enqueueChange(
                        PendingChangeEntity(
                            changeId = UUID.randomUUID().toString(),
                            entityType = SyncEntityType.CARD,
                            recordId = replacedCard.id,
                            operationType = SyncOperationType.STATUS_CHANGE,
                            createdAt = now
                        )
                    )
                }

                database.cardDao().insertOrUpdateCard(CardEntity.fromDomain(newCard))
                database.pendingChangeDao().enqueueChange(
                    PendingChangeEntity(
                        changeId = UUID.randomUUID().toString(),
                        entityType = SyncEntityType.CARD,
                        recordId = newCard.id,
                        operationType = SyncOperationType.CREATE,
                        createdAt = now
                    )
                )
            }

            syncManager.notifyLocalLogAdded()
            Result.success(newCard)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun deactivateCard(
        studentId: String,
        cardId: String,
        reason: String
    ): Result<Unit> = withContext(ioDispatcher) {
        val now = System.currentTimeMillis()
        val cardEntity = database.cardDao().getCardById(cardId)
            ?: return@withContext Result.failure(NoSuchElementException("Card $cardId not found"))

        if (cardEntity.studentId != studentId) {
            return@withContext Result.failure(
                SecurityException("The selected card does not belong to this student.")
            )
        }
        if (cardEntity.status != CardStatus.ACTIVE.name) {
            return@withContext Result.failure(IllegalStateException("Only an active card can be deactivated."))
        }

        try {
            database.withTransaction {
                val current = database.cardDao().getCardById(cardId)
                    ?: throw NoSuchElementException("Card $cardId not found")
                if (current.studentId != studentId) {
                    throw SecurityException("The selected card does not belong to this student.")
                }
                if (current.status != CardStatus.ACTIVE.name) {
                    throw IllegalStateException("Only an active card can be deactivated.")
                }
                database.cardDao().insertOrUpdateCard(
                    current.copy(
                        status = CardStatus.DEACTIVATED.name,
                        deactivationDate = now,
                        reason = reason,
                        updatedAt = now
                    )
                )
                testFailureInterceptor?.invoke("deactivateCard_afterLocalWrites")
                database.pendingChangeDao().enqueueChange(
                    PendingChangeEntity(
                        changeId = UUID.randomUUID().toString(),
                        entityType = SyncEntityType.CARD,
                        recordId = cardId,
                        operationType = SyncOperationType.STATUS_CHANGE,
                        payloadJson = "{\"status\":\"DEACTIVATED\",\"reason\":\"$reason\"}",
                        createdAt = now
                    )
                )
            }
            syncManager.notifyLocalLogAdded()
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun logVerificationScan(log: ScanLog) = withContext(ioDispatcher) {
        val entity = ScanLogEntity.fromDomain(log)
        database.scanLogDao().insertLog(entity)
        syncManager.notifyLocalLogAdded()
    }

    override suspend fun clearScanLogs() = withContext(ioDispatcher) {
        database.scanLogDao().clearAllLogs()
    }

    override suspend fun syncWithCloud(): Result<SyncSummary> = withContext(ioDispatcher) {
        syncManager.syncNow()
    }

    override fun setNetworkOnline(isOnline: Boolean) {
        syncManager.setNetworkConnectivity(isOnline)
    }

    override suspend fun issueExeatPass(pass: com.example.model.ExeatPass): Result<Unit> = withContext(ioDispatcher) {
        _exeatPasses.value = listOf(pass) + _exeatPasses.value
        val notif = com.example.model.GuardianNotification(
            studentId = pass.studentId,
            studentNumber = pass.studentNumber,
            studentName = pass.studentName,
            guardianName = "Guardian of ${pass.studentName}",
            guardianPhone = pass.guardianContact,
            type = com.example.model.NotificationType.EXEAT_PASS_ISSUED,
            message = "🎫 OFFICIAL EXEAT PASS: ${pass.passNumber} issued for ${pass.studentName} (${pass.reason.name.replace("_", " ")}). Destination: ${pass.destination}.",
            timestamp = System.currentTimeMillis(),
            isDelivered = false
        )
        database.guardianNotificationDao().insert(GuardianNotificationEntity.fromDomain(notif))
        Result.success(Unit)
    }

    override suspend fun markExeatPassUsed(passId: String): Result<Unit> = withContext(ioDispatcher) {
        _exeatPasses.value = _exeatPasses.value.map {
            if (it.id == passId) it.copy(status = com.example.model.ExeatStatus.USED) else it
        }
        Result.success(Unit)
    }

    override suspend fun sendGuardianNotification(notification: com.example.model.GuardianNotification): Result<Unit> = withContext(ioDispatcher) {
        database.guardianNotificationDao().insert(GuardianNotificationEntity.fromDomain(notification))
        Result.success(Unit)
    }

    override suspend fun resetToSampleData() = withContext(ioDispatcher) {
        // This operation deletes local records, so it must never be reachable
        // as a destructive reset in a production/release build.
        check(BuildConfig.DEBUG) {
            "Resetting to sample data is only available in debug builds."
        }
        clearAllData()
        seedInitialDataIfEmpty()
    }

    suspend fun clearAllData() = withContext(ioDispatcher) {
        database.studentDao().clearAllStudents()
        database.studentProfileDao().clearAllProfiles()
        database.cardDao().clearAllCards()
        database.scanLogDao().clearAllLogs()
        database.guardianNotificationDao().clearAll()
        _exeatPasses.value = emptyList()

        if (remoteCloudDataSource is InMemoryCloudBackend) {
            remoteCloudDataSource.resetRemoteState()
        }
        syncManager.initialize()
    }

    override fun getLastSyncTimestamp(): Long = syncManager.getLastSyncTimestamp()


    override suspend fun allocateNextStudentNumber(year: Int): String = withContext(ioDispatcher) {
        val prefix = "LTC-$year-"
        val lastNumber = database.studentDao().getLastStudentNumber("$prefix%")
        val nextSeq = if (lastNumber != null && lastNumber.startsWith(prefix)) {
            val suffix = lastNumber.removePrefix(prefix).takeWhile { it.isDigit() }
            (suffix.toIntOrNull() ?: 0) + 1
        } else {
            val count = database.studentDao().getActiveCount()
            count + 1
        }
        String.format(Locale.US, "LTC-%d-%04d", year, nextSeq)
    }

    private suspend fun seedInitialDataIfEmpty() {
        if (database.studentDao().getActiveCount() > 0) return
        val now = System.currentTimeMillis()
        val initialStudents = listOf(
            Student(
                id = "stu-ltc-001",
                studentNumber = "LTC-2026-0001",
                firstName = "Emmanuel",
                lastName = "Okello",
                gradeClass = "Senior 3-A",
                isDayScholar = true,
                dayScholarType = DayScholarStatus.DAY_SCHOLAR_BUS,
                transportRoute = "Bus #1 - Lira Main Line",
                feesStatus = FeeStatus.CLEARED,
                outstandingAmount = 0.0,
                gender = "Male",
                avatarColorSeed = 0xFF1E3A8A,
                guardianName = "Okello Patrick",
                guardianPhone = "+256 772 123456",
                emergencyContact = "+256 772 123456",
                homeroomTeacher = "Mr. Obua Denis",
                academicYear = "2026",
                notes = "Student council representative. All term supplies verified.",
                qrToken = "LTC0001TOK",
                updatedAt = now
            ),
            Student(
                id = "stu-ltc-002",
                studentNumber = "LTC-2026-0002",
                firstName = "Sarah",
                lastName = "Akello",
                gradeClass = "Senior 4-B",
                isDayScholar = true,
                dayScholarType = DayScholarStatus.DAY_SCHOLAR_WALK,
                transportRoute = "Bicycle / Walking - Junior Quarters",
                feesStatus = FeeStatus.CLEARED,
                outstandingAmount = 0.0,
                gender = "Female",
                avatarColorSeed = 0xFF0D9488,
                guardianName = "Akello Mary",
                guardianPhone = "+256 782 234567",
                emergencyContact = "+256 782 234567",
                homeroomTeacher = "Ms. Aceng Betty",
                academicYear = "2026",
                notes = "Science club president. Cleared for laboratory access.",
                qrToken = "LTC0002TOK",
                updatedAt = now
            ),
            Student(
                id = "stu-ltc-003",
                studentNumber = "LTC-2026-0003",
                firstName = "Moses",
                lastName = "Opio",
                gradeClass = "Senior 2-C",
                isDayScholar = false,
                dayScholarType = DayScholarStatus.BOARDER,
                transportRoute = "Boarder - Oyam House",
                feesStatus = FeeStatus.OUTSTANDING,
                outstandingAmount = 380000.0,
                gender = "Male",
                avatarColorSeed = 0xFFD97706,
                guardianName = "Opio David",
                guardianPhone = "+256 701 345678",
                emergencyContact = "+256 701 345678",
                homeroomTeacher = "Mr. Ogwal Francis",
                academicYear = "2026",
                notes = "Bursar hold for Term 1 balance. Supervisor override permitted if guardian confirms deposit.",
                qrToken = "LTC0003TOK",
                updatedAt = now
            ),
            Student(
                id = "stu-ltc-004",
                studentNumber = "LTC-2026-0004",
                firstName = "Harriet",
                lastName = "Adongo",
                gradeClass = "Senior 1-A",
                isDayScholar = true,
                dayScholarType = DayScholarStatus.DAY_SCHOLAR_PRIVATE,
                transportRoute = "Private Drop-off - Lira Town Centre",
                feesStatus = FeeStatus.CLEARED,
                outstandingAmount = 0.0,
                gender = "Female",
                avatarColorSeed = 0xFF7C3AED,
                guardianName = "Adongo Grace",
                guardianPhone = "+256 752 456789",
                emergencyContact = "+256 752 456789",
                homeroomTeacher = "Mrs. Atim Stella",
                academicYear = "2026",
                notes = "Prefect for library affairs. Authorized for late gate exit with exeat slip.",
                qrToken = "LTC0004TOK",
                updatedAt = now
            )
        )

        database.withTransaction {
            for (stu in initialStudents) {
                val entity = StudentEntity.fromDomain(stu)
                val profile = StudentProfileEntity.fromStudent(stu)
                val cardIdentifier = CardCryptoManager.generateSecureRandomCardId()
                val signedPayload = if (CardCryptoManager.hasIssuerPrivateKey()) {
                    runCatching {
                        CardCryptoManager.signCardPayload(cardIdentifier, academicYear = stu.academicYear)
                    }.getOrNull()?.takeIf { it.startsWith("LTC:V2:") }
                } else {
                    null
                }
                val card = signedPayload?.let {
                    Card(
                        id = UUID.randomUUID().toString(),
                        cardIdentifier = cardIdentifier,
                        studentId = stu.id,
                        studentNumber = stu.studentNumber,
                        qrPayload = it,
                        status = CardStatus.ACTIVE,
                        issueDate = now,
                        activationDate = now,
                        reason = "Initial enrollment card issuance",
                        updatedAt = now
                    )
                }
                database.studentDao().insertOrUpdateStudent(entity)
                database.studentProfileDao().insertOrUpdateProfile(profile)
                card?.let { database.cardDao().insertOrUpdateCard(CardEntity.fromDomain(it)) }
            }
        }
    }

    companion object {
        @Volatile
        private var instance: RoomStudentRepository? = null

        fun getInstance(context: android.content.Context): RoomStudentRepository {
            return instance ?: synchronized(this) {
                instance ?: run {
                    val db = AppDatabase.getInstance(context.applicationContext)
                    val prodBackend = com.example.data.sync.SupabaseCloudBackend(context.applicationContext)
                    RoomStudentRepository(db, remoteCloudDataSource = prodBackend).also { repo ->
                        instance = repo
                        kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
                            repo.initialize()
                        }
                    }
                }
            }
        }
    }
}

