package com.example.data

import com.example.model.Card
import com.example.model.CardStatus
import com.example.model.DayScholarStatus
import com.example.model.FeeStatus
import com.example.model.GateVerificationDecision
import com.example.model.ScanLog
import com.example.model.Student
import com.example.model.StudentScanResult
import com.example.model.SyncInfo
import com.example.model.SyncStatus
import com.example.model.SyncSummary
import com.example.crypto.CardDateUtils
import com.example.crypto.ValidityCheckResult
import com.example.crypto.TrustedIssuerRegistry
import com.example.util.CardCryptoManager
import com.example.util.QrCodeUtils
import com.example.util.QrParseResult
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

class MockStudentRepository : StudentRepository {

    private val _students = MutableStateFlow<List<Student>>(emptyList())
    override val studentsFlow: Flow<List<Student>> = _students.asStateFlow()

    private val _cards = MutableStateFlow<List<Card>>(emptyList())
    private val _scanLogs = MutableStateFlow<List<ScanLog>>(emptyList())
    override val scanLogsFlow: Flow<List<ScanLog>> = _scanLogs.asStateFlow()

    private val _guardianNotifications = MutableStateFlow<List<com.example.model.GuardianNotification>>(emptyList())
    override val guardianNotificationsFlow: Flow<List<com.example.model.GuardianNotification>> = _guardianNotifications.asStateFlow()

    private val _exeatPasses = MutableStateFlow<List<com.example.model.ExeatPass>>(emptyList())
    override val exeatPassesFlow: Flow<List<com.example.model.ExeatPass>> = _exeatPasses.asStateFlow()

    private var lastSyncTime = System.currentTimeMillis()
    private val _syncInfo = MutableStateFlow(
        SyncInfo(
            status = SyncStatus.SYNCED,
            lastSyncTimestamp = lastSyncTime,
            isOnline = true,
            pendingLogsCount = 0
        )
    )
    override val syncInfoFlow: Flow<SyncInfo> = _syncInfo.asStateFlow()

    override suspend fun getStudentById(id: String): Student? {
        val trimmed = id.trim()
        return _students.value.firstOrNull {
            it.id.equals(trimmed, ignoreCase = true)
        }
    }

    override suspend fun getStudentByStudentNumber(studentNumber: String): Student? {
        val clean = studentNumber.trim()
        return _students.value.firstOrNull {
            it.studentNumber.equals(clean, ignoreCase = true)
        }
    }

    override suspend fun getStudentByCardIdentifier(cardIdentifier: String): Student? {
        val clean = cardIdentifier.trim().uppercase()
        val card = _cards.value.firstOrNull {
            it.cardIdentifier.equals(clean, ignoreCase = true) || it.id.equals(clean, ignoreCase = true)
        } ?: return null
        return _students.value.firstOrNull {
            (it.id == card.studentId || it.studentNumber == card.studentNumber) && !it.isDeleted
        }
    }

    override suspend fun verifyStudentByQr(rawQrCode: String): StudentScanResult {
        val lastSync = lastSyncTime
        val isOffline = !_syncInfo.value.isOnline

        val parseResult = QrCodeUtils.parseQrCode(rawQrCode)
        return when (parseResult) {
            is QrParseResult.Invalid -> {
                StudentScanResult.InvalidQr(
                    rawScannedString = rawQrCode,
                    errorReason = parseResult.reason
                )
            }
            is QrParseResult.LegacyUnsigned -> {
                StudentScanResult.InvalidQr(
                    rawScannedString = rawQrCode,
                    errorReason = "Rejected: Legacy unsigned QR format (${parseResult.formatDescription}) is not permitted on the production gate verification path. Reissue to authenticated V2 badge required."
                )
            }
            is QrParseResult.ValidV2Card -> {
                // 1. Enforce credential date validity
                when (val dateCheck = CardDateUtils.checkValidity(parseResult.validFrom, parseResult.validUntil)) {
                    is ValidityCheckResult.NotYetValid -> {
                        return StudentScanResult.InvalidQr(
                            rawScannedString = rawQrCode,
                            errorReason = "Card '${parseResult.cardId}' is not yet valid (valid from ${dateCheck.validFrom}). Access Denied."
                        )
                    }
                    is ValidityCheckResult.Expired -> {
                        return StudentScanResult.InvalidQr(
                            rawScannedString = rawQrCode,
                            errorReason = "Card '${parseResult.cardId}' expired on ${dateCheck.validUntil}. Access Denied. Please report to administration for renewal."
                        )
                    }
                    is ValidityCheckResult.MalformedDates -> {
                        return StudentScanResult.InvalidQr(
                            rawScannedString = rawQrCode,
                            errorReason = "Card '${parseResult.cardId}' has invalid validity dates: ${dateCheck.reason}"
                        )
                    }
                    is ValidityCheckResult.Valid -> { /* Valid date range */ }
                }

                // 2. Cryptographically verify signature against trusted public key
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
                        "Untrusted issuer key '${parseResult.kid}'. Card was issued by an unrecognized or revoked key authority."
                    } else {
                        "Cryptographic signature verification failed for card '${parseResult.cardId}'. Potential forgery, tampering, or invalid signature."
                    }
                    return StudentScanResult.InvalidQr(
                        rawScannedString = rawQrCode,
                        errorReason = errorReason
                    )
                }

                // 2. Query exact card record corresponding to the scanned cardId
                val card = _cards.value.firstOrNull {
                    it.cardIdentifier.equals(parseResult.cardId, ignoreCase = true) ||
                    it.id.equals(parseResult.cardId, ignoreCase = true)
                }

                if (card == null) {
                    return StudentScanResult.StudentNotFound(
                        parsedIdentifier = parseResult.cardId,
                        reason = "Card '${parseResult.cardId}' is cryptographically authentic but not registered in the school database.",
                        isOfflineData = isOffline,
                        lastSyncTimestamp = lastSync
                    )
                }

                // 3. Card MUST be ACTIVE. NO fallback to another active card!
                if (card.status != CardStatus.ACTIVE) {
                    val student = _students.value.firstOrNull {
                        it.id == card.studentId || it.studentNumber == card.studentNumber
                    } ?: Student(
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
                    return StudentScanResult.CardInactive(
                        student = student,
                        card = card,
                        cardStatus = card.status,
                        reason = reason,
                        isOfflineData = isOffline,
                        lastSyncTimestamp = lastSync
                    )
                }

                // 4. Retrieve associated student and verify not deleted
                val student = _students.value.firstOrNull {
                    (it.id == card.studentId || it.studentNumber == card.studentNumber) && !it.isDeleted
                }

                if (student == null) {
                    return StudentScanResult.StudentNotFound(
                        parsedIdentifier = parseResult.cardId,
                        reason = "Associated student record (${card.studentNumber}) was not found or has been deactivated/deleted.",
                        isOfflineData = isOffline,
                        lastSyncTimestamp = lastSync
                    )
                }

                // 5. Evaluate fee and day-scholar gate access rules
                if (!student.isDayScholar) {
                    StudentScanResult.Success(
                        student = student,
                        card = card,
                        isApproved = false,
                        reason = "Student is enrolled as a Boarding student and cannot pass Day Scholar gate.",
                        isOfflineData = isOffline,
                        lastSyncTimestamp = lastSync
                    )
                } else if (student.feesStatus == FeeStatus.OUTSTANDING) {
                    val formattedAmt = String.format(Locale.US, "%,.0f", student.outstandingAmount)
                    StudentScanResult.Success(
                        student = student,
                        card = card,
                        isApproved = false,
                        reason = "School fees are outstanding (Balance: UGX $formattedAmt). Direct to Bursar.",
                        isOfflineData = isOffline,
                        lastSyncTimestamp = lastSync
                    )
                } else {
                    StudentScanResult.Success(
                        student = student,
                        card = card,
                        isApproved = true,
                        reason = "Entry Approved: Authentic V2 Card (${card.cardIdentifier}) verified & Fees Cleared.",
                        isOfflineData = isOffline,
                        lastSyncTimestamp = lastSync
                    )
                }
            }
        }
    }

    private fun evaluateStudentAndCard(
        student: Student,
        isOffline: Boolean,
        lastSync: Long
    ): StudentScanResult {
        val studentCards = _cards.value.filter { it.studentId == student.id || it.studentNumber == student.studentNumber }
        val activeCard = studentCards.firstOrNull { it.status == CardStatus.ACTIVE }

        if (activeCard == null) {
            val latestCard = studentCards.maxByOrNull { it.issueDate }
            val dateFormat = SimpleDateFormat("dd MMM yyyy", Locale.US)

            return if (latestCard != null) {
                val dateStr = dateFormat.format(Date(latestCard.deactivationDate ?: latestCard.updatedAt))
                val reason = when (latestCard.status) {
                    CardStatus.LOST -> "Card ${latestCard.cardIdentifier} was reported LOST on $dateStr. Access Denied."
                    CardStatus.REPLACED -> "Card ${latestCard.cardIdentifier} was REPLACED on $dateStr. Please use active replacement card."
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
                val dummy = Card(
                    cardIdentifier = "NO-CARD",
                    studentId = student.id,
                    studentNumber = student.studentNumber,
                    status = CardStatus.DEACTIVATED,
                    reason = "No physical card registered"
                )
                StudentScanResult.CardInactive(
                    student = student,
                    card = dummy,
                    cardStatus = CardStatus.DEACTIVATED,
                    reason = "No active physical ID card registered for student ${student.studentNumber}.",
                    isOfflineData = isOffline,
                    lastSyncTimestamp = lastSync
                )
            }
        }

        return if (!student.isDayScholar) {
            StudentScanResult.Success(
                student = student,
                card = activeCard,
                isApproved = false,
                reason = "Student is enrolled as a Boarding student and cannot pass Day Scholar gate.",
                isOfflineData = isOffline,
                lastSyncTimestamp = lastSync
            )
        } else if (student.feesStatus == FeeStatus.OUTSTANDING) {
            val formattedAmt = String.format(Locale.US, "%,.0f", student.outstandingAmount)
            StudentScanResult.Success(
                student = student,
                card = activeCard,
                isApproved = false,
                reason = "School fees are outstanding (Balance: UGX $formattedAmt). Direct to Bursar.",
                isOfflineData = isOffline,
                lastSyncTimestamp = lastSync
            )
        } else {
            StudentScanResult.Success(
                student = student,
                card = activeCard,
                isApproved = true,
                reason = "Entry Approved: Fees Cleared & Card Active (${activeCard.cardIdentifier}).",
                isOfflineData = isOffline,
                lastSyncTimestamp = lastSync
            )
        }
    }

    override suspend fun updateFeeStatus(
        studentId: String,
        newStatus: FeeStatus,
        outstandingAmount: Double
    ): Result<Unit> {
        var found = false
        val now = System.currentTimeMillis()
        _students.update { list ->
            list.map { student ->
                if (student.id.equals(studentId, ignoreCase = true) || student.studentNumber.equals(studentId, ignoreCase = true)) {
                    found = true
                    student.copy(
                        feesStatus = newStatus,
                        outstandingAmount = if (newStatus == FeeStatus.CLEARED) 0.0 else if (outstandingAmount > 0) outstandingAmount else 450000.0,
                        updatedAt = now
                    )
                } else {
                    student
                }
            }
        }
        return if (found) Result.success(Unit) else Result.failure(Exception("Student not found"))
    }

    override suspend fun addStudent(student: Student): Result<Unit> {
        val existing = _students.value.firstOrNull {
            it.id.equals(student.id.trim(), ignoreCase = true) ||
                    it.studentNumber.equals(student.studentNumber.trim(), ignoreCase = true)
        }
        if (existing != null) {
            return Result.failure(Exception("Student with number '${student.studentNumber}' already exists"))
        }
        _students.update { list ->
            listOf(student) + list
        }
        // Keep the mock repository aligned with production: registration never
        // issues a credential. Cards are created only by an explicit Issue Card call.
        return Result.success(Unit)
    }

    override suspend fun updateStudent(student: Student): Result<Unit> {
        var found = false
        _students.update { list ->
            list.map { existing ->
                if (existing.id.equals(student.id.trim(), ignoreCase = true)) {
                    found = true
                    student
                } else {
                    existing
                }
            }
        }
        return if (found) Result.success(Unit) else Result.failure(Exception("Student not found"))
    }

    override suspend fun decideStudentRegistration(
        studentId: String,
        decision: String,
        reason: String?
    ): Result<Unit> {
        if (decision !in setOf("APPROVE", "REJECT")) {
            return Result.failure(IllegalArgumentException("Choose APPROVE or REJECT."))
        }
        if (decision == "REJECT" && reason.orEmpty().trim().length < 10) {
            return Result.failure(IllegalArgumentException("A rejection reason of at least 10 characters is required."))
        }
        var found = false
        _students.update { list ->
            list.map { student ->
                if (student.id == studentId && student.registrationStatus == "PENDING") {
                    found = true
                    student.copy(registrationStatus = if (decision == "APPROVE") "APPROVED" else "REJECTED")
                } else student
            }
        }
        return if (found) Result.success(Unit)
        else Result.failure(IllegalStateException("Only a pending registration can be decided."))
    }

    override suspend fun deleteStudent(studentId: String): Result<Unit> {
        _students.update { list ->
            list.filterNot { it.id.equals(studentId.trim(), ignoreCase = true) }
        }
        _cards.update { list ->
            list.filterNot { it.studentId.equals(studentId.trim(), ignoreCase = true) }
        }
        return Result.success(Unit)
    }

    override fun getCardsForStudentFlow(studentId: String): Flow<List<Card>> {
        return _cards.map { list -> list.filter { it.studentId == studentId } }
    }

    override suspend fun getCardsForStudent(studentId: String): List<Card> {
        return _cards.value.filter { it.studentId == studentId }
    }

    override suspend fun getActiveCardForStudent(studentId: String): Card? {
        return _cards.value.firstOrNull { it.studentId == studentId && it.status == CardStatus.ACTIVE }
    }

    override suspend fun issueCard(
        studentId: String,
        customIdentifier: String?,
        reason: String
    ): Result<Card> {
        val student = getStudentById(studentId) ?: return Result.failure(Exception("Student not found"))
        if (student.registrationStatus != "APPROVED") {
            return Result.failure(SecurityException("Student registration must be approved before an active ID card can be issued."))
        }
        if (!customIdentifier.isNullOrBlank()) {
            return Result.failure(IllegalArgumentException("Custom card identifiers are disabled. Card IDs must be generated randomly."))
        }
        val now = System.currentTimeMillis()
        val cardIdentifier = CardCryptoManager.generateSecureRandomCardId()
        val signedPayload = try {
            CardCryptoManager.signCardPayload(cardIdentifier, academicYear = student.academicYear)
        } catch (error: Exception) {
            return Result.failure(error)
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

        _cards.update { current ->
            val updatedOld = current.map {
                if (it.studentId == studentId && it.status == CardStatus.ACTIVE) {
                    it.copy(status = CardStatus.REPLACED, deactivationDate = now, replacedByCardId = newCard.id)
                } else it
            }
            listOf(newCard) + updatedOld
        }
        return Result.success(newCard)
    }

    override suspend fun reportCardLost(
        studentId: String,
        cardId: String,
        reason: String
    ): Result<Card> {
        var foundCard: Card? = null
        val now = System.currentTimeMillis()
        _cards.update { current ->
            current.map {
                if (it.id == cardId) {
                    val updated = it.copy(status = CardStatus.LOST, deactivationDate = now, reason = reason, updatedAt = now)
                    foundCard = updated
                    updated
                } else it
            }
        }
        return if (foundCard != null) Result.success(foundCard!!) else Result.failure(Exception("Card not found"))
    }

    override suspend fun issueReplacementCard(
        studentId: String,
        oldCardId: String,
        reason: String
    ): Result<Card> {
        val student = getStudentById(studentId) ?: return Result.failure(Exception("Student not found"))
        val now = System.currentTimeMillis()
        val newCardIdentifier = CardCryptoManager.generateSecureRandomCardId()
        val signedPayload = CardCryptoManager.signCardPayload(newCardIdentifier, academicYear = student.academicYear)

        val newCard = Card(
            id = UUID.randomUUID().toString(),
            cardIdentifier = newCardIdentifier,
            studentId = student.id,
            studentNumber = student.studentNumber,
            qrPayload = signedPayload,
            status = CardStatus.ACTIVE,
            issueDate = now,
            activationDate = now,
            reason = "Replacement card issued (replacing $oldCardId)",
            updatedAt = now
        )

        _cards.update { current ->
            val marked = current.map {
                if (it.id == oldCardId) {
                    it.copy(status = CardStatus.REPLACED, deactivationDate = now, replacedByCardId = newCard.id, reason = reason, updatedAt = now)
                } else it
            }
            listOf(newCard) + marked
        }
        return Result.success(newCard)
    }

    override suspend fun reissueCardToSecureV2(studentId: String): Result<Card> {
        val student = getStudentById(studentId) ?: return Result.failure(Exception("Student not found"))
        val now = System.currentTimeMillis()
        val newCardIdentifier = CardCryptoManager.generateSecureRandomCardId()
        val signedPayload = CardCryptoManager.signCardPayload(newCardIdentifier, academicYear = student.academicYear)

        val newCard = Card(
            id = UUID.randomUUID().toString(),
            cardIdentifier = newCardIdentifier,
            studentId = student.id,
            studentNumber = student.studentNumber,
            qrPayload = signedPayload,
            status = CardStatus.ACTIVE,
            issueDate = now,
            activationDate = now,
            reason = "Upgraded to cryptographically authenticated V2 badge",
            notes = "Issued with Ed25519 digital signature",
            updatedAt = now
        )

        _cards.update { current ->
            val updatedOld = current.map {
                if (it.studentId == studentId && it.status == CardStatus.ACTIVE) {
                    it.copy(
                        status = CardStatus.REPLACED,
                        deactivationDate = now,
                        replacedByCardId = newCard.id,
                        reason = "Replaced by authenticated V2 card $newCardIdentifier",
                        updatedAt = now
                    )
                } else it
            }
            listOf(newCard) + updatedOld
        }
        return Result.success(newCard)
    }

    override suspend fun deactivateCard(
        studentId: String,
        cardId: String,
        reason: String
    ): Result<Unit> {
        val now = System.currentTimeMillis()
        _cards.update { current ->
            current.map {
                if (it.id == cardId) {
                    it.copy(status = CardStatus.DEACTIVATED, deactivationDate = now, reason = reason, updatedAt = now)
                } else it
            }
        }
        return Result.success(Unit)
    }

    override suspend fun logVerificationScan(log: ScanLog) {
        _scanLogs.update { current ->
            listOf(log) + current
        }
        if (!_syncInfo.value.isOnline) {
            _syncInfo.update { it.copy(pendingLogsCount = it.pendingLogsCount + 1, status = SyncStatus.OFFLINE) }
        }

        // Auto-generate Guardian Notification for live gate updates
        val student = if (log.studentId != null) getStudentById(log.studentId) else if (log.studentNumber != null) getStudentByStudentNumber(log.studentNumber) else null
        if (student != null) {
            val isApproved = log.decision == GateVerificationDecision.APPROVED
            val timeStr = SimpleDateFormat("hh:mm a", Locale.getDefault()).format(Date(log.timestamp))
            val notif = com.example.model.GuardianNotification(
                studentId = student.id,
                studentNumber = student.studentNumber,
                studentName = student.fullName,
                guardianName = student.guardianName,
                guardianPhone = student.guardianPhone,
                type = if (isApproved) com.example.model.NotificationType.ARRIVAL else com.example.model.NotificationType.DENIED_ACCESS,
                message = if (isApproved) {
                    "✅ GATE ARRIVAL: ${student.fullName} (${student.studentNumber}) checked in safely at ${log.gateLocation} at $timeStr."
                } else {
                    "⚠️ GATE NOTICE: ${student.fullName} (${student.studentNumber}) was checked at ${log.gateLocation} at $timeStr. Reason: ${log.reason}."
                },
                timestamp = log.timestamp,
                gateLocation = log.gateLocation,
                isDelivered = false
            )
            _guardianNotifications.update { listOf(notif) + it }
        }
    }

    override suspend fun clearScanLogs() {
        _scanLogs.value = emptyList()
        _syncInfo.update { it.copy(pendingLogsCount = 0) }
    }

    override suspend fun issueExeatPass(pass: com.example.model.ExeatPass): Result<Unit> {
        _exeatPasses.update { listOf(pass) + it }
        // Create an alert for the guardian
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
        _guardianNotifications.update { listOf(notif) + it }
        return Result.success(Unit)
    }

    override suspend fun markExeatPassUsed(passId: String): Result<Unit> {
        _exeatPasses.update { list ->
            list.map {
                if (it.id == passId) it.copy(status = com.example.model.ExeatStatus.USED) else it
            }
        }
        return Result.success(Unit)
    }

    override suspend fun sendGuardianNotification(notification: com.example.model.GuardianNotification): Result<Unit> {
        _guardianNotifications.update { listOf(notification) + it }
        return Result.success(Unit)
    }

    override suspend fun syncWithCloud(): Result<SyncSummary> {
        val now = System.currentTimeMillis()
        lastSyncTime = now
        val pendingCount = _syncInfo.value.pendingLogsCount
        _scanLogs.update { list -> list.map { it.copy(isSyncedToCloud = true) } }
        _syncInfo.value = _syncInfo.value.copy(
            status = SyncStatus.SYNCED,
            lastSyncTimestamp = now,
            pendingLogsCount = 0,
            errorMessage = null
        )
        return Result.success(
            SyncSummary(
                studentsDownloaded = 0,
                studentsUpdated = 0,
                logsUploaded = pendingCount,
                timestamp = now
            )
        )
    }

    override fun setNetworkOnline(isOnline: Boolean) {
        _syncInfo.update {
            it.copy(
                isOnline = isOnline,
                status = if (isOnline) SyncStatus.SYNCED else SyncStatus.OFFLINE
            )
        }
    }

    override suspend fun resetToSampleData() {
        val s1 = Student(
            id = "stu-001",
            studentNumber = "OAK-2026-0001",
            firstName = "Michael",
            lastName = "Kasule",
            gradeClass = "Senior 4-A",
            isDayScholar = true,
            dayScholarType = DayScholarStatus.DAY_SCHOLAR_WALK,
            feesStatus = FeeStatus.CLEARED,
            outstandingAmount = 0.0,
            accessStatus = com.example.model.AccessStatus.APPROVED
        )
        val s2 = Student(
            id = "stu-002",
            studentNumber = "OAK-2026-0002",
            firstName = "Sophia",
            lastName = "Nanteza",
            gradeClass = "Senior 3-B",
            isDayScholar = true,
            dayScholarType = DayScholarStatus.DAY_SCHOLAR_BUS,
            feesStatus = FeeStatus.OUTSTANDING,
            outstandingAmount = 450000.0,
            accessStatus = com.example.model.AccessStatus.RESTRICTED_FEES
        )
        val s3 = Student(
            id = "stu-ltc-001",
            studentNumber = "LTC-2026-0001",
            firstName = "Emmanuel",
            lastName = "Okello",
            gradeClass = "Senior 3-A",
            isDayScholar = true,
            dayScholarType = DayScholarStatus.DAY_SCHOLAR_BUS,
            feesStatus = FeeStatus.CLEARED,
            outstandingAmount = 0.0,
            accessStatus = com.example.model.AccessStatus.APPROVED
        )
        _students.value = listOf(s1, s2, s3)
        _cards.value = listOf(
            Card(id = "card-001", studentId = s1.id, studentNumber = s1.studentNumber, cardIdentifier = "CARD-0001", qrPayload = CardCryptoManager.signCardPayload("CARD-0001"), status = CardStatus.ACTIVE, issueDate = System.currentTimeMillis()),
            Card(id = "card-002", studentId = s2.id, studentNumber = s2.studentNumber, cardIdentifier = "CARD-0002", qrPayload = CardCryptoManager.signCardPayload("CARD-0002"), status = CardStatus.ACTIVE, issueDate = System.currentTimeMillis()),
            Card(id = "card-003", studentId = s3.id, studentNumber = s3.studentNumber, cardIdentifier = "CARD-0003", qrPayload = CardCryptoManager.signCardPayload("CARD-0003"), status = CardStatus.ACTIVE, issueDate = System.currentTimeMillis())
        )
        _scanLogs.value = emptyList()
        _guardianNotifications.value = emptyList()
        _exeatPasses.value = emptyList()
        lastSyncTime = System.currentTimeMillis()
        _syncInfo.value = SyncInfo(
            status = SyncStatus.SYNCED,
            lastSyncTimestamp = lastSyncTime,
            isOnline = true,
            pendingLogsCount = 0
        )
    }

    override fun getLastSyncTimestamp(): Long = lastSyncTime

    override suspend fun allocateNextStudentNumber(year: Int): String {
        val prefix = "LTC-$year-"
        val existingSeqs = _students.value
            .map { it.studentNumber }
            .filter { it.startsWith(prefix, ignoreCase = true) }
            .mapNotNull {
                it.removePrefix(prefix).takeWhile { c -> c.isDigit() }.toIntOrNull()
            }
        val nextSeq = (existingSeqs.maxOrNull() ?: 0) + 1
        return String.format(Locale.US, "LTC-%d-%04d", year, nextSeq)
    }

    companion object {
        @Volatile
        private var instance: MockStudentRepository? = null

        fun getInstance(): MockStudentRepository {
            return instance ?: synchronized(this) {
                instance ?: MockStudentRepository().also { instance = it }
            }
        }
    }
}

    fun getAppDatabase(): com.example.data.local.AppDatabase? = null
    fun getSyncManager(): com.example.data.sync.SyncManager? = null
