package com.example

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.example.crypto.SoftwareCardSigner
import com.example.crypto.TrustedIssuerRegistry
import com.example.data.RoomStudentRepository
import com.example.data.local.AppDatabase
import com.example.data.local.AttendanceRecordEntity
import com.example.data.local.CardEntity
import com.example.data.local.ExamExceptionEntity
import com.example.data.local.MealRecordEntity
import com.example.data.local.ScanLogEntity
import com.example.data.local.StudentEntity
import com.example.data.local.SyncMetadataEntity
import com.example.data.sync.InMemoryCloudBackend
import com.example.model.AccessStatus
import com.example.util.QrUnifiedVerifier
import com.example.model.ScanDepartment
import com.example.model.GateDirection
import com.example.model.DepartmentVerificationResult
import com.example.model.AuthUser
import com.example.model.CardStatus
import com.example.model.DayScholarStatus
import com.example.model.FeeStatus
import com.example.model.GateVerificationDecision
import com.example.model.MealServingStatus
import com.example.model.MealType
import com.example.model.MealVerificationResult
import com.example.model.StaffPermission
import com.example.model.Student
import com.example.model.StudentScanResult
import com.example.model.UserRole
import com.example.testutil.TestCardCryptoHelper
import com.example.ui.MainViewModel
import com.example.util.CardCryptoManager
import com.example.util.SecurityManager
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.security.KeyPair
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoleFeaturesAndBackendSyncTest {

    private lateinit var context: Context
    private lateinit var database: AppDatabase
    private lateinit var cloudBackend: InMemoryCloudBackend
    private lateinit var repository: RoomStudentRepository
    private lateinit var viewModel: MainViewModel

    private lateinit var testKeyPair: KeyPair
    private lateinit var testSigner: SoftwareCardSigner

    private val boardingStudentId = "STU-ROLE-BOARDER"
    private val boardingCardId = "CRD-ROLE-BOARDER"
    private lateinit var boardingQrPayload: String

    private val dayScholarStudentId = "STU-ROLE-DAY"
    private val dayScholarCardId = "CRD-ROLE-DAY"
    private lateinit var dayScholarQrPayload: String

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        SecurityManager.resetForTesting(context)
        TrustedIssuerRegistry.initialize(context)
        TestCardCryptoHelper.clearTrustedIssuerFixtures()
        CardCryptoManager.resetForTesting()

        database = AppDatabase.createInMemory(context)
        cloudBackend = InMemoryCloudBackend()
        repository = RoomStudentRepository(database, remoteCloudDataSource = cloudBackend)
        runBlocking { repository.initialize() }
        viewModel = MainViewModel(repository)

        testKeyPair = TestCardCryptoHelper.generateKeyPair()
        testSigner = SoftwareCardSigner(testKeyPair)
        CardCryptoManager.setActiveSigner(testSigner)
        TestCardCryptoHelper.seedTrustedIssuer(testSigner.publicKey, "LTC Authority")

        val now = System.currentTimeMillis()
        boardingQrPayload = CardCryptoManager.signCardPayload(
            cardId = boardingCardId,
            validFrom = "2026-01-01",
            validUntil = "2026-12-31"
        )
        dayScholarQrPayload = CardCryptoManager.signCardPayload(
            cardId = dayScholarCardId,
            validFrom = "2026-01-01",
            validUntil = "2026-12-31"
        )

        val boarder = StudentEntity(
            id = boardingStudentId,
            studentNumber = "LTC-2026-8101",
            name = "Sarah Akello",
            firstName = "Sarah",
            lastName = "Akello",
            photoUrl = null,
            accessStatus = AccessStatus.APPROVED.name,
            gradeClass = "Senior 3-East",
            isDayScholar = false,
            dayScholarType = DayScholarStatus.BOARDER.name,
            transportRoute = "Campus Hostel",
            feesStatus = FeeStatus.CLEARED.name,
            outstandingAmount = 0.0,
            gender = "Female",
            avatarColorSeed = 11L,
            guardianName = "Okello John",
            guardianPhone = "+256700111222",
            emergencyContact = "+256700111222",
            homeroomTeacher = "Mr. Otim",
            academicYear = "2026",
            notes = "",
            qrToken = "TOK-B1",
            updatedAt = now,
            isDeleted = false
        )
        val dayScholar = StudentEntity(
            id = dayScholarStudentId,
            studentNumber = "LTC-2026-8102",
            name = "David Okwir",
            firstName = "David",
            lastName = "Okwir",
            photoUrl = null,
            accessStatus = AccessStatus.APPROVED.name,
            gradeClass = "Senior 2-West",
            isDayScholar = true,
            dayScholarType = DayScholarStatus.DAY_SCHOLAR_WALK.name,
            transportRoute = "Main Gate",
            feesStatus = FeeStatus.CLEARED.name,
            outstandingAmount = 0.0,
            gender = "Male",
            avatarColorSeed = 22L,
            guardianName = "Okwir Grace",
            guardianPhone = "+256700333444",
            emergencyContact = "+256700333444",
            homeroomTeacher = "Ms. Atim",
            academicYear = "2026",
            notes = "",
            qrToken = "TOK-D1",
            updatedAt = now,
            isDeleted = false
        )

        val boarderCard = CardEntity(
            id = boardingCardId,
            cardIdentifier = "LTC-CARD-8101",
            studentId = boardingStudentId,
            studentNumber = "LTC-2026-8101",
            qrPayload = boardingQrPayload,
            status = CardStatus.ACTIVE.name,
            issueDate = now,
            activationDate = now,
            deactivationDate = null,
            replacedByCardId = null,
            reason = "Initial issue",
            notes = "",
            updatedAt = now
        )
        val dayCard = CardEntity(
            id = dayScholarCardId,
            cardIdentifier = "LTC-CARD-8102",
            studentId = dayScholarStudentId,
            studentNumber = "LTC-2026-8102",
            qrPayload = dayScholarQrPayload,
            status = CardStatus.ACTIVE.name,
            issueDate = now,
            activationDate = now,
            deactivationDate = null,
            replacedByCardId = null,
            reason = "Initial issue",
            notes = "",
            updatedAt = now
        )

        runBlocking {
            database.studentDao().insertOrUpdateStudents(listOf(boarder, dayScholar))
            database.cardDao().insertOrUpdateCards(listOf(boarderCard, dayCard))
            cloudBackend.pushStudentChanges(listOf(boarder, dayScholar))
            cloudBackend.pushCardChanges(listOf(boarderCard, dayCard))
        }
    }

    @After
    fun tearDown() {
        database.close()
        CardCryptoManager.resetForTesting()
    }

    private suspend fun waitUntil(timeoutMs: Long = 5_000, predicate: suspend () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            if (predicate()) return
            delay(25)
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue("Condition was not satisfied within ${timeoutMs}ms", predicate())
    }

    @Test
    fun issuingReplacementCardSyncsOldCardRevocationAndNewCredentialToSecondTerminal() = runBlocking {
        viewModel.loginAs(UserRole.ADMINISTRATOR, "Registry Admin")

        val oldQrPayload = dayScholarQrPayload
        // Model a second physical terminal that has already synchronized the old card.
        val secondTerminalDatabase = AppDatabase.createInMemory(context)
        try {
            val secondTerminalRepository = RoomStudentRepository(secondTerminalDatabase, cloudBackend)
            secondTerminalRepository.initialize()
            secondTerminalRepository.getSyncManager().setActiveRole(UserRole.GATE_STAFF)
            secondTerminalRepository.setNetworkOnline(true)

            val initialSync = secondTerminalRepository.syncWithCloud()
            assertTrue("Second terminal must initially download the roster and old card", initialSync.isSuccess)
            assertNotNull(secondTerminalDatabase.cardDao().getCardByIdentifier("LTC-CARD-8102"))

            val issued = repository.issueCard(dayScholarStudentId, null, "Second-terminal sync test")
            assertTrue("Admin should issue a V2 card for an approved student", issued.isSuccess)
            val newCard = issued.getOrThrow()
            assertTrue("New card must contain the canonical V2 QR payload", newCard.qrPayload.startsWith("LTC:V2:"))

            val remoteCards = cloudBackend.fetchAllRemoteCards().getOrThrow()
            val remoteOldCard = remoteCards.single { it.id == dayScholarCardId }
            val remoteNewCard = remoteCards.single { it.id == newCard.id }
            assertEquals("Old card revocation must reach cloud", CardStatus.REPLACED.name, remoteOldCard.status)
            assertEquals("New card activation must reach cloud", CardStatus.ACTIVE.name, remoteNewCard.status)

            // Simulate a verifier whose wall clock is a day ahead. Card lifecycle
            // synchronization must not rely on a client-clock incremental cursor.
            val futureCursor = System.currentTimeMillis() + 24 * 60 * 60 * 1000L
            secondTerminalDatabase.syncMetadataDao().setValue(
                SyncMetadataEntity("last_sync_timestamp", futureCursor.toString(), System.currentTimeMillis())
            )
            secondTerminalRepository.initialize()

            val sync = secondTerminalRepository.syncWithCloud()
            assertTrue("Second terminal must download current card lifecycle state despite clock skew: ${sync.exceptionOrNull()?.message}", sync.isSuccess)

            val newCardScan = secondTerminalRepository.verifyStudentByQr(newCard.qrPayload)
            assertTrue("New card must verify on the second terminal: $newCardScan", newCardScan is StudentScanResult.Success)
            assertTrue((newCardScan as StudentScanResult.Success).isIdentityVerified)
            assertFalse((newCardScan as StudentScanResult.Success).isApproved)
            assertFalse((newCardScan as StudentScanResult.Success).isPolicyPending)

            val oldCardScan = secondTerminalRepository.verifyStudentByQr(oldQrPayload)
            assertTrue("Replaced card must be rejected on the second terminal: $oldCardScan", oldCardScan is StudentScanResult.CardInactive)
            assertEquals(CardStatus.REPLACED, (oldCardScan as StudentScanResult.CardInactive).cardStatus)

            // Exercise the actual shared Gate and Meal scanner pipeline on that terminal.
            val gateUser = AuthUser(role = UserRole.GATE_STAFF, name = "Test Gate Officer", station = "Test Gate")
            val gateScan = QrUnifiedVerifier.verifyAndProcessScan(
                rawQrCode = newCard.qrPayload,
                department = ScanDepartment.GATE,
                currentUser = gateUser,
                database = secondTerminalDatabase,
                syncManager = secondTerminalRepository.getSyncManager(),
                gateDirection = GateDirection.ENTRY
            )
            assertTrue("Gate scanner must recognize the synced new card: $gateScan", gateScan is DepartmentVerificationResult.Success)
            assertEquals(newCard.id, (gateScan as DepartmentVerificationResult.Success).card?.id)
            assertTrue("A valid active card must pass Gate identity verification", gateScan.isAllowed)

            val mealUser = AuthUser(role = UserRole.MEAL_SERVING_STAFF, name = "Test Meal Staff", station = "Test Dining Hall")
            val mealScan = QrUnifiedVerifier.verifyAndProcessScan(
                rawQrCode = newCard.qrPayload,
                department = ScanDepartment.MEALS,
                currentUser = mealUser,
                database = secondTerminalDatabase,
                syncManager = secondTerminalRepository.getSyncManager()
            )
            assertTrue("Meal scanner must recognize the synced new card: $mealScan", mealScan is DepartmentVerificationResult.Success)
            assertEquals(newCard.id, (mealScan as DepartmentVerificationResult.Success).card?.id)
            assertFalse("No meal entitlement must remain non-authorizing", mealScan.isAllowed)
        } finally {
            secondTerminalDatabase.close()
        }
    }

    @Test
    fun administratorWithoutFinanceCannotEditFees_withFinanceSyncsFeeToCloudAndExposesAllCards() = runBlocking {
        // 1. Admin without finance access
        viewModel.loginAs(UserRole.ADMINISTRATOR, "Registry Admin", hasFinancePermission = false)
        assertFalse(viewModel.currentUser.value!!.hasPermission(StaffPermission.MANAGE_FEES))
        assertTrue(viewModel.currentUser.value!!.hasPermission(StaffPermission.EXPORT_DATA))

        // allCardsFlow in RoomStudentRepository exposes issued cards cleanly (and MainViewModel.allCards wraps it)
        val repoCards = repository.allCardsFlow.first { it.size >= 2 }
        assertTrue(repoCards.any { it.id == boardingCardId })
        assertTrue(repoCards.any { it.id == dayScholarCardId })
        assertNotNull(viewModel.allCards)

        // Attempt fee modification without finance permission -> rejected synchronously
        viewModel.updateFeeStatus(boardingStudentId, FeeStatus.OUTSTANDING, 350000.0)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        val deniedFeedback = viewModel.userFeedbackMessage.value
        assertNotNull(deniedFeedback)
        assertTrue(deniedFeedback!!.contains("Access Denied", ignoreCase = true))
        assertEquals(FeeStatus.CLEARED.name, database.studentDao().getStudentById(boardingStudentId)!!.feesStatus)

        // Admin can register a student and persist locally + to cloud
        val newStudent = Student(
            id = "STU-ADMIN-NEW",
            studentNumber = "LTC-2026-8999",
            firstName = "Ruth",
            lastName = "Lanyero",
            gradeClass = "Senior 1-A",
            isDayScholar = true,
            dayScholarType = DayScholarStatus.DAY_SCHOLAR_WALK,
            feesStatus = FeeStatus.CLEARED,
            outstandingAmount = 0.0,
            accessStatus = AccessStatus.APPROVED
        )
        var registered = false
        viewModel.registerNewStudent(newStudent) { ok, _ -> registered = ok }
        waitUntil { database.studentDao().getStudentById(newStudent.id) != null && registered }
        assertTrue(registered)

        // 2. Admin WITH explicit finance access updates fees -> updates Room AND remote backend
        viewModel.loginAs(UserRole.ADMINISTRATOR, "Finance Admin", hasFinancePermission = true)
        assertTrue(viewModel.currentUser.value!!.hasPermission(StaffPermission.MANAGE_FEES))
        viewModel.updateFeeStatus(boardingStudentId, FeeStatus.OUTSTANDING, 420000.0)

        waitUntil {
            val local = database.studentDao().getStudentById(boardingStudentId)
            val remote = cloudBackend.fetchAllRemoteStudents().getOrThrow().find { it.id == boardingStudentId }
            local?.feesStatus == FeeStatus.OUTSTANDING.name &&
                local.outstandingAmount == 420000.0 &&
                remote?.feesStatus == FeeStatus.OUTSTANDING.name
        }
        val remoteBoarder = cloudBackend.fetchAllRemoteStudents().getOrThrow().find { it.id == boardingStudentId }!!
        assertEquals(420000.0, remoteBoarder.outstandingAmount, 0.01)
        // Ensure PendingChangeDao outbox count excludes FEE_STATUS rows (keeps legacy Room invariants intact)
        assertEquals(0, database.pendingChangeDao().getPendingCount())
    }

    @Test
    fun headTeacherIsStrictlyReadOnlyAndSyncsGateLogsAndMealsOnlyForPermittedTables() = runBlocking {
        val now = System.currentTimeMillis()
        val remoteLog = ScanLogEntity(
            id = "LOG-REMOTE-HT-01",
            studentId = boardingStudentId,
            studentNumber = "LTC-2026-8101",
            studentName = "Sarah Akello",
            gradeClass = "Senior 3-East",
            cardId = boardingCardId,
            cardIdentifier = "LTC-CARD-8101",
            qrPayload = boardingQrPayload,
            timestamp = now + 5000,
            decision = GateVerificationDecision.APPROVED.name,
            feeStatus = FeeStatus.CLEARED.name,
            cardStatus = CardStatus.ACTIVE.name,
            isDayScholar = false,
            isApproved = true,
            reason = "Fees cleared • Boarding",
            isOfflineDecision = false,
            dataSyncTimestampAtScan = now,
            guardName = "Officer Opio",
            deviceIdentifier = "GATE-ANDROID-1",
            gateLocation = "Main Gate",
            isSyncedToCloud = true
        )
        val remoteMeal = MealRecordEntity(
            id = "MEAL-REMOTE-HT-01",
            studentId = boardingStudentId,
            studentNumber = "LTC-2026-8101",
            studentName = "Sarah Akello",
            gradeClass = "Senior 3-East",
            mealType = MealType.LUNCH.name,
            mealDate = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(now)),
            timestamp = now + 5000,
            serverName = "Cook Apio",
            status = MealServingStatus.SERVED.name,
            isSyncedToCloud = true
        )
        val remoteAttendance = AttendanceRecordEntity(
            id = "ATT-REMOTE-SKIP",
            studentId = boardingStudentId,
            studentNumber = "LTC-2026-8101",
            studentName = "Sarah Akello",
            gradeClass = "Senior 3-East",
            subject = "Mathematics",
            sessionName = "Morning",
            lessonDate = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(now)),
            timestamp = now,
            teacherName = "Teacher",
            isPresent = true,
            isSyncedToCloud = true
        )
        val remoteException = ExamExceptionEntity(
            id = "EX-REMOTE-SKIP",
            studentId = boardingStudentId,
            studentNumber = "LTC-2026-8101",
            studentName = "Sarah Akello",
            examCode = "UNEB-UCE",
            requestedByBursar = "Bursar",
            recommendationReason = "Pending",
            isApproved = false,
            requestedAt = now,
            isSyncedToCloud = true
        )

        cloudBackend.pushGateLogs(listOf(remoteLog))
        cloudBackend.pushMealRecords(listOf(remoteMeal))
        cloudBackend.pushAttendanceRecords(listOf(remoteAttendance))
        cloudBackend.pushExamExceptions(listOf(remoteException))

        viewModel.loginAs(UserRole.HEAD_TEACHER_MANAGEMENT, "Head Teacher Okello", hasFinancePermission = false)
        assertTrue(viewModel.currentUser.value!!.hasPermission(StaffPermission.EXPORT_DATA))

        // Sync should pull gate logs, meals and exam exceptions for Head Teacher, while keeping teacher attendance records restricted to Teachers
        repository.getSyncManager().syncNow()

        val syncedLogs = database.scanLogDao().getAllLogsFlow().first()
        val syncedMeals = database.mealRecordDao().observeAll().first()
        val syncedAttendance = database.attendanceRecordDao().observeAll().first()
        val syncedExceptions = database.examExceptionDao().observeAll().first()

        assertTrue("Head Teacher must pull remote gate logs", syncedLogs.any { it.id == remoteLog.id })
        assertTrue("Head Teacher must pull remote meal records", syncedMeals.any { it.id == remoteMeal.id })
        assertTrue("V1 Head Teacher must not pull attendance records", syncedAttendance.isEmpty())
        assertTrue("Head Teacher must pull exam exceptions for leadership review", syncedExceptions.any { it.id == remoteException.id })

        // Write attempts must all be denied
        viewModel.updateFeeStatus(boardingStudentId, FeeStatus.OUTSTANDING, 100000.0)
        viewModel.deleteStudentRecord(boardingStudentId)
        viewModel.handleBarcodeScan(boardingQrPayload, context)
        viewModel.verifyAndServeMeal(boardingQrPayload, context)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        delay(100)
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertEquals(FeeStatus.CLEARED.name, database.studentDao().getStudentById(boardingStudentId)!!.feesStatus)
        assertFalse(database.studentDao().getStudentById(boardingStudentId)!!.isDeleted)
        assertEquals(1, database.scanLogDao().getAllLogsFlow().first().size)
        assertEquals(1, database.mealRecordDao().observeAll().first().size)
    }

    @Test
    fun gateStaffVerifiesIdentityAndLogsDirectionWithoutGrantingMovementPermission() = runBlocking {
        viewModel.loginAs(UserRole.GATE_STAFF, "Guard Ocen")
        val guard = viewModel.currentUser.value!!
        assertFalse(guard.hasPermission(StaffPermission.EXPORT_DATA))
        assertFalse(guard.hasPermission(StaffPermission.MANAGE_STUDENTS))
        assertFalse(guard.hasPermission(StaffPermission.SERVE_MEALS))

        viewModel.handleBarcodeScan(boardingQrPayload, context)
        waitUntil { viewModel.activeScanResult.value != null && database.scanLogDao().getAllLogsFlow().first().isNotEmpty() }
        val result = viewModel.activeScanResult.value
        assertTrue(result is StudentScanResult.Success)
        assertTrue((result as StudentScanResult.Success).isIdentityVerified)
        assertFalse(result.isApproved)
        assertFalse(result.isPolicyPending)

        val logs = database.scanLogDao().getAllLogsFlow().first()
        assertEquals(boardingStudentId, logs.first().studentId)
        assertEquals("Guard Ocen", logs.first().guardName)
        assertEquals(GateVerificationDecision.IDENTITY_VERIFIED.name, logs.first().decision)
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        // Denied meal serving
        viewModel.verifyAndServeMeal(boardingQrPayload, context)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue(viewModel.mealScanOutcome.value is MealVerificationResult.StudentNotFound)
        assertTrue(database.mealRecordDao().observeAll().first().isEmpty())
    }

        @Test
    fun mealStaffCannotServeUntilPolicyIsApprovedAndRejectsInvalidQr() = runBlocking {
        viewModel.loginAs(UserRole.MEAL_SERVING_STAFF, "Cook Nighty")
        val cook = viewModel.currentUser.value!!
        assertFalse(cook.hasPermission(StaffPermission.EXPORT_DATA))
        assertFalse(cook.hasPermission(StaffPermission.VERIFY_GATE_ACCESS))

        viewModel.setActiveMealType(MealType.LUNCH)
        viewModel.verifyAndServeMeal(boardingQrPayload, context)
        waitUntil { viewModel.mealScanOutcome.value != null }
        val lunchOutcome = viewModel.mealScanOutcome.value
        assertTrue("Expected policy-pending meal result but got $lunchOutcome",
            lunchOutcome is MealVerificationResult.PolicyPending)
        // PolicyPending is the contract; explanatory copy differs by repository path.
        viewModel.dismissMealOutcome()

        viewModel.setActiveMealType(MealType.DINNER)
        viewModel.verifyAndServeMeal(dayScholarQrPayload, context)
        waitUntil { viewModel.mealScanOutcome.value != null }
        val dinnerOutcome = viewModel.mealScanOutcome.value
        assertTrue("Day scholar meal must remain pending too: $dinnerOutcome",
            dinnerOutcome is MealVerificationResult.PolicyPending)
        viewModel.dismissMealOutcome()

        viewModel.verifyAndServeMeal("LTC-2026-8101", context)
        waitUntil { viewModel.mealScanOutcome.value != null }
        assertTrue("Malformed QR must show a verification problem, not a missing-student result",
            viewModel.mealScanOutcome.value is MealVerificationResult.VerificationProblem)
        assertTrue("No unapproved meal serving may be persisted",
            database.mealRecordDao().observeAll().first().isEmpty())
    }
    
    @Test
    fun administratorIssuerLifecycleRemainsFailClosedWithoutServerAuthorization() {
        viewModel.loginAs(UserRole.ADMINISTRATOR, "System Admin", hasFinancePermission = true)

        val unapprovedSigner = SoftwareCardSigner(TestCardCryptoHelper.generateKeyPair())
        val unapprovedPublicKey = com.example.crypto.CardCryptoUtils.encodePublicKeyToBase64(unapprovedSigner.publicKey)

        viewModel.enrollTrustedIssuerPublicKey(unapprovedPublicKey, "Unapproved local terminal")
        assertFalse("Admin UI must not locally enroll a new issuer", TrustedIssuerRegistry.isTrusted(unapprovedSigner.keyId))

        viewModel.revokeTrustedIssuer(testSigner.keyId)
        assertTrue("Admin UI must not locally revoke a trusted issuer", TrustedIssuerRegistry.isTrusted(testSigner.keyId))

        // The fixture signer is test-only and must not be mistaken for a server-enrolled key.
        CardCryptoManager.clearIssuerPrivateKey()
        assertFalse("No issuer key should remain before enrollment is requested",
            CardCryptoManager.hasIssuerPrivateKey())

        // Requesting enrollment is not approval and must never enable signing by itself.
        viewModel.setupAuthoritativeIssuerKey()
        assertFalse("Issuer signing must remain unavailable until server approval and proof-of-possession",
            CardCryptoManager.hasIssuerPrivateKey())
    }


    @Test
    fun initialCardIssuanceUsesRandomIdsAndAcademicYearValidityForUnusualStudentNumbers() = runBlocking {
        val studentNumbers = listOf("LTC/2026/001", "2024.001", "A 12")

        studentNumbers.forEachIndexed { index, studentNumber ->
            val student = Student(
                id = "RANDOM-CARD-REGRESSION-$index",
                studentNumber = studentNumber,
                firstName = "Synthetic",
                lastName = "Card$index",
                gradeClass = "Senior 1-A",
                academicYear = "2026/2027"
            )

            val saved = repository.addStudent(student)
            assertTrue("Student $studentNumber should save: ${saved.exceptionOrNull()?.message}", saved.isSuccess)
            assertTrue(
                "Registration for $studentNumber must not issue a card automatically",
                repository.getCardsForStudent(student.id).isEmpty()
            )

            val issuance = repository.issueCard(
                studentId = student.id,
                customIdentifier = null,
                reason = "Explicit issuance regression test"
            )
            assertTrue(
                "Explicit issuance for $studentNumber should succeed: ${issuance.exceptionOrNull()?.message}",
                issuance.isSuccess
            )
            val issuedCard = issuance.getOrThrow()
            assertTrue(
                "Card ID must be random and canonical, never derived from student number: ${issuedCard.cardIdentifier}",
                issuedCard.cardIdentifier.matches(Regex("^CRD-[0-9A-F]{32}$"))
            )
            assertFalse(
                "Card ID must not contain the human student number",
                issuedCard.cardIdentifier.contains(studentNumber, ignoreCase = true)
            )

            val parts = issuedCard.qrPayload.split(":")
            assertEquals("LTC", parts[0])
            assertEquals("V2", parts[1])
            assertEquals(issuedCard.cardIdentifier, parts[3])
            assertEquals("2026-01-01", parts[4])
            assertEquals("2027-12-31", parts[5])
            assertTrue(
                "Academic-year QR signature must verify",
                CardCryptoManager.verifyCardSignature(
                    kid = parts[2],
                    cardId = parts[3],
                    validFrom = parts[4],
                    validUntil = parts[5],
                    signatureBase64Url = parts[6],
                    publicKey = testSigner.publicKey
                )
            )
        }

        val customIdAttempt = repository.issueCard(
            studentId = dayScholarStudentId,
            customIdentifier = "CRD-LTC/2026/001-01",
            reason = "Regression: caller-supplied student-number-derived ID"
        )
        assertTrue("Caller-supplied card IDs must be rejected", customIdAttempt.isFailure)
    }



    @Test
    fun gateAndMealScannersRefreshMissingRosterOnceBeforeRetryingValidQr() = runBlocking {
        val gateDatabase = AppDatabase.createInMemory(context)
        val mealDatabase = AppDatabase.createInMemory(context)
        try {
            val gateRepository = RoomStudentRepository(gateDatabase, cloudBackend)
            gateRepository.initialize()
            gateRepository.setNetworkOnline(true)
            val gateViewModel = MainViewModel(gateRepository)
            gateViewModel.loginAs(UserRole.GATE_STAFF, "Gate Test")

            gateViewModel.handleBarcodeScan(boardingQrPayload, context)
            waitUntil { gateViewModel.currentScannedStudent.value?.id == boardingStudentId }
            assertTrue(
                "Gate must refresh a missing local card and then identify the student",
                gateViewModel.activeScanResult.value is StudentScanResult.Success
            )

            val mealRepository = RoomStudentRepository(mealDatabase, cloudBackend)
            mealRepository.initialize()
            mealRepository.setNetworkOnline(true)
            val mealViewModel = MainViewModel(mealRepository)
            mealViewModel.loginAs(UserRole.MEAL_SERVING_STAFF, "Meal Test")
            mealViewModel.verifyAndServeMeal(boardingQrPayload, context)

            waitUntil { mealViewModel.currentScannedStudent.value?.id == boardingStudentId }
            assertFalse(
                "Meal verification must not report Student Not Found after a successful roster refresh",
                mealViewModel.mealScanOutcome.value is MealVerificationResult.StudentNotFound
            )
            assertTrue(
                "The meal remains subject to school eligibility policy",
                mealViewModel.mealScanOutcome.value is MealVerificationResult.PolicyPending ||
                    mealViewModel.mealScanOutcome.value is MealVerificationResult.BlockedNoClearance
            )
            assertTrue(
                "No meal is served without policy approval",
                mealDatabase.mealRecordDao().observeAll().first().isEmpty()
            )
        } finally {
            gateDatabase.close()
            mealDatabase.close()
        }
    }


}
