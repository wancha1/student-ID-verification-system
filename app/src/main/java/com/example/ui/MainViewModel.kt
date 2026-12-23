package com.example.ui

import com.example.BuildConfig

import android.content.Context
import androidx.room.withTransaction
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.StudentRepository
import com.example.data.local.MealEligibilityEntity
import com.example.data.local.MealResolutionAuditEntity
import com.example.data.local.SchoolClassEntity
import com.example.data.local.SchoolStreamEntity
import com.example.data.auth.SupabaseClientFactory
import com.example.data.auth.SupabaseStaffAuthenticator
import com.example.model.AuthUser
import com.example.model.Card
import com.example.model.CardStatus
import com.example.model.ExeatPass
import com.example.model.FeeStatus
import com.example.model.GateVerificationDecision
import com.example.model.GuardianNotification
import com.example.model.StaffNotification
import com.example.model.StaffNotificationSeverity
import com.example.model.NotificationType
import com.example.model.ScanDepartment
import com.example.model.GateDirection
import com.example.model.DepartmentVerificationResult
import com.example.model.AttendanceRecord
import com.example.model.ExamException
import com.example.model.ExamClearanceStatus
import com.example.data.database
import com.example.data.syncManagerInstance
import com.example.util.QrUnifiedVerifier
import com.example.model.MealRecord
import com.example.model.MealServingStatus
import com.example.model.MealType
import com.example.model.MealVerificationResult
import com.example.model.ScanLog
import com.example.model.Student
import com.example.model.StudentRequirement
import com.example.model.StudentScanResult
import com.example.model.StaffPermission
import com.example.model.SyncInfo
import com.example.model.SyncStatus
import com.example.model.UserRole
import com.example.crypto.KeystoreIssuerManager
import com.example.crypto.IssuerEnrollmentCoordinator
import com.example.crypto.TrustedIssuerRegistry
import com.example.crypto.TrustedIssuerEntry
import com.example.util.CardCryptoManager
import com.example.util.ExportFormat
import com.example.util.ExportManager
import com.example.util.ExportUtils
import com.example.util.FeedbackHelper
import com.example.util.QrCodeUtils
import com.example.util.QrParseResult
import com.example.util.SecurityManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** Stable idempotency key: identical retries reuse the same server request id. */
private fun rejectedMealResolutionRequestId(
    originalMeal: com.example.data.local.MealRecordEntity,
    action: String,
    reason: String,
    resolvedMeal: com.example.data.local.MealRecordEntity? = null,
    receiptId: String
): String {
    fun snapshotFields(meal: com.example.data.local.MealRecordEntity): List<String> = listOf(
        meal.id, meal.studentId, meal.studentNumber, meal.studentName, meal.gradeClass,
        meal.mealType, meal.mealDate, meal.timestamp.toString(), meal.serverName,
        meal.status, meal.notes
    )
    val canonicalPayload = (listOf(action, reason.trim(), receiptId) + snapshotFields(originalMeal) +
        (resolvedMeal?.let { snapshotFields(it) } ?: listOf("NO_RESOLVED_SNAPSHOT")))
        .joinToString("\u001f")
    return UUID.nameUUIDFromBytes(canonicalPayload.toByteArray(Charsets.UTF_8)).toString()
}

enum class FeeFilter { ALL, CLEARED, OUTSTANDING }

@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModel(
    private val repository: StudentRepository,
    private val appContext: Context? = null
) : ViewModel() {

    private val VERSION_ONE_ROLES = setOf(
            UserRole.ADMINISTRATOR,
            UserRole.HEAD_TEACHER_MANAGEMENT,
            UserRole.GATE_STAFF,
        UserRole.MEAL_SERVING_STAFF
    )

    // Supabase sessions are restored from the encrypted Android Keystore vault.
    // Every restore revalidates the user's active LTC membership against Postgres RLS.
    private var sessionRestoreStarted = false
    private var supabaseAuthenticator: SupabaseStaffAuthenticator? = null
    private val _currentUser = MutableStateFlow<AuthUser?>(null)

    fun restoreSupabaseSession(context: Context) {
        if (sessionRestoreStarted || _currentUser.value != null) return
        sessionRestoreStarted = true
        viewModelScope.launch {
            try {
                val authenticator = SupabaseStaffAuthenticator(
                    SupabaseClientFactory.getInstance(context.applicationContext)
                )
                supabaseAuthenticator = authenticator
                val staff = authenticator.restoreSession()
                if (staff != null && _currentUser.value == null) {
                    loginAs(staff.role, staff.displayName, staff.hasExplicitFinanceAccess)
                    syncInBackground()
                    if (staff.role == UserRole.ADMINISTRATOR || staff.role == UserRole.MEAL_SERVING_STAFF) {
                        refreshMealEligibility()
                    }
                }
            } catch (_: Exception) {
                // Fail closed: network, configuration or membership errors never grant a role.
                // Keep the login screen visible so the staff member can retry.
            } finally {
                sessionRestoreStarted = false
            }
        }
    }
    val currentUser: StateFlow<AuthUser?> = _currentUser.asStateFlow()

    // Students list from repository
    val allStudents: StateFlow<List<Student>> = repository.studentsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // Server-issued school catalogue IDs are cached in Room for offline registration.
    val schoolClasses: StateFlow<List<SchoolClassEntity>> = (
        repository.database?.schoolClassDao()?.observeClasses(BuildConfig.SCHOLINK_SCHOOL_ID)
            ?: flowOf(emptyList())
    ).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val schoolStreams: StateFlow<List<SchoolStreamEntity>> = (
        repository.database?.schoolClassDao()?.observeAllStreams(BuildConfig.SCHOLINK_SCHOOL_ID)
            ?: flowOf(emptyList())
    ).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // Issued physical ID cards from Room repository (used for Batch CR80 Print Studio)
    val allCards: StateFlow<List<Card>> = (
        (repository as? com.example.data.RoomStudentRepository)?.allCardsFlow ?: flowOf(emptyList())
    ).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // Gate verification audit logs
    val scanLogs: StateFlow<List<ScanLog>> = repository.scanLogsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // Guardian SMS / Notification dispatch history
    val guardianNotifications: StateFlow<List<GuardianNotification>> = repository.guardianNotificationsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // Staff notifications are persisted locally and queried only for the authenticated role.
    val staffNotifications: StateFlow<List<StaffNotification>> = currentUser
        .flatMapLatest { user ->
            if (user == null) flowOf(emptyList()) else repository.observeStaffNotifications(user.role)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun publishStaffNotification(
        category: String,
        title: String,
        message: String,
        severity: StaffNotificationSeverity,
        recipientRoles: Set<UserRole>
    ) {
        if (recipientRoles.isEmpty()) return
        val eventId = UUID.randomUUID().toString()
        viewModelScope.launch {
            recipientRoles.forEach { role ->
                val notification = StaffNotification(
                    id = "$eventId-${role.name}",
                    eventId = eventId,
                    recipientRole = role,
                    category = category,
                    title = title,
                    message = message,
                    severity = severity
                )
                repository.saveStaffNotification(notification)
            }
        }
    }

    fun markStaffNotificationRead(notificationId: String) {
        val role = _currentUser.value?.role ?: return
        viewModelScope.launch { repository.markStaffNotificationRead(notificationId, role) }
    }

    fun markAllStaffNotificationsRead() {
        val role = _currentUser.value?.role ?: return
        viewModelScope.launch { repository.markAllStaffNotificationsRead(role) }
    }

    // Student Exeat and Gate passes
    val exeatPasses: StateFlow<List<ExeatPass>> = repository.exeatPassesFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // Synchronization state & freshness
    val mealEligibility: StateFlow<List<MealEligibilityEntity>> = repository.mealEligibilityFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val syncInfo: StateFlow<SyncInfo> = repository.syncInfoFlow
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5000),
            SyncInfo(
                status = SyncStatus.SYNCED,
                lastSyncTimestamp = System.currentTimeMillis(),
                isOnline = true,
                pendingLogsCount = 0
            )
        )

    // Guard Scan State
    private val _activeScanResult = MutableStateFlow<StudentScanResult?>(null)
    val activeScanResult: StateFlow<StudentScanResult?> = _activeScanResult.asStateFlow()

    private val _currentScannedStudent = MutableStateFlow<Student?>(null)
    val currentScannedStudent: StateFlow<Student?> = _currentScannedStudent.asStateFlow()

    private val _currentScannedCard = MutableStateFlow<Card?>(null)
    val currentScannedCard: StateFlow<Card?> = _currentScannedCard.asStateFlow()

    private val _scanError = MutableStateFlow<String?>(null)
    val scanError: StateFlow<String?> = _scanError.asStateFlow()

    private val _isScannerOpen = MutableStateFlow(false)
    val isScannerOpen: StateFlow<Boolean> = _isScannerOpen.asStateFlow()

    // Admin Search & Filter States
    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _feeFilter = MutableStateFlow(FeeFilter.ALL)
    val feeFilter: StateFlow<FeeFilter> = _feeFilter.asStateFlow()

    private val _selectedStudentId = MutableStateFlow<String?>(null)

    // Derived filtered students for Admin list
    val filteredStudents: StateFlow<List<Student>> = combine(
        allStudents,
        _searchQuery,
        _feeFilter
    ) { students, query, filter ->
        students.filter { student ->
            val matchesQuery = query.isBlank() ||
                student.fullName.contains(query, ignoreCase = true) ||
                student.studentNumber.contains(query, ignoreCase = true) ||
                student.id.contains(query, ignoreCase = true) ||
                student.gradeClass.contains(query, ignoreCase = true) ||
                student.transportRoute.contains(query, ignoreCase = true)

            val matchesFilter = when (filter) {
                FeeFilter.ALL -> true
                FeeFilter.CLEARED -> student.feesStatus == FeeStatus.CLEARED
                FeeFilter.OUTSTANDING -> student.feesStatus == FeeStatus.OUTSTANDING
            }

            matchesQuery && matchesFilter
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // Selected student detail (reactively updated if repo changes)
    val selectedStudentDetail: StateFlow<Student?> = combine(
        allStudents,
        _selectedStudentId
    ) { students, selectedId ->
        if (selectedId == null) null
        else students.firstOrNull { it.id.equals(selectedId, ignoreCase = true) || it.studentNumber.equals(selectedId, ignoreCase = true) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    // Cards associated with the currently selected student
    val selectedStudentCards: StateFlow<List<Card>> = _selectedStudentId.flatMapLatest { id ->
        if (id == null) flowOf(emptyList())
        else repository.getCardsForStudentFlow(id)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // User feedback notifications
    private val _userFeedbackMessage = MutableStateFlow<String?>(null)
    val userFeedbackMessage: StateFlow<String?> = _userFeedbackMessage.asStateFlow()

    // ==========================================
    // MEALS MASTER STATE & ACCESS CONTROL
    // ==========================================

    // Multi-Department Unified Scanner State
    private val _selectedDepartment = MutableStateFlow(ScanDepartment.GATE)
    val selectedDepartment: StateFlow<ScanDepartment> = _selectedDepartment.asStateFlow()

    private val _departmentScanResult = MutableStateFlow<DepartmentVerificationResult?>(null)
    val departmentScanResult: StateFlow<DepartmentVerificationResult?> = _departmentScanResult.asStateFlow()

    private val _gateDirection = MutableStateFlow(GateDirection.ENTRY)
    val gateDirection: StateFlow<GateDirection> = _gateDirection.asStateFlow()

    private val _selectedAttendanceSubject = MutableStateFlow("Mathematics")
    val selectedAttendanceSubject: StateFlow<String> = _selectedAttendanceSubject.asStateFlow()

    private val _selectedAttendanceSession = MutableStateFlow("Morning Lesson 1")
    val selectedAttendanceSession: StateFlow<String> = _selectedAttendanceSession.asStateFlow()

    private val _attendanceRecords = MutableStateFlow<List<AttendanceRecord>>(emptyList())
    val attendanceRecords: StateFlow<List<AttendanceRecord>> = _attendanceRecords.asStateFlow()

    private val _examExceptions = MutableStateFlow<List<ExamException>>(emptyList())
    val examExceptions: StateFlow<List<ExamException>> = _examExceptions.asStateFlow()

    private val _activeMealType = MutableStateFlow(MealType.LUNCH)
    val activeMealType: StateFlow<MealType> = _activeMealType.asStateFlow()

    private val _mealRecords = MutableStateFlow<List<MealRecord>>(emptyList())
    val mealRecords: StateFlow<List<MealRecord>> = _mealRecords.asStateFlow()

    private val _mealResolutionAudits = MutableStateFlow<List<com.example.data.local.MealResolutionAuditEntity>>(emptyList())
    val mealResolutionAudits: StateFlow<List<com.example.data.local.MealResolutionAuditEntity>> = _mealResolutionAudits.asStateFlow()

    private val _mealScanOutcome = MutableStateFlow<MealVerificationResult?>(null)
    val mealScanOutcome: StateFlow<MealVerificationResult?> = _mealScanOutcome.asStateFlow()

    private val _isMealScannerOpen = MutableStateFlow(false)
    val isMealScannerOpen: StateFlow<Boolean> = _isMealScannerOpen.asStateFlow()

    init {
        // Operational history is sourced from Room, not in-memory demo lists.
        repository.database?.let { db ->
            viewModelScope.launch {
                db.mealRecordDao().observeAll().collect { rows ->
                    _mealRecords.value = rows.map { it.toDomain() }
                }
            }
            viewModelScope.launch {
                db.mealResolutionAuditDao().observeAll().collect { rows ->
                    _mealResolutionAudits.value = rows
                }
            }
            viewModelScope.launch {
                db.attendanceRecordDao().observeAll().collect { rows ->
                    _attendanceRecords.value = rows.map { it.toDomain() }
                }
            }
            viewModelScope.launch {
                db.examExceptionDao().observeAll().collect { rows ->
                    _examExceptions.value = rows.map { it.toDomain() }
                }
            }
        }
    }


    // ==========================================
    // REQUIREMENTS MASTER STATE & CHECKLIST
    // ==========================================
    private val _requirementsOverrides = MutableStateFlow<Map<String, StudentRequirement>>(emptyMap())
    private val _requirementsSearchQuery = MutableStateFlow("")
    val requirementsSearchQuery: StateFlow<String> = _requirementsSearchQuery.asStateFlow()

    private val _isRequirementScannerOpen = MutableStateFlow(false)
    val isRequirementScannerOpen: StateFlow<Boolean> = _isRequirementScannerOpen.asStateFlow()

    private val _scannedRequirementStudentId = MutableStateFlow<String?>(null)
    val scannedRequirementStudentId: StateFlow<String?> = _scannedRequirementStudentId.asStateFlow()

    val requirementsList: StateFlow<List<StudentRequirement>> = combine(
        allStudents,
        _requirementsOverrides,
        _requirementsSearchQuery
    ) { students, overrides, query ->
        students.map { student ->
            overrides[student.id] ?: StudentRequirement(
                studentId = student.id,
                studentNumber = student.studentNumber,
                studentName = student.fullName,
                gradeClass = student.gradeClass,
                // Each requirement must be explicitly verified; fee and boarding status are not evidence.
                notes = student.notes
            )
        }.filter {
            if (query.isBlank()) true
            else it.studentName.contains(query, ignoreCase = true) ||
                 it.studentNumber.contains(query, ignoreCase = true) ||
                 it.gradeClass.contains(query, ignoreCase = true)
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun loginAs(role: UserRole, customName: String? = null, hasFinancePermission: Boolean = false) {
        if (role !in VERSION_ONE_ROLES) {
            _currentUser.value = null
            repository.syncManagerInstance?.setActiveRole(null, false)
            _userFeedbackMessage.value = "This staff role is not enabled in Version 1."
            return
        }
        val effectiveFinance = (role == UserRole.ADMINISTRATOR && hasFinancePermission)
        repository.syncManagerInstance?.setActiveRole(role, effectiveFinance)
        _currentUser.value = AuthUser(
            role = role,
            name = customName ?: role.defaultUsername,
            station = role.subtitle,
            hasExplicitFinanceAccess = effectiveFinance
        )
        dismissScanResult()
    }

    /**
     * Authenticates staff against the provisioned terminal credentials before opening a duty session.
     * Failed attempts leave the existing session unchanged.
     */
    fun authenticateAndLogin(
        context: Context,
        role: UserRole,
        pin: String,
        customName: String? = null,
        hasExplicitFinanceAccess: Boolean = false
    ): Boolean {
        if (role !in VERSION_ONE_ROLES) {
            _userFeedbackMessage.value = "This staff role is not enabled in Version 1."
            return false
        }
        if (!SecurityManager.isProvisioned(context)) {
            _userFeedbackMessage.value = "Login unavailable: this terminal has not been provisioned by an administrator."
            return false
        }
        if (!SecurityManager.verifyRolePin(context, role, pin)) {
            _userFeedbackMessage.value = "Login failed: incorrect PIN for ${role.subtitle}."
            return false
        }

        val resolvedName = when {
            !customName.isNullOrBlank() -> customName.trim()
            role == UserRole.ADMINISTRATOR -> SecurityManager.getAdminName(context)
            else -> role.defaultUsername
        }
        val effectiveFinance = (role == UserRole.ADMINISTRATOR && hasExplicitFinanceAccess)
        val user = AuthUser(
            role = role,
            name = resolvedName,
            station = role.subtitle,
            hasExplicitFinanceAccess = effectiveFinance
        )
        repository.syncManagerInstance?.setActiveRole(role, effectiveFinance)
        _currentUser.value = user
        SecurityManager.saveActiveSession(context, user)
        dismissScanResult()
        _userFeedbackMessage.value = null
        // A PIN-authenticated terminal must hydrate the latest roster and card snapshot.
        syncInBackground()
        return true
    }

    fun syncInBackground() {
        viewModelScope.launch {
            val attempt = runCatching { repository.syncWithCloud() }
            val result = attempt.getOrNull()
            if (result == null || result.isFailure) {
                publishStaffNotification(
                    category = "SYNC",
                    title = "Initial synchronization needs attention",
                    message = "This terminal could not complete its background synchronization. Records remain stored locally and will need another sync attempt.",
                    severity = StaffNotificationSeverity.WARNING,
                    recipientRoles = setOfNotNull(_currentUser.value?.role, UserRole.ADMINISTRATOR, UserRole.HEAD_TEACHER_MANAGEMENT)
                )
            }
        }
    }

    /**
     * Locks terminal session. Unlocks only after entering valid staff credentials.
     */
    fun lockSession() {
        _currentUser.value = null
        repository.syncManagerInstance?.setActiveRole(null, false)
        appContext?.let { SecurityManager.clearActiveSession(it) }

        // Clear transient identity and scan state from memory. Persistent school
        // records and pending offline events remain intact for safe later sync.
        _activeScanResult.value = null
        _currentScannedStudent.value = null
        _currentScannedCard.value = null
        _scanError.value = null
        _isScannerOpen.value = false
        _departmentScanResult.value = null
        _mealScanOutcome.value = null
        _isMealScannerOpen.value = false
        _selectedStudentId.value = null
        _userFeedbackMessage.value = null
        dismissScanResult()
    }

    var lockOnBackgroundEnabled = true

    fun lockSessionOnBackground() {
        if (lockOnBackgroundEnabled && _currentUser.value != null) {
            lockSession()
        }
    }

    fun logout() {
        lockSession()
        appContext?.let { ExportManager.clearPrivateExports(it) }
        // Revoke the remote Supabase session and its encrypted refresh token.
        viewModelScope.launch {
            runCatching {
                val authenticator = supabaseAuthenticator ?: appContext?.let {
                    SupabaseStaffAuthenticator(SupabaseClientFactory.getInstance(it))
                }
                authenticator?.signOut()
            }
            supabaseAuthenticator = null
        }
    }

    fun openScanner() {
        _scanError.value = null
        _isScannerOpen.value = true
    }

    fun closeScanner() {
        _isScannerOpen.value = false
    }

    fun handleBarcodeScan(rawCode: String, context: Context? = null) {
        if (!requirePermission(StaffPermission.VERIFY_GATE_ACCESS, "Gate verification scanning")) {
            _scanError.value = "Access Denied: Gate verification scanning requires Gate Staff authorization."
            return
        }
        viewModelScope.launch {
            _isScannerOpen.value = false
            var verifiedResult = repository.verifyStudentByQr(rawCode)
            // A valid card may reach a terminal before its local roster/card snapshot.
            // Refresh once online, then repeat the same fail-closed verifier.
            if (verifiedResult is StudentScanResult.StudentNotFound && syncInfo.value.isOnline) {
                val rosterRefresh = try {
                    repository.syncWithCloud()
                } catch (error: Exception) {
                    Result.failure(error)
                }
                if (rosterRefresh.isSuccess) {
                    verifiedResult = repository.verifyStudentByQr(rawCode)
                }
            }
            val scanResult = if (verifiedResult is StudentScanResult.Success) {
                val direction = _gateDirection.value.name
                verifiedResult.copy(
                    isApproved = false,
                    reason = "Identity and active card verified. Gate policy is pending school approval. No movement authorization was issued.",
                    isPolicyPending = true
                )
            } else {
                verifiedResult
            }
            _activeScanResult.value = scanResult

            when (scanResult) {
                is StudentScanResult.InvalidQr -> publishStaffNotification(
                    category = "SCANNER_SECURITY",
                    title = "Student ID could not be verified",
                    message = "A QR code failed verification at the gate. Do not allow movement based on this scan; follow the school's verification procedure.",
                    severity = StaffNotificationSeverity.CRITICAL,
                    recipientRoles = setOf(UserRole.GATE_STAFF, UserRole.ADMINISTRATOR, UserRole.HEAD_TEACHER_MANAGEMENT)
                )
                is StudentScanResult.StudentNotFound -> publishStaffNotification(
                    category = "SCANNER_ROSTER",
                    title = "Student card not found on this terminal",
                    message = "A scanned card did not match the local student and card records. Refresh the roster and verify the card with Administration.",
                    severity = StaffNotificationSeverity.WARNING,
                    recipientRoles = setOf(UserRole.GATE_STAFF, UserRole.ADMINISTRATOR, UserRole.HEAD_TEACHER_MANAGEMENT)
                )
                is StudentScanResult.CardInactive -> publishStaffNotification(
                    category = "SCANNER_SECURITY",
                    title = "Inactive student card presented",
                    message = "An inactive or replaced student card was presented at the gate. Review the card record before taking further action.",
                    severity = StaffNotificationSeverity.WARNING,
                    recipientRoles = setOf(UserRole.GATE_STAFF, UserRole.ADMINISTRATOR, UserRole.HEAD_TEACHER_MANAGEMENT)
                )
                is StudentScanResult.Success -> Unit
            }

            val guard = _currentUser.value?.name ?: "Security Guard"

            when (scanResult) {
                is StudentScanResult.Success -> {
                    val student = scanResult.student
                    val card = scanResult.card
                    _currentScannedStudent.value = student
                    _currentScannedCard.value = card
                    _scanError.value = null

                    // Record gate activity log
                    repository.logVerificationScan(
                        ScanLog(
                            studentId = student.id,
                            studentNumber = student.studentNumber,
                            studentName = student.fullName,
                            gradeClass = student.gradeClass,
                            cardId = card?.id,
                            cardIdentifier = card?.cardIdentifier ?: "CRD-UNKNOWN",
                            qrPayload = card?.qrPayload ?: rawCode,
                            decision = if (scanResult.isPolicyPending) GateVerificationDecision.POLICY_PENDING else if (scanResult.isApproved) GateVerificationDecision.APPROVED else GateVerificationDecision.NOT_APPROVED,
                            feeStatus = null,
                            cardStatus = card?.status ?: CardStatus.ACTIVE,
                            isDayScholar = student.isDayScholar,
                            isApproved = scanResult.isApproved,
                            reason = scanResult.reason,
                            isOfflineDecision = scanResult.isOfflineData,
                            dataSyncTimestampAtScan = scanResult.lastSyncTimestamp,
                            guardName = guard,
                            deviceIdentifier = _currentUser.value?.station ?: "GateTerminal",
                            gateLocation = _currentUser.value?.station ?: "Gate"
                        )
                    )

                    context?.let { ctx ->
                        if (scanResult.isPolicyPending) FeedbackHelper.playVerifiedSoundAndHaptic(ctx)
                        else FeedbackHelper.playFeedback(ctx, scanResult.isApproved)
                    }
                }

                is StudentScanResult.CardInactive -> {
                    val student = scanResult.student
                    val card = scanResult.card
                    _currentScannedStudent.value = student
                    _currentScannedCard.value = card
                    _scanError.value = "We could not find this student ID in the school's current records. The terminal refreshed its roster; ask Administration to check the card before proceeding."

                    // Record audit log for inactive card scan
                    repository.logVerificationScan(
                        ScanLog(
                            studentId = student.id,
                            studentNumber = student.studentNumber,
                            studentName = student.fullName,
                            gradeClass = student.gradeClass,
                            cardId = card.id,
                            cardIdentifier = card.cardIdentifier,
                            qrPayload = card.qrPayload,
                            decision = GateVerificationDecision.CARD_INACTIVE,
                            feeStatus = student.feesStatus,
                            cardStatus = scanResult.cardStatus,
                            isDayScholar = student.isDayScholar,
                            isApproved = false,
                            reason = scanResult.reason,
                            isOfflineDecision = scanResult.isOfflineData,
                            dataSyncTimestampAtScan = scanResult.lastSyncTimestamp,
                            guardName = guard,
                            deviceIdentifier = "GateTerminal-01",
                            gateLocation = "Gate 1 (Main Entrance)"
                        )
                    )

                    context?.let { ctx ->
                        FeedbackHelper.playDeniedSoundAndHaptic(ctx)
                    }
                }

                is StudentScanResult.StudentNotFound -> {
                    _currentScannedStudent.value = null
                    _currentScannedCard.value = null
                    _scanError.value = scanResult.reason

                    repository.logVerificationScan(
                        ScanLog(
                            studentId = null,
                            studentNumber = scanResult.parsedIdentifier,
                            studentName = "Unregistered (${scanResult.parsedIdentifier})",
                            gradeClass = "Unknown",
                            cardId = null,
                            cardIdentifier = null,
                            qrPayload = rawCode,
                            decision = GateVerificationDecision.STUDENT_NOT_FOUND,
                            feeStatus = null,
                            cardStatus = null,
                            isDayScholar = false,
                            isApproved = false,
                            reason = scanResult.reason,
                            isOfflineDecision = scanResult.isOfflineData,
                            dataSyncTimestampAtScan = scanResult.lastSyncTimestamp,
                            guardName = guard,
                            deviceIdentifier = "GateTerminal-01",
                            gateLocation = "Gate 1 (Main Entrance)"
                        )
                    )

                    context?.let { ctx ->
                        FeedbackHelper.playInvalidSoundAndHaptic(ctx)
                    }
                }

                is StudentScanResult.InvalidQr -> {
                    _currentScannedStudent.value = null
                    _currentScannedCard.value = null
                    _scanError.value = scanResult.errorReason

                    repository.logVerificationScan(
                        ScanLog(
                            studentId = null,
                            studentNumber = null,
                            studentName = "Corrupt / Invalid Badge",
                            gradeClass = "Unknown",
                            cardId = null,
                            cardIdentifier = null,
                            qrPayload = rawCode,
                            decision = GateVerificationDecision.INVALID_QR,
                            feeStatus = null,
                            cardStatus = null,
                            isDayScholar = false,
                            isApproved = false,
                            reason = scanResult.errorReason,
                            isOfflineDecision = !syncInfo.value.isOnline,
                            dataSyncTimestampAtScan = syncInfo.value.lastSyncTimestamp,
                            guardName = guard,
                            deviceIdentifier = "GateTerminal-01",
                            gateLocation = "Gate 1 (Main Entrance)"
                        )
                    )

                    context?.let { ctx ->
                        FeedbackHelper.playInvalidSoundAndHaptic(ctx)
                    }
                }
            }
        }
    }


    /**
     * Manual fallback for a missing or unreadable QR badge.
     * A roster match identifies the student only; it never verifies a credential or authorizes movement.
     */
    fun handleManualGateLookup(studentIdentifier: String, context: Context? = null) {
        if (!requirePermission(StaffPermission.VERIFY_GATE_ACCESS, "Manual gate identity lookup")) return
        viewModelScope.launch {
            val student = repository.getStudentById(studentIdentifier)
                ?: repository.getStudentByStudentNumber(studentIdentifier)
            if (student == null || student.isDeleted) {
                _userFeedbackMessage.value = "No active student record matched the manual lookup."
                return@launch
            }

            val offline = !syncInfo.value.isOnline
            val lastSync = syncInfo.value.lastSyncTimestamp
            val reason = "MANUAL_NAME_LOOKUP: QR badge unavailable or unreadable. Student matched against the local roster by name/number. No QR credential was verified and no gate movement authorization was issued."
            val result = StudentScanResult.Success(
                student = student,
                card = null,
                isApproved = false,
                reason = reason,
                isOfflineData = offline,
                lastSyncTimestamp = lastSync,
                isPolicyPending = true
            )
            _isScannerOpen.value = false
            _activeScanResult.value = result
            _currentScannedStudent.value = student
            _currentScannedCard.value = null
            _scanError.value = null

            repository.logVerificationScan(
                ScanLog(
                    studentId = student.id,
                    studentNumber = student.studentNumber,
                    studentName = student.fullName,
                    gradeClass = student.gradeClass,
                    cardId = null,
                    cardIdentifier = null,
                    qrPayload = "MANUAL_LOOKUP",
                    decision = GateVerificationDecision.POLICY_PENDING,
                    feeStatus = null,
                    cardStatus = null,
                    isDayScholar = student.isDayScholar,
                    isApproved = false,
                    reason = reason,
                    isOfflineDecision = offline,
                    dataSyncTimestampAtScan = lastSync,
                    guardName = _currentUser.value?.name ?: "Security Guard",
                    deviceIdentifier = _currentUser.value?.station ?: "GateTerminal",
                    gateLocation = _currentUser.value?.station ?: "Gate"
                )
            )
            _userFeedbackMessage.value = "Student identity found through manual roster lookup. No gate movement was authorized."
            context?.let { FeedbackHelper.playVerifiedSoundAndHaptic(it) }
        }
    }

    fun dismissScanResult() {
        _currentScannedStudent.value = null
        _currentScannedCard.value = null
        _activeScanResult.value = null
        _scanError.value = null
        _isScannerOpen.value = false
    }

    fun triggerCloudSync() {
        viewModelScope.launch {
            val result = repository.syncWithCloud()
            if (result.isSuccess) {
                val summary = result.getOrThrow()
                _userFeedbackMessage.value = "Synced with central server! ${summary.logsUploaded} logs uploaded, ${summary.studentsUpdated} records updated."
                if (summary.logsUploaded > 0 || summary.studentsUpdated > 0) {
                    publishStaffNotification(
                        category = "SYNC",
                        title = "School data synchronized",
                        message = "${summary.logsUploaded} event(s) uploaded and ${summary.studentsUpdated} student record(s) updated.",
                        severity = StaffNotificationSeverity.INFO,
                        recipientRoles = setOfNotNull(_currentUser.value?.role, UserRole.ADMINISTRATOR, UserRole.HEAD_TEACHER_MANAGEMENT)
                    )
                }
            } else {
                val detail = result.exceptionOrNull()?.localizedMessage ?: "Check the internet connection and try again."
                _userFeedbackMessage.value = "Sync failed: $detail"
                publishStaffNotification(
                    category = "SYNC",
                    title = "Synchronization needs attention",
                    message = "This terminal could not synchronize with the school server. Pending records remain saved on this device. $detail",
                    severity = StaffNotificationSeverity.WARNING,
                    recipientRoles = setOfNotNull(_currentUser.value?.role, UserRole.ADMINISTRATOR, UserRole.HEAD_TEACHER_MANAGEMENT)
                )
            }
        }
    }

    fun toggleNetworkOnline(isOnline: Boolean) {
        repository.setNetworkOnline(isOnline)
        if (isOnline) {
            _userFeedbackMessage.value = "Network connected. Synchronizing with the school database…"
            triggerCloudSync()
        } else {
            _userFeedbackMessage.value = "Offline mode enabled. Verification continues using the local cache."
        }
    }

    fun setSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun setFeeFilter(filter: FeeFilter) {
        _feeFilter.value = filter
    }

    fun selectStudentForDetail(studentId: String?) {
        _selectedStudentId.value = studentId
    }

    fun requirePermission(permission: StaffPermission, actionName: String): Boolean {
        val user = _currentUser.value
        if (user == null) {
            _userFeedbackMessage.value = "Access Denied: Unauthenticated session. Please authenticate first."
            return false
        }
        if (!user.hasPermission(permission)) {
            val roleMsg = when (permission) {
                StaffPermission.MANAGE_FEES -> "Access Denied: $actionName requires explicit finance authorization on an Admin account."
                StaffPermission.MANAGE_STUDENTS -> "Access Denied: $actionName requires Administrator privileges."
                StaffPermission.VERIFY_GATE_ACCESS -> "Access Denied: $actionName requires Gate Staff authorization."
                StaffPermission.SERVE_MEALS -> "Access Denied: $actionName requires Meal-Serving Staff authorization."
                StaffPermission.EXAM_CLEARANCE -> "Access Denied: $actionName requires Examination Staff authorization."
                StaffPermission.SYSTEM_CONFIGURATION -> "Access Denied: $actionName requires Administrator privileges."
                else -> "Access Denied: Insufficient staff permissions for $actionName."
            }
            _userFeedbackMessage.value = roleMsg
            return false
        }
        return true
    }

    fun requireAdminRole(actionName: String): Boolean {
        return requirePermission(StaffPermission.MANAGE_STUDENTS, actionName)
    }

    fun requireFinanceRole(actionName: String): Boolean {
        return requirePermission(StaffPermission.MANAGE_FEES, actionName)
    }

    fun refreshMealEligibility() {
        val role = _currentUser.value?.role
        if (role != UserRole.ADMINISTRATOR && role != UserRole.MEAL_SERVING_STAFF) {
            _userFeedbackMessage.value = "Only Administrators and Meal Staff can view meal eligibility."
            return
        }
        viewModelScope.launch {
            val result = repository.refreshMealEligibility()
            _userFeedbackMessage.value = if (result.isSuccess) {
                "Meal eligibility refreshed from the school server."
            } else {
                "Could not refresh meal eligibility: ${result.exceptionOrNull()?.message ?: "connection error"}"
            }
        }
    }

    fun setMealEligibility(studentIds: List<String>, mealType: String, eligible: Boolean) {
        if (_currentUser.value?.role != UserRole.ADMINISTRATOR) {
            _userFeedbackMessage.value = "Only the Administrator can change meal eligibility."
            return
        }
        if (studentIds.isEmpty()) {
            _userFeedbackMessage.value = "Select at least one student."
            return
        }
        if (mealType !in setOf("LUNCH", "DINNER")) {
            _userFeedbackMessage.value = "V1 supports Lunch and Dinner only."
            return
        }
        viewModelScope.launch {
            val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
            val result = repository.setMealEligibility(studentIds, mealType, eligible, today, null)
            _userFeedbackMessage.value = if (result.isSuccess) {
                val action = if (eligible) "granted" else "revoked"
                "$action $mealType eligibility for ${studentIds.size} selected student(s)."
            } else {
                "Meal eligibility was not changed: ${result.exceptionOrNull()?.message ?: "server error"}"
            }
        }
    }

    fun updateFeeStatus(studentId: String, newStatus: FeeStatus, outstandingAmount: Double = 0.0) {
        if (!requireFinanceRole("Modifying student fee status")) return
        viewModelScope.launch {
            val result = repository.updateFeeStatus(studentId, newStatus, outstandingAmount)
            if (result.isSuccess) {
                val student = repository.getStudentById(studentId) ?: repository.getStudentByStudentNumber(studentId)
                val statusText = if (newStatus == FeeStatus.CLEARED) "CLEARED" else "OUTSTANDING"

                val roomRepo = repository as? com.example.data.RoomStudentRepository
                if (roomRepo != null) {
                    val cloudResult = roomRepo.syncFeeStatusToCloud(studentId, newStatus, outstandingAmount)
                    _userFeedbackMessage.value = if (cloudResult.isSuccess) {
                        "Fees for ${student?.fullName ?: studentId} marked $statusText and synced to cloud."
                    } else {
                        "Fees for ${student?.fullName ?: studentId} saved locally ($statusText). Cloud sync pending."
                    }
                } else {
                    _userFeedbackMessage.value = "Fees for ${student?.fullName ?: studentId} marked $statusText. Gate scanner updated immediately!"
                }

                if (_currentScannedStudent.value?.id.equals(studentId, ignoreCase = true) ||
                    _currentScannedStudent.value?.studentNumber.equals(studentId, ignoreCase = true)
                ) {
                    _currentScannedStudent.value = student
                }
            } else {
                _userFeedbackMessage.value = "Failed to update fees status."
            }
        }
    }

    fun decideStudentRegistration(
        studentId: String,
        decision: String,
        reason: String? = null
    ) {
        if (!requireAdminRole("Approving or rejecting student registrations")) return
        viewModelScope.launch {
            val result = repository.decideStudentRegistration(studentId, decision, reason)
            _userFeedbackMessage.value = if (result.isSuccess) {
                if (decision == "APPROVE") {
                    "Student registration approved. Sync other devices to refresh their offline roster."
                } else {
                    "Student registration rejected. The student remains blocked from cards, gate admission and meals."
                }
            } else {
                "Registration decision was not applied: ${result.exceptionOrNull()?.localizedMessage ?: "Server confirmation failed"}"
            }
        }
    }

    fun registerNewStudent(student: Student, onComplete: (Boolean, String) -> Unit = { _, _ -> }) {
        val role = _currentUser.value?.role
        if (role != UserRole.ADMINISTRATOR && role != UserRole.HEAD_TEACHER_MANAGEMENT) {
            onComplete(false, "Access Denied: Admin or Head Teacher role required.")
            return
        }
        // Student-registration approval was removed from V1. Admin and Head Teacher
        // registrations follow the same active-record workflow.
        val submittedStudent = student.copy(registrationStatus = "APPROVED")
        viewModelScope.launch {
            try {
                val result = repository.addStudent(submittedStudent)
                if (result.isFailure) {
                    val msg = result.exceptionOrNull()?.localizedMessage ?: "Failed to save the student record."
                    _userFeedbackMessage.value = msg
                    onComplete(false, msg)
                    return@launch
                }

                // A local Room commit is not proof of cloud synchronization.
                // Preserve the queued write if the network or backend is unavailable.
                val syncResult = try {
                    repository.syncWithCloud()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Result.failure(error)
                }

                val activeCard = if (role == UserRole.ADMINISTRATOR) {
                    runCatching { repository.getActiveCardForStudent(submittedStudent.id) }.getOrNull()
                } else {
                    null
                }
                val cardNotice = if (activeCard == null) {
                    " No ID card was issued. Complete issuer enrollment on an authorized leadership device, then select Issue ID Card in this student profile before printing."
                } else {
                    " A signed V2 ID card has been issued and is ready for print verification."
                }
                val msg = if (syncResult.isSuccess) {
                    if (role == UserRole.HEAD_TEACHER_MANAGEMENT) {
                        "Student ${submittedStudent.fullName} (${submittedStudent.studentNumber}) was submitted for Admin approval. Card issuance is locked until approval."
                    } else {
                        "Student ${submittedStudent.fullName} (${submittedStudent.studentNumber}) was saved and synchronized." + cardNotice
                    }
                } else {
                    val detail = syncResult.exceptionOrNull()?.localizedMessage
                        ?.takeIf { it.isNotBlank() }
                    buildString {
                        if (role == UserRole.HEAD_TEACHER_MANAGEMENT) {
                            append("Student ${submittedStudent.fullName} (${submittedStudent.studentNumber}) was saved on this device; submission to Admin is pending cloud synchronization. Card issuance is locked until approval.")
                        } else {
                            append("Student ${submittedStudent.fullName} (${submittedStudent.studentNumber}) was saved on this device; cloud synchronization is pending.")
                            append(cardNotice)
                        }
                        if (detail != null) append(" Details: ").append(detail)
                    }
                }
                _userFeedbackMessage.value = msg
                onComplete(true, msg)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val msg = "Student registration failed safely: ${error.localizedMessage ?: error.javaClass.simpleName}. No success was reported."
                _userFeedbackMessage.value = msg
                onComplete(false, msg)
            }
        }
    }

    /** Admin-only atomic bulk registration. Card issuance remains a separate explicit action. */
    fun registerStudentsBulk(students: List<Student>, onComplete: (Boolean, String) -> Unit = { _, _ -> }) {
        if (_currentUser.value?.role != UserRole.ADMINISTRATOR) {
            onComplete(false, "Only an Administrator can bulk-register students.")
            return
        }
        if (students.isEmpty()) {
            onComplete(false, "The import contains no valid student records.")
            return
        }
        val numbers = students.map { it.studentNumber.trim().uppercase() }
        if (numbers.any { it.isBlank() } || numbers.size != numbers.toSet().size) {
            onComplete(false, "The import contains missing or duplicate admission numbers. Correct the file and preview it again.")
            return
        }
        if (students.any { it.classId.isNullOrBlank() || it.streamId.isNullOrBlank() }) {
            onComplete(false, "Every imported student must have a valid class and stream selection.")
            return
        }
        viewModelScope.launch {
            val saved = repository.addStudents(students.map { it.copy(registrationStatus = "APPROVED") })
            if (saved.isFailure) {
                val message = saved.exceptionOrNull()?.localizedMessage ?: "The student batch could not be saved."
                _userFeedbackMessage.value = "No students were imported: $message"
                onComplete(false, message)
                return@launch
            }
            val sync = try { repository.syncWithCloud() } catch (error: Exception) { Result.failure(error) }
            if (sync.isSuccess) {
                val message = "${students.size} students were registered and synchronized. ID cards were not issued; issue cards separately after reviewing the roster."
                _userFeedbackMessage.value = message
                onComplete(true, message)
            } else {
                val message = "${students.size} students were saved on this device. Cloud synchronization is pending; sync again before using another terminal."
                _userFeedbackMessage.value = message
                onComplete(true, message)
            }
        }
    }

    fun updateStudentDetails(student: Student, onComplete: (Boolean, String) -> Unit = { _, _ -> }) {
        val role = _currentUser.value?.role
        if (role != UserRole.ADMINISTRATOR && role != UserRole.HEAD_TEACHER_MANAGEMENT) {
            onComplete(false, "Access Denied: Admin or Head Teacher role required.")
            return
        }
        viewModelScope.launch {
            try {
                val result = repository.updateStudent(student)
                if (result.isSuccess) {
                    _userFeedbackMessage.value = "Updated details for ${student.fullName}."
                    if (_currentScannedStudent.value?.id.equals(student.id, ignoreCase = true) ||
                        _currentScannedStudent.value?.studentNumber.equals(student.studentNumber, ignoreCase = true)
                    ) {
                        _currentScannedStudent.value = student
                    }
                    onComplete(true, "Student updated successfully")
                } else {
                    val msg = result.exceptionOrNull()?.localizedMessage ?: "Failed to update student."
                    _userFeedbackMessage.value = msg
                    onComplete(false, msg)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val msg = "Student update failed safely: ${error.localizedMessage ?: error.javaClass.simpleName}. The record was not reported as updated."
                _userFeedbackMessage.value = msg
                onComplete(false, msg)
            }
        }
    }

    fun deleteStudentRecord(studentId: String) {
        if (!requireAdminRole("Deleting student records")) return
        viewModelScope.launch {
            val student = repository.getStudentById(studentId) ?: repository.getStudentByStudentNumber(studentId)
            repository.deleteStudent(studentId)
            _userFeedbackMessage.value = "Removed student ${student?.fullName ?: studentId}."
            if (_selectedStudentId.value.equals(studentId, ignoreCase = true)) {
                _selectedStudentId.value = null
            }
        }
    }

    // Card Lifecycle Actions
    fun reportCardLost(studentId: String, cardId: String, reason: String = "Reported lost by student/guardian") {
        if (!requireAdminRole("Reporting or updating card status")) return
        viewModelScope.launch {
            val result = repository.reportCardLost(studentId, cardId, reason)
            if (result.isSuccess) {
                val card = result.getOrThrow()
                _userFeedbackMessage.value = "Card ${card.cardIdentifier} marked LOST. Gate scanners will immediately deny entry with this card."
            } else {
                _userFeedbackMessage.value = "Failed to report card lost: ${result.exceptionOrNull()?.message}"
            }
        }
    }

    fun issueReplacementCard(studentId: String, oldCardId: String, reason: String = "Lost card replacement") {
        if (!requireAdminRole("Issuing replacement cards")) return
        viewModelScope.launch {
            val result = repository.issueReplacementCard(studentId, oldCardId, reason)
            if (result.isSuccess) {
                val newCard = result.getOrThrow()
                _userFeedbackMessage.value = "New Card ${newCard.cardIdentifier} issued & activated! Previous card was deactivated."
            } else {
                _userFeedbackMessage.value = "Failed to issue replacement card: ${result.exceptionOrNull()?.message}"
            }
        }
    }

    fun deactivateCard(studentId: String, cardId: String, reason: String = "Deactivated by Administrator") {
        if (!requireAdminRole("Deactivating student cards")) return
        viewModelScope.launch {
            val result = repository.deactivateCard(studentId, cardId, reason)
            if (result.isSuccess) {
                _userFeedbackMessage.value = "Card has been deactivated. Entry with this badge is now blocked."
            } else {
                _userFeedbackMessage.value = "Failed to deactivate card: ${result.exceptionOrNull()?.message}"
            }
        }
    }

    fun issueNewActiveCard(studentId: String, reason: String = "Manual card issuance") {
        if (!requireAdminRole("Issuing new student cards")) return
        viewModelScope.launch {
            val result = repository.issueCard(studentId, null, reason)
            if (result.isSuccess) {
                val card = result.getOrThrow()
                _userFeedbackMessage.value = "New active Card ${card.cardIdentifier} issued!"
            } else {
                _userFeedbackMessage.value = "Failed to issue card: ${result.exceptionOrNull()?.message}"
            }
        }
    }

    /**
     * Supervisor PINs cannot override the school's unconfigured gate policy.
     * This remains disabled until LTC formally approves a gate movement policy.
     */
    fun authorizeEmergencyOverride(
        studentId: String,
        supervisorName: String,
        overridePin: String,
        reason: String,
        context: Context,
        onResult: (Boolean, String) -> Unit = { _, _ -> }
    ) {
        val message = "Gate policy is pending school approval. Supervisor overrides are disabled; no movement authorization can be issued."
        _userFeedbackMessage.value = message
        onResult(false, message)
    }

    fun issueExeatPass(pass: ExeatPass) {
        if (!requirePermission(StaffPermission.MANAGE_STUDENTS, "Issuing exeat passes")) return
        viewModelScope.launch {
            val result = repository.issueExeatPass(pass)
            if (result.isSuccess) {
                _userFeedbackMessage.value = "Exeat Pass ${pass.passNumber} issued for ${pass.studentName}."
            } else {
                _userFeedbackMessage.value = "Failed to issue exeat pass: ${result.exceptionOrNull()?.message}"
            }
        }
    }

    fun markExeatUsed(passId: String) {
        if (!requirePermission(StaffPermission.VERIFY_GATE_ACCESS, "Processing exeat gate exit")) return
        viewModelScope.launch {
            val result = repository.markExeatPassUsed(passId)
            if (result.isSuccess) {
                _userFeedbackMessage.value = "Exeat Pass marked as USED. Gate exit recorded."
            }
        }
    }

    fun sendCustomGuardianAlert(studentName: String, guardianPhone: String, message: String): Boolean {
        if (!requirePermission(StaffPermission.MANAGE_STUDENTS, "Preparing guardian WhatsApp messages")) return false
        // This only authorizes the UI to open WhatsApp with a prefilled message.
        // It does not send the message or prove delivery.
        _userFeedbackMessage.value =
            "WhatsApp message prepared for $guardianPhone. Review it in WhatsApp and tap Send; LTC cannot confirm delivery."
        return true
    }

    fun exportGateLogsCsv(context: Context) {
        if (!requirePermission(StaffPermission.EXPORT_DATA, "Exporting gate logs")) return
        val logs = scanLogs.value
        if (logs.isEmpty()) {
            _userFeedbackMessage.value = "No gate scan records to export."
            return
        }
        val csv = ExportUtils.generateGateLogsCsv(logs)
        ExportUtils.shareData(
            context = context,
            content = csv,
            subject = "LTC Gate Verification Logs (CSV)",
            isCsv = true
        )
        _userFeedbackMessage.value = "Exported ${logs.size} log records to CSV share sheet."
    }

    fun exportAttendanceSummaryReport(context: Context) {
        if (!requirePermission(StaffPermission.EXPORT_DATA, "Exporting attendance summary")) return
        val report = ExportUtils.generateAttendanceSummaryReport(
            allStudents = allStudents.value,
            scanLogs = scanLogs.value
        )
        ExportUtils.shareData(
            context = context,
            content = report,
            subject = "LTC Gate Attendance Summary Report",
            isCsv = false
        )
        _userFeedbackMessage.value = "Gate Attendance Summary Report opened in share sheet."
    }

    // ==========================================
    // MEALS MASTER ACTIONS
    // ==========================================
    fun selectMealType(mealType: MealType) {
        if (!mealType.isEnabledForServing) {
            _userFeedbackMessage.value = "${mealType.label} is disabled. Only lunch and supper are available."
            return
        }
        _activeMealType.value = mealType
    }

    fun setActiveMealType(mealType: MealType) {
        selectMealType(mealType)
    }

    fun openMealScanner() {
        _isMealScannerOpen.value = true
    }

    fun closeMealScanner() {
        _isMealScannerOpen.value = false
    }

    fun dismissMealScanOutcome() {
        _mealScanOutcome.value = null
    }

    fun dismissMealOutcome() {
        dismissMealScanOutcome()
    }

    private fun canResolveRejectedMeals(user: AuthUser?): Boolean =
        user?.role in setOf(UserRole.ADMINISTRATOR, UserRole.HEAD_TEACHER_MANAGEMENT)

    fun acknowledgeRejectedMeal(mealId: String) {
        val actor = _currentUser.value
        if (!canResolveRejectedMeals(actor)) {
            _userFeedbackMessage.value = "Only the Administrator or Head Teacher can resolve rejected meal records."
            return
        }
        val db = repository.database
        if (db == null) {
            _userFeedbackMessage.value = "Meal reconciliation is unavailable in this repository."
            return
        }
        viewModelScope.launch {
            val rejected = db.mealRecordDao().getRejectedById(mealId)
            if (rejected == null) {
                _userFeedbackMessage.value = "This meal is no longer awaiting rejected-meal review."
                return@launch
            }
            val receiptId = rejected.rejectionReceiptId
            if (receiptId.isNullOrBlank()) {
                _userFeedbackMessage.value = "This rejected meal has no server receipt ID. It cannot be resolved safely."
                return@launch
            }
            val resolutionReason = "Administrator or Head Teacher acknowledged the server rejection and voided the meal."
            val serverAudit = repository.syncManagerInstance?.resolveRejectedMeal(
                rejected, null, "ACKNOWLEDGE_VOID", resolutionReason,
                rejectedMealResolutionRequestId(rejected, "ACKNOWLEDGE_VOID", resolutionReason, receiptId = receiptId),
                receiptId
            ) ?: Result.failure(IllegalStateException("Server reconciliation is unavailable."))
            if (serverAudit.isFailure) {
                _userFeedbackMessage.value = "Could not record the resolution on the server. No local change was made: ${serverAudit.exceptionOrNull()?.message ?: "unknown error"}"
                return@launch
            }
            val serverEventId = serverAudit.getOrThrow()
            val changed = db.withTransaction {
                val count = db.mealRecordDao().acknowledgeRejectedMeal(mealId)
                if (count == 1) {
                    db.mealResolutionAuditDao().insert(
                        MealResolutionAuditEntity(
                            id = serverEventId,
                            mealRecordId = mealId,
                            action = "ACKNOWLEDGED_VOID",
                            actorName = actor!!.name,
                            actorRole = actor!!.role.name,
                            occurredAt = System.currentTimeMillis(),
                            rejectionReceiptId = receiptId
                        )
                    )
                }
                count
            }
            _userFeedbackMessage.value = if (changed == 1) {
                "Rejected meal acknowledged and voided. The action was recorded."
            } else {
                "The server recorded this resolution, but the local meal was not updated by this attempt. Inspect the meal state before taking further action."
            }
            repository.syncManagerInstance?.notifyLocalLogAdded()
        }
    }

    fun correctAndRequeueRejectedMeal(
        mealId: String,
        correctedStudentNumber: String,
        correctedMealType: String,
        correctedMealDate: String,
        correctionNote: String
    ) {
        val actor = _currentUser.value
        if (!canResolveRejectedMeals(actor)) {
            _userFeedbackMessage.value = "Only the Administrator or Head Teacher can resolve rejected meal records."
            return
        }
        val db = repository.database
        if (db == null) {
            _userFeedbackMessage.value = "Meal reconciliation is unavailable in this repository."
            return
        }
        val date = correctedMealDate.trim()
        if (!date.matches(Regex("\\d{4}-\\d{2}-\\d{2}")) ||
            correctedMealType !in setOf("LUNCH", "DINNER") ||
            correctionNote.trim().length < 5
        ) {
            _userFeedbackMessage.value = "Enter a valid YYYY-MM-DD date, Lunch or Supper, and a correction note."
            return
        }
        viewModelScope.launch {
            val student = repository.getStudentByStudentNumber(correctedStudentNumber.trim().uppercase())
            if (student == null) {
                _userFeedbackMessage.value = "The corrected student number was not found in this device's roster."
                return@launch
            }
            val summary = "Student=${student.studentNumber}; meal=$correctedMealType; date=$date; note=${correctionNote.trim()}"
            val rejected = db.mealRecordDao().getRejectedById(mealId)
            if (rejected == null) {
                _userFeedbackMessage.value = "This meal is no longer awaiting rejected-meal review."
                return@launch
            }
            val receiptId = rejected.rejectionReceiptId
            if (receiptId.isNullOrBlank()) {
                _userFeedbackMessage.value = "This rejected meal has no server receipt ID. It cannot be corrected safely."
                return@launch
            }
            // A corrected submission is a new event. Reusing the rejected event ID
            // would collide with its immutable server rejection receipt.
            val correctedEventId = UUID.nameUUIDFromBytes(
                listOf(
                    "scholink-requeue", rejected.id, receiptId, student.id,
                    student.studentNumber, student.fullName, student.gradeClass,
                    correctedMealType, date, summary.take(500)
                ).joinToString("\u001f")
                    .toByteArray(Charsets.UTF_8)
            ).toString()
            val correctedSnapshot = rejected.copy(
                id = correctedEventId,
                studentId = student.id, studentNumber = student.studentNumber,
                studentName = student.fullName, gradeClass = student.gradeClass,
                mealType = correctedMealType, mealDate = date, notes = summary.take(500),
                isSyncedToCloud = false, syncConflict = false, syncStatus = "PENDING",
                syncError = null, retryCount = 0, nextRetryAt = null, needsAttention = false,
                rejectionReceiptId = null
            )
            val localDuplicate = db.mealRecordDao().findServingExcludingId(
                student.id, correctedMealType, date, rejected.id
            )
            if (localDuplicate != null) {
                _userFeedbackMessage.value = "A meal record already exists locally for this student, meal type and date. Resolve that conflict before re-queuing."
                return@launch
            }
            val serverAudit = repository.syncManagerInstance?.resolveRejectedMeal(
                rejected, correctedSnapshot, "CORRECT_AND_REQUEUE", correctionNote.trim(),
                rejectedMealResolutionRequestId(rejected, "CORRECT_AND_REQUEUE", correctionNote.trim(), correctedSnapshot, receiptId),
                receiptId
            ) ?: Result.failure(IllegalStateException("Server reconciliation is unavailable."))
            if (serverAudit.isFailure) {
                _userFeedbackMessage.value = "Could not record the correction on the server. No local change was made: ${serverAudit.exceptionOrNull()?.message ?: "unknown error"}"
                return@launch
            }
            val serverEventId = serverAudit.getOrThrow()
            val changed = db.withTransaction {
                val count = db.mealRecordDao().correctAndRequeueRejectedMeal(
                    id = mealId,
                    newId = correctedEventId,
                    studentId = student.id,
                    studentNumber = student.studentNumber,
                    studentName = student.fullName,
                    gradeClass = student.gradeClass,
                    mealType = correctedMealType,
                    mealDate = date,
                    notes = summary.take(500)
                )
                if (count == 1) {
                    db.mealResolutionAuditDao().insert(
                        MealResolutionAuditEntity(
                            id = serverEventId,
                            mealRecordId = mealId,
                            action = "CORRECTED_AND_REQUEUED",
                            actorName = actor!!.name,
                            actorRole = actor!!.role.name,
                            occurredAt = System.currentTimeMillis(),
                            correctionSummary = summary.take(500),
                            rejectionReceiptId = receiptId,
                            resolvedMealRecordId = correctedEventId
                        )
                    )
                }
                count
            }
            _userFeedbackMessage.value = if (changed == 1) {
                "Meal corrected and queued for server revalidation. The action was recorded."
            } else {
                "The server recorded this correction, but the local meal was not updated by this attempt. Inspect the meal state before taking further action."
            }
            repository.syncManagerInstance?.notifyLocalLogAdded()
        }
    }

    fun verifyAndServeMeal(rawCode: String, context: Context? = null) {
        _isMealScannerOpen.value = false
        val user = _currentUser.value
        if (user == null || !user.hasPermission(StaffPermission.SERVE_MEALS)) {
            _userFeedbackMessage.value = "Access Denied: Unauthenticated session. Meal Staff authorization is required."
            _mealScanOutcome.value = MealVerificationResult.StudentNotFound(rawCode)
            FeedbackHelper.playDeniedSoundAndHaptic(context)
            return
        }

        // Refresh server-confirmed entitlement immediately before an online serving
        // decision. Offline scans may use only a recent Room snapshot; the server still
        // revalidates every queued meal record when synchronization resumes.
        if (repository.database != null && repository.syncManagerInstance != null) {
            viewModelScope.launch {
                if (syncInfo.value.isOnline) {
                    val refreshed = repository.refreshMealEligibility()
                    if (refreshed.isFailure) {
                        // Discard stale authorization data; the shared verifier will fail closed.
                        repository.database?.mealEligibilityDao()?.clearAll()
                        _scanError.value = "Meal eligibility could not be refreshed. No serving can be authorized."
                    }
                }
                _selectedDepartment.value = ScanDepartment.MEALS
                scanUnifiedQr(rawCode, context)
            }
            return
        }

        // Demo/test repositories must not bypass the same policy boundary.
        viewModelScope.launch {
            when (val verification = repository.verifyStudentByQr(rawCode)) {
                is StudentScanResult.Success -> {
                    _mealScanOutcome.value = MealVerificationResult.PolicyPending(
                        verification.student,
                        "Meal policy is not approved/configured. No meal was recorded. Follow the school's approved manual procedure."
                    )
                    _userFeedbackMessage.value =
                        "Student identity found. Meal eligibility remains pending school policy; no serving was recorded."
                    FeedbackHelper.playVerifiedSoundAndHaptic(context)
                }
                else -> {
                    _mealScanOutcome.value = MealVerificationResult.StudentNotFound(rawCode)
                    FeedbackHelper.playDeniedSoundAndHaptic(context)
                }
            }
        }
    }

    // ==========================================
    // REQUIREMENTS MASTER ACTIONS
    // ==========================================
    fun openRequirementScanner() {
        _isRequirementScannerOpen.value = true
    }

    fun closeRequirementScanner() {
        _isRequirementScannerOpen.value = false
    }

    fun setRequirementsSearchQuery(query: String) {
        _requirementsSearchQuery.value = query
    }

    fun selectRequirementStudent(studentId: String?) {
        _scannedRequirementStudentId.value = studentId
    }

    fun handleRequirementBarcodeScan(rawCode: String) {
        if (!requirePermission(StaffPermission.EXAM_CLEARANCE, "Scanning requirements QR")) return
        _isRequirementScannerOpen.value = false
        viewModelScope.launch {
            // Do not block the UI thread while checking the card, and never trust
            // a signature alone: the repository also checks dates and lifecycle state.
            val student = (repository.verifyStudentByQr(rawCode)
                as? StudentScanResult.Success)?.student
            if (student != null) {
                _scannedRequirementStudentId.value = student.id
                _requirementsSearchQuery.value = student.studentNumber
                _userFeedbackMessage.value = "Pulled up requirements record for ${student.fullName}."
            } else {
                _userFeedbackMessage.value = "We could not find this student in the current school records. Please ask Administration to check the card."
            }
        }
    }

    fun toggleRequirementItem(studentId: String, itemKey: String) {
        if (!requirePermission(StaffPermission.EXAM_CLEARANCE, "Modifying requirement checklist")) return
        val current = requirementsList.value.find { it.studentId == studentId } ?: return
        val updated = when (itemKey) {
            "uniform" -> current.copy(uniformComplete = !current.uniformComplete, updatedAt = System.currentTimeMillis())
            "sports" -> current.copy(sportsKitComplete = !current.sportsKitComplete, updatedAt = System.currentTimeMillis())
            "textbooks" -> current.copy(textbooksSubmitted = !current.textbooksSubmitted, updatedAt = System.currentTimeMillis())
            "medical" -> current.copy(medicalFormSigned = !current.medicalFormSigned, updatedAt = System.currentTimeMillis())
            "idCard" -> current.copy(schoolIdIssued = !current.schoolIdIssued, updatedAt = System.currentTimeMillis())
            "rules" -> current.copy(rulesAgreementSigned = !current.rulesAgreementSigned, updatedAt = System.currentTimeMillis())
            "busPass" -> current.copy(busPassCleared = !current.busPassCleared, updatedAt = System.currentTimeMillis())
            else -> current
        }
        _requirementsOverrides.value = _requirementsOverrides.value + (studentId to updated)
    }

    fun updateRequirementNotes(studentId: String, notes: String) {
        if (!requirePermission(StaffPermission.EXAM_CLEARANCE, "Updating requirement notes")) return
        val current = requirementsList.value.find { it.studentId == studentId } ?: return
        val updated = current.copy(notes = notes, updatedAt = System.currentTimeMillis())
        _requirementsOverrides.value = _requirementsOverrides.value + (studentId to updated)
    }

    // ==========================================
    // MULTI-FORMAT EXPORT DISPATCHER (Excel, Word, CSV, Text)
    // ==========================================
    fun exportDataset(datasetType: String, format: ExportFormat, context: Context) {
        exportDataset(context, datasetType, format)
    }

    fun exportDataset(context: Context, datasetType: String, format: ExportFormat) {
        if (!requirePermission(StaffPermission.EXPORT_DATA, "Exporting dataset ($datasetType)")) return
        when (datasetType.uppercase()) {
            "STUDENTS" -> {
                val list = allStudents.value
                val content = ExportManager.generateStudentsExport(list, format)
                ExportManager.downloadAndShare(
                    context = context,
                    content = content,
                    baseFileName = "LTC_Student_Registry",
                    format = format,
                    subject = "Lira Town College (LTC) - Student Registry Directory"
                )
                _userFeedbackMessage.value = "Exported ${list.size} student records as ${format.label}."
            }
            "GATE_LOGS" -> {
                val logs = scanLogs.value
                val content = ExportManager.generateGateLogsExport(logs, format)
                ExportManager.downloadAndShare(
                    context = context,
                    content = content,
                    baseFileName = "LTC_Gate_Verification_Logs",
                    format = format,
                    subject = "Lira Town College (LTC) - Gate Verification Logs"
                )
                _userFeedbackMessage.value = "Exported ${logs.size} gate logs as ${format.label}."
            }
            "MEALS" -> {
                val meals = mealRecords.value
                val content = ExportManager.generateMealsExport(meals, format)
                ExportManager.downloadAndShare(
                    context = context,
                    content = content,
                    baseFileName = "LTC_Dining_Hall_Logs",
                    format = format,
                    subject = "Lira Town College (LTC) - Dining Hall Access Log"
                )
                _userFeedbackMessage.value = "Exported ${meals.size} meal serving logs as ${format.label}."
            }
            "REQUIREMENTS" -> {
                val reqs = requirementsList.value
                val content = ExportManager.generateRequirementsExport(reqs, format)
                ExportManager.downloadAndShare(
                    context = context,
                    content = content,
                    baseFileName = "LTC_Requirements_Clearance",
                    format = format,
                    subject = "Lira Town College (LTC) - Requirements Compliance Report"
                )
                _userFeedbackMessage.value = "Exported ${reqs.size} requirements records as ${format.label}."
            }
        }
    }

    private fun createInitialSampleMeals(): List<MealRecord> {
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val now = System.currentTimeMillis()
        return listOf(
            MealRecord(
                studentId = "stu-001",
                studentNumber = "OAK-2026-0001",
                studentName = "Kato Alex",
                gradeClass = "Senior 3-A",
                mealType = MealType.LUNCH,
                mealDate = today,
                timestamp = now - (18 * 60 * 1000),
                serverName = "Chef Jackson Omondi",
                status = MealServingStatus.SERVED
            ),
            MealRecord(
                studentId = "stu-002",
                studentNumber = "OAK-2026-0002",
                studentName = "Nalwadda Grace",
                gradeClass = "Senior 4-B",
                mealType = MealType.LUNCH,
                mealDate = today,
                timestamp = now - (32 * 60 * 1000),
                serverName = "Chef Jackson Omondi",
                status = MealServingStatus.SERVED
            ),
            MealRecord(
                studentId = "stu-004",
                studentNumber = "OAK-2026-0004",
                studentName = "Mukasa David",
                gradeClass = "Senior 1-A",
                mealType = MealType.BREAKFAST,
                mealDate = today,
                timestamp = now - (4 * 3600 * 1000),
                serverName = "Chef Jackson Omondi",
                status = MealServingStatus.SERVED
            )
        )
    }

    fun clearFeedbackMessage() {
        _userFeedbackMessage.value = null
    }

    fun clearLogs() {
        if (!requirePermission(StaffPermission.SYSTEM_CONFIGURATION, "Clearing gate activity audit logs")) return
        _userFeedbackMessage.value = "Gate activity audit logs are immutable in Version 1 and cannot be deleted."
    }

    fun resetDemoData() {
        if (!requirePermission(StaffPermission.SYSTEM_CONFIGURATION, "Resetting local records")) return
        viewModelScope.launch {
            repository.resetToSampleData()
            _userFeedbackMessage.value = "All local records cleared."
        }
    }

    // Issuer enrollment is leadership-only. Requesting approval does not enable signing.
    fun setupAuthoritativeIssuerKey(preferStrongBox: Boolean = true) {
        val role = _currentUser.value?.role
        if (role != UserRole.ADMINISTRATOR && role != UserRole.HEAD_TEACHER_MANAGEMENT) {
            _userFeedbackMessage.value = "Only an Admin or Head Teacher may request issuer enrollment."
            return
        }
        val context = appContext
        if (context == null) {
            _userFeedbackMessage.value = "Issuer enrollment requires an Android application context."
            return
        }
        viewModelScope.launch {
            try {
                val coordinator = IssuerEnrollmentCoordinator(context)
                val requestId = coordinator.requestEnrollment(
                    schoolId = BuildConfig.SCHOLINK_SCHOOL_ID,
                    deviceLabel = android.os.Build.MODEL.take(120),
                    preferStrongBox = preferStrongBox
                )
                _userFeedbackMessage.value =
                    "Issuer enrollment request submitted. Request ID: $requestId. A different leadership role must approve it before proof-of-possession."
            } catch (error: Exception) {
                _userFeedbackMessage.value =
                    "Issuer enrollment request failed: ${error.message ?: "Unknown error"}"
            }
        }
    }

    fun completeApprovedIssuerEnrollment(requestId: String, preferStrongBox: Boolean = true) {
        val role = _currentUser.value?.role
        if (role != UserRole.ADMINISTRATOR && role != UserRole.HEAD_TEACHER_MANAGEMENT) {
            _userFeedbackMessage.value = "Only an Admin or Head Teacher may complete issuer enrollment."
            return
        }
        val context = appContext
        if (context == null) {
            _userFeedbackMessage.value = "Issuer enrollment requires an Android application context."
            return
        }
        viewModelScope.launch {
            try {
                val result = IssuerEnrollmentCoordinator(context).completeApprovedEnrollment(
                    requestId = requestId,
                    deviceLabel = android.os.Build.MODEL.take(120),
                    preferStrongBox = preferStrongBox
                )
                _userFeedbackMessage.value =
                    "Issuer key ${result.keyId} is enrolled and signing is enabled on this device."
            } catch (error: Exception) {
                CardCryptoManager.clearIssuerPrivateKey()
                _userFeedbackMessage.value =
                    "Issuer proof-of-possession failed: ${error.message ?: "Unknown error"}. Signing remains disabled."
            }
        }
    }

    fun decideIssuerEnrollmentRequest(requestId: String, approve: Boolean, reason: String? = null) {
        val role = _currentUser.value?.role
        if (role != UserRole.ADMINISTRATOR && role != UserRole.HEAD_TEACHER_MANAGEMENT) {
            _userFeedbackMessage.value = "Only an Admin or Head Teacher may decide issuer requests."
            return
        }
        val context = appContext ?: run {
            _userFeedbackMessage.value = "Issuer approval requires an Android application context."
            return
        }
        viewModelScope.launch {
            try {
                IssuerEnrollmentCoordinator(context).decideEnrollmentRequest(
                    requestId = requestId,
                    decision = if (approve) "APPROVE" else "REJECT",
                    reason = reason
                )
                _userFeedbackMessage.value =
                    if (approve) "Issuer request approved. The requesting device must now complete cryptographic proof."
                    else "Issuer request rejected and audited."
            } catch (error: Exception) {
                _userFeedbackMessage.value = "Issuer decision failed: ${error.message ?: "Unknown error"}"
            }
        }
    }

    fun emergencyApproveIssuerEnrollmentRequest(requestId: String, reason: String) {
        if (_currentUser.value?.role != UserRole.ADMINISTRATOR) {
            _userFeedbackMessage.value = "Only the requesting Admin may use the emergency single-Admin approval."
            return
        }
        val context = appContext ?: run {
            _userFeedbackMessage.value = "Issuer approval requires an Android application context."
            return
        }
        viewModelScope.launch {
            try {
                IssuerEnrollmentCoordinator(context).emergencyApproveEnrollmentRequest(requestId, reason)
                _userFeedbackMessage.value =
                    "Emergency issuer approval recorded. This is a lower-assurance exception; the device must still prove key possession."
            } catch (error: Exception) {
                _userFeedbackMessage.value = "Emergency approval failed: ${error.message ?: "Unknown error"}"
            }
        }
    }

    @Suppress("UNUSED_PARAMETER")
    fun enrollTrustedIssuerPublicKey(base64: String, label: String = "Remote Issuer") {
        if (!requireAdminRole("Enrolling trusted public key")) return
        _userFeedbackMessage.value =
            "Local issuer enrollment is disabled. Trusted public keys must be provisioned through the school server."
    }

    fun revokeTrustedIssuer(kid: String) {
        if (!requireAdminRole("Revoking issuer key")) return
        _userFeedbackMessage.value =
            "Local-only revocation is disabled. Revoke issuer '$kid' through the school server so every device receives the same status."
    }


    fun selectDepartment(dept: ScanDepartment) {
        _selectedDepartment.value = dept
    }

    fun setGateDirection(direction: GateDirection) {
        _gateDirection.value = direction
    }

    fun setAttendanceSubject(subject: String) {
        _selectedAttendanceSubject.value = subject
    }

    fun setAttendanceSession(session: String) {
        _selectedAttendanceSession.value = session
    }

    fun dismissDepartmentScanResult() {
        _departmentScanResult.value = null
    }

    fun scanUnifiedQr(rawCode: String, context: Context? = null) {
        val user = _currentUser.value ?: run {
            _userFeedbackMessage.value = "Access Denied: Unauthenticated staff session."
            return
        }

        viewModelScope.launch {
            _isScannerOpen.value = false
            _isMealScannerOpen.value = false
            _isRequirementScannerOpen.value = false

            val db = repository.database
            val syncMgr = repository.syncManagerInstance

            if (db != null && syncMgr != null) {
                var result = QrUnifiedVerifier.verifyAndProcessScan(
                    rawQrCode = rawCode,
                    department = _selectedDepartment.value,
                    currentUser = user,
                    database = db,
                    syncManager = syncMgr,
                    gateDirection = _gateDirection.value,
                    mealType = _activeMealType.value,
                    examCode = "UNEB-UCE-2026",
                    attendanceSubject = _selectedAttendanceSubject.value,
                    attendanceSessionName = _selectedAttendanceSession.value
                )

                // A scanner may stay signed in while Admin enrolls/rotates an issuer key.
                // Refresh the authenticated school trust snapshot once for an unknown kid,
                // then retry verification. Never accept a key from the QR itself.
                val parsedCredential = QrCodeUtils.parseQrCode(rawCode)
                if (
                    result is DepartmentVerificationResult.InvalidCredential &&
                    parsedCredential is QrParseResult.ValidV2Card &&
                    !TrustedIssuerRegistry.isTrusted(parsedCredential.kid) &&
                    context != null
                ) {
                    runCatching {
                        IssuerEnrollmentCoordinator(context.applicationContext)
                            .syncTrustedIssuerKeys(BuildConfig.SCHOLINK_SCHOOL_ID)
                    }.onSuccess {
                        result = QrUnifiedVerifier.verifyAndProcessScan(
                            rawQrCode = rawCode,
                            department = _selectedDepartment.value,
                            currentUser = user,
                            database = db,
                            syncManager = syncMgr,
                            gateDirection = _gateDirection.value,
                            mealType = _activeMealType.value,
                            examCode = "UNEB-UCE-2026",
                            attendanceSubject = _selectedAttendanceSubject.value,
                            attendanceSessionName = _selectedAttendanceSession.value
                        )
                    }
                }
                // A valid card can reach this terminal before its local card snapshot.
                // Refresh once on an online not-found result, then retry the unchanged verifier.
                if (result is DepartmentVerificationResult.StudentNotFound && syncMgr.syncInfo.value.isOnline) {
                    val rosterRefresh = try {
                        syncMgr.syncNow()
                    } catch (error: Exception) {
                        Result.failure(error)
                    }
                    if (rosterRefresh.isSuccess) {
                        result = QrUnifiedVerifier.verifyAndProcessScan(
                            rawQrCode = rawCode,
                            department = _selectedDepartment.value,
                            currentUser = user,
                            database = db,
                            syncManager = syncMgr,
                            gateDirection = _gateDirection.value,
                            mealType = _activeMealType.value,
                            examCode = "UNEB-UCE-2026",
                            attendanceSubject = _selectedAttendanceSubject.value,
                            attendanceSessionName = _selectedAttendanceSession.value
                        )
                    }
                }
                _departmentScanResult.value = result

                val notificationRecipients = when (_selectedDepartment.value) {
                    ScanDepartment.GATE -> setOf(UserRole.GATE_STAFF, UserRole.ADMINISTRATOR, UserRole.HEAD_TEACHER_MANAGEMENT)
                    ScanDepartment.MEALS -> setOf(UserRole.MEAL_SERVING_STAFF, UserRole.ADMINISTRATOR, UserRole.HEAD_TEACHER_MANAGEMENT)
                    else -> setOf(UserRole.ADMINISTRATOR, UserRole.HEAD_TEACHER_MANAGEMENT)
                }
                when (result) {
                    is DepartmentVerificationResult.InvalidCredential -> publishStaffNotification(
                        category = "SCANNER_SECURITY",
                        title = "Student ID could not be verified",
                        message = "A scanned ID failed security verification in the ${_selectedDepartment.value.title} area. Do not proceed on the basis of this scan; ask the student to contact Administration.",
                        severity = StaffNotificationSeverity.CRITICAL,
                        recipientRoles = notificationRecipients
                    )
                    is DepartmentVerificationResult.StudentNotFound -> publishStaffNotification(
                        category = "SCANNER_ROSTER",
                        title = "Student card not found on this terminal",
                        message = "A verified card could not be matched to the local student roster in the ${_selectedDepartment.value.title} area. Refresh the roster and check with Administration.",
                        severity = StaffNotificationSeverity.WARNING,
                        recipientRoles = notificationRecipients
                    )
                    is DepartmentVerificationResult.CardInactive -> publishStaffNotification(
                        category = "SCANNER_SECURITY",
                        title = "Inactive student card presented",
                        message = "An inactive or replaced card was presented in the ${_selectedDepartment.value.title} area. Review the card record before taking further action.",
                        severity = StaffNotificationSeverity.WARNING,
                        recipientRoles = notificationRecipients
                    )
                    is DepartmentVerificationResult.DuplicateAction -> if (_selectedDepartment.value == ScanDepartment.MEALS) {
                        publishStaffNotification(
                            category = "MEAL_SERVICE",
                            title = "Duplicate meal scan blocked",
                            message = "A second serving attempt was blocked by the school's meal policy. No duplicate serving was recorded.",
                            severity = StaffNotificationSeverity.WARNING,
                            recipientRoles = notificationRecipients
                        )
                    }
                    else -> Unit
                }

                // Also update legacy state flows for backward compatibility with existing screens
                when (result) {
                    is DepartmentVerificationResult.Success -> {
                        _currentScannedStudent.value = result.student
                        _currentScannedCard.value = result.card
                        _scanError.value = null
                        if (result.department == ScanDepartment.MEALS) {
                            val resolvedMealType = result.mealType ?: _activeMealType.value
                            if (result.isAllowed) {
                                val newMeal = MealRecord(
                                    studentId = result.student.id,
                                    studentNumber = result.student.studentNumber,
                                    studentName = result.student.fullName,
                                    gradeClass = result.student.gradeClass,
                                    mealType = resolvedMealType,
                                    timestamp = System.currentTimeMillis(),
                                    serverName = user.name,
                                    status = result.mealStatus ?: MealServingStatus.SERVED
                                )
                                _mealScanOutcome.value = MealVerificationResult.Success(newMeal)
                            } else {
                                _mealScanOutcome.value = if (result.isPolicyPending) {
                                    MealVerificationResult.PolicyPending(
                                        student = result.student,
                                        reason = result.statusDetail
                                    )
                                } else {
                                    MealVerificationResult.BlockedNoClearance(
                                        student = result.student,
                                        reason = result.statusDetail
                                    )
                                }
                            }
                        } else if (result.department == ScanDepartment.ATTENDANCE) {
                            val newAtt = AttendanceRecord(
                                studentId = result.student.id,
                                studentNumber = result.student.studentNumber,
                                studentName = result.student.fullName,
                                gradeClass = result.student.gradeClass,
                                subject = result.attendanceSubject ?: "Mathematics",
                                sessionName = result.attendanceSession ?: "Session",
                                lessonDate = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date()),
                                teacherName = user.name
                            )
                        }
                        context?.let {
                            if (result.isPolicyPending) FeedbackHelper.playVerifiedSoundAndHaptic(it)
                            else FeedbackHelper.playFeedback(it, result.isAllowed)
                        }
                    }
                    is DepartmentVerificationResult.DuplicateAction -> {
                        _scanError.value = result.message
                        if (_selectedDepartment.value == ScanDepartment.MEALS) {
                            val meal = _activeMealType.value
                            val today = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
                            val existingRecord = db.mealRecordDao()
                                .findServing(result.student.id, meal.name, today)
                                ?.toDomain()
                                ?: MealRecord(
                                    studentId = result.student.id,
                                    studentNumber = result.student.studentNumber,
                                    studentName = result.student.fullName,
                                    gradeClass = result.student.gradeClass,
                                    mealType = meal,
                                    mealDate = today,
                                    timestamp = result.existingEventTimestamp ?: System.currentTimeMillis(),
                                    serverName = "Dining Terminal",
                                    status = MealServingStatus.SERVED
                                )
                            _mealScanOutcome.value = MealVerificationResult.BlockedDoubleServing(
                                student = result.student,
                                mealType = meal,
                                previousRecord = existingRecord
                            )
                        }
                        context?.let { FeedbackHelper.playWarningSoundAndHaptic(it) }
                    }
                    is DepartmentVerificationResult.PermissionDenied -> {
                        _scanError.value = result.message
                        _userFeedbackMessage.value = "Access Denied: ${result.message}"
                        if (_selectedDepartment.value == ScanDepartment.MEALS) {
                            _mealScanOutcome.value = MealVerificationResult.StudentNotFound(rawCode = result.message)
                        }
                        context?.let { FeedbackHelper.playDeniedSoundAndHaptic(it) }
                    }
                    is DepartmentVerificationResult.CardInactive -> {
                        _scanError.value = "We could not find this student ID in the school's current records. The scanner refreshed its roster; ask Administration to check the card before proceeding."
                        if (_selectedDepartment.value == ScanDepartment.MEALS) {
                            _mealScanOutcome.value = MealVerificationResult.BlockedNoClearance(
                                student = result.student ?: Student(
                                    id = result.card.id,
                                    studentNumber = result.card.cardIdentifier,
                                    firstName = "Card",
                                    lastName = "Inactive",
                                    gradeClass = ""
                                ),
                                reason = result.reason
                            )
                        }
                        context?.let { FeedbackHelper.playDeniedSoundAndHaptic(it) }
                    }
                    is DepartmentVerificationResult.InvalidCredential -> {
                        _scanError.value = result.errorReason
                        if (_selectedDepartment.value == ScanDepartment.MEALS) {
                            _mealScanOutcome.value = MealVerificationResult.VerificationProblem(
                                message = result.errorReason
                            )
                        }
                        context?.let { FeedbackHelper.playInvalidSoundAndHaptic(it) }
                    }
                    is DepartmentVerificationResult.StudentNotFound -> {
                        _scanError.value = result.reason
                        if (_selectedDepartment.value == ScanDepartment.MEALS) {
                            _mealScanOutcome.value = MealVerificationResult.StudentNotFound(
                                rawCode = result.cardId
                            )
                        }
                        context?.let { FeedbackHelper.playInvalidSoundAndHaptic(it) }
                    }
                }
            } else {
                // Fallback for mock repository
                handleBarcodeScan(rawCode, context)
            }
        }
    }

    fun recommendExamException(studentId: String, studentNumber: String, studentName: String, reason: String = "Financial clearance pending bursar review") {
        if (!requirePermission(StaffPermission.MANAGE_FEES, "Recommending exam exception")) return
        viewModelScope.launch {
            val db = repository.database
            if (db != null) {
                val ex = ExamException(
                    studentId = studentId,
                    studentNumber = studentNumber,
                    studentName = studentName,
                    examCode = "UNEB-UCE-2026",
                    requestedByBursar = _currentUser.value?.name ?: "Bursar",
                    recommendationReason = reason,
                    isApproved = false
                )
                db.examExceptionDao().insertOrUpdate(com.example.data.local.ExamExceptionEntity.fromDomain(ex, isSynced = false))
                repository.syncManagerInstance?.notifyLocalLogAdded()
                _examExceptions.value = listOf(ex) + _examExceptions.value
                _userFeedbackMessage.value = "Bursar exception recommended for $studentName. Awaiting Head Teacher approval."
            }
        }
    }

    fun approveExamException(studentId: String, examCode: String = "UNEB-UCE-2026") {
        decideExamException(studentId, examCode, "APPROVED", null)
    }

    fun rejectExamException(
        studentId: String,
        examCode: String = "UNEB-UCE-2026",
        reason: String
    ) {
        if (reason.isBlank()) {
            _userFeedbackMessage.value = "A reason is required when rejecting an exam exception."
            return
        }
        decideExamException(studentId, examCode, "REJECTED", reason.trim())
    }

    private fun decideExamException(
        studentId: String,
        examCode: String,
        decision: String,
        reason: String?
    ) {
        if (!requirePermission(StaffPermission.EMERGENCY_OVERRIDE, "Deciding exam exception")) {
            _userFeedbackMessage.value = "Access Denied: Only Head Teacher / Executive Management can decide examination exceptions."
            return
        }
        viewModelScope.launch {
            val db = repository.database
            if (db == null) {
                _userFeedbackMessage.value = "Exam exception decisions require the local database."
                return@launch
            }
            val existing = db.examExceptionDao().findException(studentId, examCode)
            if (existing == null) {
                _userFeedbackMessage.value = "No pending exam exception was found."
                return@launch
            }
            if (existing.decisionStatus != "PENDING") {
                _userFeedbackMessage.value = "This exam exception already has a final decision."
                return@launch
            }
            val now = System.currentTimeMillis()
            val updated = existing.copy(
                isApproved = decision == "APPROVED",
                approvedByHeadTeacher = if (decision == "APPROVED") _currentUser.value?.name ?: "School leadership" else null,
                approvedAt = if (decision == "APPROVED") now else null,
                decisionStatus = decision,
                decisionReason = reason,
                updatedAt = now,
                isSyncedToCloud = false
            )
            db.examExceptionDao().insertOrUpdate(updated)
            repository.syncManagerInstance?.notifyLocalLogAdded()
            _userFeedbackMessage.value = "Exam exception $decision locally recorded for ${existing.studentName}; it will not authorize exam access until server synchronization succeeds."
        }
    }

    companion object {
        fun provideFactory(
            context: Context
        ): androidx.lifecycle.ViewModelProvider.Factory = object : androidx.lifecycle.ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                val repo = com.example.data.RoomStudentRepository.getInstance(context.applicationContext)
                return MainViewModel(repo, context.applicationContext) as T
            }
        }
    }
}


