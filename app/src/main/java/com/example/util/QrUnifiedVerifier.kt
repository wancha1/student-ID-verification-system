package com.example.util

import com.example.crypto.CardDateUtils
import com.example.crypto.TrustedIssuerRegistry
import com.example.crypto.ValidityCheckResult
import com.example.data.local.AppDatabase
import com.example.data.local.AttendanceRecordEntity
import com.example.data.local.MealRecordEntity
import com.example.data.local.MealEligibilityEntity
import com.example.data.sync.SCHOLINK_LTC_SCHOOL_ID
import com.example.data.local.ScanLogEntity
import com.example.data.sync.SyncManager
import com.example.model.AttendanceRecord
import com.example.model.AuthUser
import com.example.model.Card
import com.example.model.CardStatus
import com.example.model.DepartmentVerificationResult
import com.example.model.ExamClearanceStatus
import com.example.model.FeeStatus
import com.example.model.GateDirection
import com.example.model.MealRecord
import com.example.model.MealServingStatus
import com.example.model.MealType
import com.example.model.ScanDepartment
import com.example.model.Student
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Single shared scanning and verification pipeline for all departments at Lira Town College.
 *
 * Pipeline sequence:
 * 1. Scan QR
 * 2. Verify P-256 cryptographic signature
 * 3. Validate credential format and dates (institutional Uganda/Kampala timezone)
 * 4. Look up exact card ID in database (no fallback)
 * 5. Verify card status (ACTIVE) and student status (ACTIVE / not deleted)
 * 6. Authorize the signed-in staff member's requested action and department
 * 7. Apply department-specific business rules
 * 8. Return department verification result
 * 9. Persist event to Room local database and trigger sync
 */
object QrUnifiedVerifier {

    internal const val MEAL_ENTITLEMENT_MAX_AGE_MS = 15 * 60 * 1000L
    private val dateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.US)

    internal fun isMealEntitlementSnapshotFresh(
        entitlement: MealEligibilityEntity?,
        now: Long,
        maxAgeMs: Long = MEAL_ENTITLEMENT_MAX_AGE_MS
    ): Boolean = entitlement != null &&
        entitlement.lastSyncedAt <= now &&
        now - entitlement.lastSyncedAt <= maxAgeMs

    internal fun isMealEntitlementActiveOn(
        entitlement: MealEligibilityEntity?,
        serviceDate: String
    ): Boolean = entitlement != null &&
        entitlement.isEligible &&
        entitlement.effectiveFrom <= serviceDate &&
        (entitlement.effectiveUntil == null || entitlement.effectiveUntil >= serviceDate)

    suspend fun verifyAndProcessScan(
        rawQrCode: String,
        department: ScanDepartment,
        currentUser: AuthUser,
        database: AppDatabase,
        syncManager: SyncManager,
        // Context parameters for department actions:
        gateDirection: GateDirection = GateDirection.ENTRY,
        mealType: MealType = MealType.LUNCH,
        examCode: String = "UNEB-UCE-2026",
        attendanceSubject: String = "Mathematics",
        attendanceSessionName: String = "Morning Lesson 1"
    ): DepartmentVerificationResult = withContext(Dispatchers.IO) {
        val lastSync = syncManager.getLastSyncTimestamp()
        val isOffline = !syncManager.syncInfo.value.isOnline

        // Step 0: Permission Check
        if (!currentUser.hasPermission(department.requiredPermission)) {
            return@withContext DepartmentVerificationResult.PermissionDenied(
                department = department,
                requiredPermission = department.requiredPermission,
                message = "Access Denied: ${department.title} scanning requires ${department.requiredPermission.name} authorization for role ${currentUser.role.title}."
            )
        }

        // Step 1: Parse QR
        val parseResult = QrCodeUtils.parseQrCode(rawQrCode)
        if (parseResult !is QrParseResult.ValidV2Card) {
            val errorReason = when (parseResult) {
                is QrParseResult.LegacyUnsigned -> "This is an older student ID card that this scanner cannot accept. Please ask Administration to issue a new card."
                is QrParseResult.Invalid -> "This QR code could not be read. Make sure the full student ID is visible and try again. If it keeps failing, refer the student to Administration."
                else -> "Unrecognized QR format."
            }
            return@withContext DepartmentVerificationResult.InvalidCredential(
                rawCode = rawQrCode,
                errorReason = errorReason
            )
        }

        // Step 2 & 3: Validate credential format and date boundaries
        when (val dateCheck = CardDateUtils.checkValidity(parseResult.validFrom, parseResult.validUntil)) {
            is ValidityCheckResult.NotYetValid -> {
                return@withContext DepartmentVerificationResult.InvalidCredential(
                    rawCode = rawQrCode,
                    errorReason = "This student ID card is not active yet. Please ask Administration to confirm its validity."
                )
            }
            is ValidityCheckResult.Expired -> {
                return@withContext DepartmentVerificationResult.InvalidCredential(
                    rawCode = rawQrCode,
                    errorReason = "This student ID card has expired. Please refer the student to Administration for renewal."
                )
            }
            is ValidityCheckResult.MalformedDates -> {
                return@withContext DepartmentVerificationResult.InvalidCredential(
                    rawCode = rawQrCode,
                    errorReason = "This student ID card has invalid validity information. Please refer the student to Administration."
                )
            }
            is ValidityCheckResult.Valid -> { /* Valid range */ }
        }

        // Step 4: Cryptographically verify signature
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
            return@withContext DepartmentVerificationResult.InvalidCredential(
                rawCode = rawQrCode,
                errorReason = errorReason
            )
        }

        // Step 5: Look up exact card ID
        val cardEntity = database.cardDao().getCardByIdentifier(parseResult.cardId)
            ?: database.cardDao().getCardById(parseResult.cardId)
        if (cardEntity == null) {
            return@withContext DepartmentVerificationResult.StudentNotFound(
                cardId = parseResult.cardId,
                reason = "We could not find this student ID in the school's current records. The terminal has refreshed its roster; ask Administration to check the card before proceeding."
            )
        }
        val card = cardEntity.toDomain()

        // Step 6: Verify card status
        if (card.status != CardStatus.ACTIVE) {
            val studentEntity = database.studentDao().getStudentById(card.studentId)
                ?: database.studentDao().getStudentByStudentNumber(card.studentNumber)
            val student = studentEntity?.toDomain()
            val dateStr = SimpleDateFormat("dd MMM yyyy", Locale.US).format(Date(card.deactivationDate ?: card.updatedAt))
            val reason = when (card.status) {
                CardStatus.LOST -> "Card ${card.cardIdentifier} was reported LOST on $dateStr. Access Denied."
                CardStatus.REPLACED -> "Card ${card.cardIdentifier} was REPLACED on $dateStr. Access Denied. Please present newly issued active card."
                CardStatus.DEACTIVATED -> "Card ${card.cardIdentifier} has been DEACTIVATED. Access Denied."
                CardStatus.ACTIVE -> "Card status unverified."
            }
            return@withContext DepartmentVerificationResult.CardInactive(
                student = student,
                card = card,
                cardStatus = card.status,
                reason = reason
            )
        }

        // Step 7: Verify student record
        val studentEntity = database.studentDao().getStudentById(card.studentId)
            ?: database.studentDao().getStudentByStudentNumber(card.studentNumber)
        if (studentEntity == null || studentEntity.isDeleted) {
            return@withContext DepartmentVerificationResult.StudentNotFound(
                cardId = parseResult.cardId,
                reason = "This card is valid, but the student's record is missing or inactive. Ask Administration to check the student's record before proceeding."
            )
        }
        val student = studentEntity.toDomain()

        // V1 has no separate student-registration approval workflow.
        // A registered active student with a valid signed card proceeds to the
        // department's own policy checks; legacy PENDING status is not a denial.
        
        val todayStr = dateFormat.format(Date())
        val now = System.currentTimeMillis()

        // Step 8: Apply Department Workflows
        when (department) {
            ScanDepartment.GATE -> {
                // Neither entry nor exit is authorized until LTC approves and configures
                // direction-aware gate policy. A valid identity is not movement permission.
                val directionLabel = gateDirection.name
                val decisionReason =
                    "Identity and active card verified. $directionLabel movement is not authorized by this app until LTC approves the gate policy."
                val logEntity = ScanLogEntity(
                    id = UUID.randomUUID().toString(),
                    studentId = student.id,
                    studentNumber = student.studentNumber,
                    studentName = student.fullName,
                    gradeClass = student.gradeClass,
                    cardId = card.id,
                    cardIdentifier = card.cardIdentifier,
                    qrPayload = card.qrPayload,
                    timestamp = now,
                    decision = "POLICY_PENDING",
                    feeStatus = null,
                    cardStatus = card.status.name,
                    isDayScholar = student.isDayScholar,
                    isApproved = false,
                    reason = decisionReason,
                    isOfflineDecision = isOffline,
                    dataSyncTimestampAtScan = lastSync,
                    guardName = currentUser.name,
                    deviceIdentifier = currentUser.station,
                    gateLocation = currentUser.station,
                    isSyncedToCloud = false
                )
                database.scanLogDao().insertScanLog(logEntity)
                syncManager.notifyLocalLogAdded()

                return@withContext DepartmentVerificationResult.Success(
                    student = student,
                    card = card,
                    department = ScanDepartment.GATE,
                    isAllowed = false,
                    statusHeadline = "$directionLabel POLICY DECISION PENDING",
                    statusDetail = "Identity and active card verified. No movement authorization was issued. Follow the school's approved procedure; this scan is recorded for audit only.",
                    isOffline = isOffline,
                    syncTimestamp = lastSync,
                    gateDirection = gateDirection,
                    isPolicyPending = true
                )
            }

            ScanDepartment.MEALS -> {
                val today = todayStr
                if (!mealType.isEnabledForServing) {
                    return@withContext DepartmentVerificationResult.Success(
                        student = student,
                        card = card,
                        department = ScanDepartment.MEALS,
                        isAllowed = false,
                        statusHeadline = "MEAL TYPE NOT ENABLED",
                        statusDetail = "V1 supports Lunch and Dinner only.",
                        isOffline = isOffline,
                        syncTimestamp = lastSync,
                        mealType = mealType,
                        mealStatus = MealServingStatus.POLICY_PENDING,
                        isPolicyPending = true
                    )
                }

                val entitlement = database.mealEligibilityDao()
                    .getForStudent(SCHOLINK_LTC_SCHOOL_ID, student.id)
                    .firstOrNull { it.mealType == mealType.name }
                if (!isMealEntitlementSnapshotFresh(entitlement, now)) {
                    return@withContext DepartmentVerificationResult.Success(
                        student = student,
                        card = card,
                        department = ScanDepartment.MEALS,
                        isAllowed = false,
                        statusHeadline = "MEAL ELIGIBILITY NOT VERIFIED",
                        statusDetail = "No recent server-confirmed ${mealType.displayName} eligibility snapshot is available. Refresh eligibility before serving; offline or stale data cannot authorize a meal.",
                        isOffline = isOffline,
                        syncTimestamp = lastSync,
                        mealType = mealType,
                        mealStatus = MealServingStatus.POLICY_PENDING,
                        isPolicyPending = true
                    )
                }

                val currentlyEligible = isMealEntitlementActiveOn(entitlement, today)
                if (!currentlyEligible) {
                    return@withContext DepartmentVerificationResult.Success(
                        student = student,
                        card = card,
                        department = ScanDepartment.MEALS,
                        isAllowed = false,
                        statusHeadline = "NOT ELIGIBLE FOR ${mealType.displayName.uppercase(Locale.US)}",
                        statusDetail = "An Administrator has not granted active ${mealType.displayName} eligibility for this student on $today.",
                        isOffline = isOffline,
                        syncTimestamp = lastSync,
                        mealType = mealType,
                        mealStatus = MealServingStatus.BLOCKED_NO_MEAL_CLEARANCE,
                        isPolicyPending = false
                    )
                }

                val previous = database.mealRecordDao().findServing(student.id, mealType.name, today)
                if (previous != null) {
                    return@withContext DepartmentVerificationResult.DuplicateAction(
                        student = student,
                        department = ScanDepartment.MEALS,
                        message = "DUPLICATE SERVING: ${student.fullName} already has ${mealType.displayName} recorded for $today.",
                        existingEventTimestamp = previous.timestamp
                    )
                }

                val mealRecord = MealRecord(
                    studentId = student.id,
                    studentNumber = student.studentNumber,
                    studentName = student.fullName,
                    gradeClass = student.gradeClass,
                    mealType = mealType,
                    mealDate = today,
                    timestamp = now,
                    serverName = currentUser.name,
                    status = MealServingStatus.SERVED,
                    notes = if (isOffline) "Recorded offline; server entitlement revalidation pending sync." else "Recorded locally; server entitlement revalidation pending sync."
                )
                database.mealRecordDao().insertOrUpdate(MealRecordEntity.fromDomain(mealRecord, isSynced = false))
                syncManager.notifyLocalLogAdded()

                return@withContext DepartmentVerificationResult.Success(
                    student = student,
                    card = card,
                    department = ScanDepartment.MEALS,
                    isAllowed = true,
                    statusHeadline = "ELIGIBLE — SERVING RECORDED",
                    statusDetail = if (isOffline) {
                        "Cached eligibility is recent. This serving is saved offline and will be revalidated by the server when connectivity returns."
                    } else {
                        "Eligibility is current in the local snapshot. The server will revalidate entitlement during synchronization."
                    },
                    isOffline = isOffline,
                    syncTimestamp = lastSync,
                    mealType = mealType,
                    mealStatus = MealServingStatus.SERVED,
                    isPolicyPending = false
                )
            }

            ScanDepartment.EXAMINATIONS -> {
                // Fees, required documents and exceptions are not sufficient on their own
                // to authorize exam admission without an approved school clearance policy.
                return@withContext DepartmentVerificationResult.Success(
                    student = student,
                    card = card,
                    department = ScanDepartment.EXAMINATIONS,
                    isAllowed = false,
                    statusHeadline = "EXAM CLEARANCE POLICY PENDING",
                    statusDetail = "Identity and active card verified. No examination admission decision was issued. Refer to the approved manual clearance process until school policy is configured.",
                    isOffline = isOffline,
                    syncTimestamp = lastSync,
                    examStatus = ExamClearanceStatus.POLICY_PENDING,
                    isPolicyPending = true
                )
            }

            ScanDepartment.ATTENDANCE -> {
                // Class and session context
                // Prevent duplicate attendance for the same student, sessionName, and lessonDate
                val existingAttendance = database.attendanceRecordDao().findAttendance(
                    studentId = student.id,
                    lessonDate = todayStr,
                    sessionName = attendanceSessionName
                )
                if (existingAttendance != null) {
                    val prevTime = SimpleDateFormat("HH:mm", Locale.US).format(Date(existingAttendance.timestamp))
                    return@withContext DepartmentVerificationResult.DuplicateAction(
                        student = student,
                        department = ScanDepartment.ATTENDANCE,
                        message = "DUPLICATE ATTENDANCE: ${student.fullName} was already marked present for $attendanceSubject ($attendanceSessionName) at $prevTime.",
                        existingEventTimestamp = existingAttendance.timestamp
                    )
                }

                val attId = UUID.randomUUID().toString()
                val record = AttendanceRecord(
                    id = attId,
                    studentId = student.id,
                    studentNumber = student.studentNumber,
                    studentName = student.fullName,
                    gradeClass = student.gradeClass,
                    subject = attendanceSubject,
                    sessionName = attendanceSessionName,
                    lessonDate = todayStr,
                    timestamp = now,
                    teacherName = currentUser.name,
                    isPresent = true,
                    notes = "Marked via QR Badge"
                )
                database.attendanceRecordDao().insertOrUpdate(AttendanceRecordEntity.fromDomain(record, isSynced = false))
                syncManager.notifyLocalLogAdded()

                return@withContext DepartmentVerificationResult.Success(
                    student = student,
                    card = card,
                    department = ScanDepartment.ATTENDANCE,
                    isAllowed = true,
                    statusHeadline = "Present in Class",
                    statusDetail = "${student.fullName} marked present for $attendanceSubject - $attendanceSessionName.",
                    isOffline = isOffline,
                    syncTimestamp = lastSync,
                    attendanceSubject = attendanceSubject,
                    attendanceSession = attendanceSessionName
                )
            }
        }
    }
}

private data class Tuple4<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)
