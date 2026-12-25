package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.crypto.SoftwareCardSigner
import com.example.crypto.TrustedIssuerRegistry
import com.example.data.RoomStudentRepository
import com.example.data.local.AppDatabase
import com.example.data.local.CardEntity
import com.example.data.local.StudentEntity
import com.example.data.sync.InMemoryCloudBackend
import com.example.data.sync.SyncManager
import com.example.model.AccessStatus
import com.example.model.AuthUser
import com.example.model.CardStatus
import com.example.model.DayScholarStatus
import com.example.model.DepartmentVerificationResult
import com.example.model.ExamClearanceStatus
import com.example.model.FeeStatus
import com.example.model.GateDirection
import com.example.model.MealServingStatus
import com.example.model.MealType
import com.example.model.ScanDepartment
import com.example.model.StaffPermission
import com.example.model.UserRole
import com.example.testutil.TestCardCryptoHelper
import com.example.util.CardCryptoManager
import com.example.util.QrUnifiedVerifier
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.security.KeyPair
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MultiDepartmentScanningTest {

    private lateinit var database: AppDatabase
    private lateinit var syncManager: SyncManager
    private lateinit var testKeyPair: KeyPair
    private lateinit var testSigner: SoftwareCardSigner

    private val dayScholarStudentId = "STU-DAY-001"
    private val boarderStudentId = "STU-BRD-002"
    private val dayScholarCardId = "CRD-DAY-001"
    private val boarderCardId = "CRD-BRD-002"

    private lateinit var dayScholarQrPayload: String
    private lateinit var boarderQrPayload: String

    private val validFrom = "2026-01-01"
    private val validUntil = "2026-12-31"

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        TrustedIssuerRegistry.initialize(context)
        TestCardCryptoHelper.clearTrustedIssuerFixtures()
        CardCryptoManager.resetForTesting()

        database = AppDatabase.createInMemory(context)
        syncManager = SyncManager(database, InMemoryCloudBackend())

        testKeyPair = TestCardCryptoHelper.generateKeyPair()
        testSigner = SoftwareCardSigner(testKeyPair)
        CardCryptoManager.setActiveSigner(testSigner)
        TestCardCryptoHelper.seedTrustedIssuer(testSigner.publicKey, "Primary Test Issuer Authority")

        val now = System.currentTimeMillis()

        runBlocking {
            val dayStudent = StudentEntity(
                id = dayScholarStudentId,
                studentNumber = "LTC-2026-0001",
                name = "Daniel Okello",
                firstName = "Daniel",
                lastName = "Okello",
                photoUrl = null,
                accessStatus = AccessStatus.APPROVED.name,
                gradeClass = "Senior 4-A",
                isDayScholar = true,
                dayScholarType = DayScholarStatus.DAY_SCHOLAR_WALK.name,
                transportRoute = "Main Gate Line",
                feesStatus = FeeStatus.CLEARED.name,
                outstandingAmount = 0.0,
                gender = "Male",
                avatarColorSeed = 100L,
                guardianName = "John Okello",
                guardianPhone = "+256 772 111222",
                emergencyContact = "+256 772 111222",
                homeroomTeacher = "Mr. Obua",
                academicYear = "2026",
                notes = "Day scholar student",
                qrToken = "TOK-DAY-1",
                updatedAt = now,
                isDeleted = false
            )
            database.studentDao().insertOrUpdateStudent(dayStudent)

            val boarderStudent = StudentEntity(
                id = boarderStudentId,
                studentNumber = "LTC-2026-0002",
                name = "Sarah Achieng",
                firstName = "Sarah",
                lastName = "Achieng",
                photoUrl = null,
                accessStatus = AccessStatus.APPROVED.name,
                gradeClass = "Senior 5-Science",
                isDayScholar = false,
                dayScholarType = DayScholarStatus.BOARDER.name,
                transportRoute = "Boarding Wing",
                feesStatus = FeeStatus.OUTSTANDING.name,
                outstandingAmount = 250000.0,
                gender = "Female",
                avatarColorSeed = 200L,
                guardianName = "Grace Achieng",
                guardianPhone = "+256 772 333444",
                emergencyContact = "+256 772 333444",
                homeroomTeacher = "Ms. Akello",
                academicYear = "2026",
                notes = "Boarding student",
                qrToken = "TOK-BRD-2",
                updatedAt = now,
                isDeleted = false
            )
            database.studentDao().insertOrUpdateStudent(boarderStudent)

            dayScholarQrPayload = CardCryptoManager.signCardPayload(
                cardId = dayScholarCardId,
                validFrom = validFrom,
                validUntil = validUntil,
            )

            boarderQrPayload = CardCryptoManager.signCardPayload(
                cardId = boarderCardId,
                validFrom = validFrom,
                validUntil = validUntil,
            )

            val c1 = CardEntity(
                id = "crd-db-001",
                cardIdentifier = dayScholarCardId,
                studentId = dayScholarStudentId,
                studentNumber = "LTC-2026-0001",
                qrPayload = dayScholarQrPayload,
                status = CardStatus.ACTIVE.name,
                issueDate = now,
                activationDate = now,
                deactivationDate = null,
                replacedByCardId = null,
                reason = "Primary card",
                notes = "Day scholar card",
                updatedAt = now,
                isDeleted = false
            )
            database.cardDao().insertOrUpdateCard(c1)

            val c2 = CardEntity(
                id = "crd-db-002",
                cardIdentifier = boarderCardId,
                studentId = boarderStudentId,
                studentNumber = "LTC-2026-0002",
                qrPayload = boarderQrPayload,
                status = CardStatus.ACTIVE.name,
                issueDate = now,
                activationDate = now,
                deactivationDate = null,
                replacedByCardId = null,
                reason = "Primary card",
                notes = "Boarder card",
                updatedAt = now,
                isDeleted = false
            )
            database.cardDao().insertOrUpdateCard(c2)
        }
    }

    @After
    fun tearDown() {
        database.close()
        CardCryptoManager.resetForTesting()
        TestCardCryptoHelper.clearTrustedIssuerFixtures()
    }

    @Test
    fun pendingRegistrationDoesNotGrantMovementPermissionButIdentityRemainsVerified() = runBlocking {
        val pending = database.studentDao().getStudentById(dayScholarStudentId)!!
            .copy(registrationStatus = "PENDING")
        database.studentDao().insertOrUpdateStudent(pending)

        val repository = RoomStudentRepository(database, InMemoryCloudBackend())
        val result = repository.verifyStudentByQr(dayScholarQrPayload)

        assertTrue(result is com.example.model.StudentScanResult.Success)
        val decision = result as com.example.model.StudentScanResult.Success
        assertFalse("A valid signature must not authorize movement while registration is pending", decision.isApproved)
        assertFalse(decision.isPolicyPending)
        assertTrue(decision.reason.contains("PENDING", ignoreCase = true))
        assertTrue(decision.reason.contains("No movement authorization"))
    }

    @Test
    fun pendingRegistrationGateScanIsAuditedAsIdentityVerified() = runBlocking {
        val pending = database.studentDao().getStudentById(dayScholarStudentId)!!
            .copy(registrationStatus = "PENDING")
        database.studentDao().insertOrUpdateStudent(pending)
        val gateGuard = AuthUser(
            role = UserRole.GATE_STAFF,
            name = "Officer James",
            station = "Main Gate 1"
        )
        val result = QrUnifiedVerifier.verifyAndProcessScan(
            rawQrCode = dayScholarQrPayload,
            department = ScanDepartment.GATE,
            currentUser = gateGuard,
            database = database,
            syncManager = syncManager,
            gateDirection = GateDirection.ENTRY
        )
        assertTrue(result is DepartmentVerificationResult.Success)
        val pendingResult = result as DepartmentVerificationResult.Success
        assertTrue(pendingResult.isAllowed)
        assertFalse(pendingResult.isPolicyPending)
        assertTrue(pendingResult.statusDetail.contains("does not grant movement permission"))

        val logs = database.scanLogDao().getAllLogsFlow().first()
        val log = logs.first { it.studentId == dayScholarStudentId }
        assertEquals("IDENTITY_VERIFIED", log.decision)
        assertEquals(GateDirection.ENTRY.name, log.gateDirection)
        assertFalse(log.isApproved)
        assertEquals(null, log.feeStatus)
        assertEquals(CardStatus.ACTIVE.name, log.cardStatus)
        assertTrue(log.reason.contains("movement permission remains governed by LTC procedures", ignoreCase = true))
    }

    @Test
    fun gateIdentityVerificationIsIndependentOfBoardingAndFees() = runBlocking {
        val gateGuard = AuthUser(
            role = UserRole.GATE_STAFF,
            name = "Officer James",
            station = "Main Gate 1"
        )
        val repository = RoomStudentRepository(database, InMemoryCloudBackend())
        val legacyResult = repository.verifyStudentByQr(boarderQrPayload)
        assertTrue(legacyResult is com.example.model.StudentScanResult.Success)
        val legacyIdentity = legacyResult as com.example.model.StudentScanResult.Success
        assertFalse(legacyIdentity.isApproved)
        assertFalse(legacyIdentity.isPolicyPending)
        assertTrue(legacyIdentity.reason.contains("does not grant movement permission"))

        val gateResult = QrUnifiedVerifier.verifyAndProcessScan(
            rawQrCode = boarderQrPayload,
            department = ScanDepartment.GATE,
            currentUser = gateGuard,
            database = database,
            syncManager = syncManager,
            gateDirection = GateDirection.ENTRY
        )
        assertTrue(gateResult is DepartmentVerificationResult.Success)
        val pending = gateResult as DepartmentVerificationResult.Success
        assertTrue(pending.isAllowed)
        assertFalse(pending.isPolicyPending)
        assertTrue(pending.statusDetail.contains("does not grant movement permission"))
        assertFalse(pending.statusDetail.contains("fee", ignoreCase = true))
        assertFalse(pending.statusDetail.contains("boarder", ignoreCase = true))

        val gateLog = database.scanLogDao().getAllLogsFlow().first().first { it.studentId == boarderStudentId }
        assertEquals("IDENTITY_VERIFIED", gateLog.decision)
        assertEquals(GateDirection.ENTRY.name, gateLog.gateDirection)
        assertFalse(gateLog.isApproved)
        assertEquals(null, gateLog.feeStatus)
    }

    @Test
    fun test01_GateWorkflow_EntryAndExitRecording() = runBlocking {
        val gateGuard = AuthUser(
            role = UserRole.GATE_STAFF,
            name = "Officer James",
            station = "Main Gate 1"
        )

        // 1. Entry scan
        val entryResult = QrUnifiedVerifier.verifyAndProcessScan(
            rawQrCode = dayScholarQrPayload,
            department = ScanDepartment.GATE,
            currentUser = gateGuard,
            database = database,
            syncManager = syncManager,
            gateDirection = GateDirection.ENTRY
        )

        assertTrue(entryResult is DepartmentVerificationResult.Success)
        val successEntry = entryResult as DepartmentVerificationResult.Success
        assertTrue("Valid signed identity should be verified independently of movement permission", successEntry.isAllowed)
        assertFalse(successEntry.isPolicyPending)
        assertEquals("IDENTITY VERIFIED", successEntry.statusHeadline)
        assertEquals(GateDirection.ENTRY, successEntry.gateDirection)

        // 2. Exit scan
        val exitResult = QrUnifiedVerifier.verifyAndProcessScan(
            rawQrCode = dayScholarQrPayload,
            department = ScanDepartment.GATE,
            currentUser = gateGuard,
            database = database,
            syncManager = syncManager,
            gateDirection = GateDirection.EXIT
        )

        assertTrue(exitResult is DepartmentVerificationResult.Success)
        val successExit = exitResult as DepartmentVerificationResult.Success
        assertTrue("Exit identity check must succeed without deciding movement permission", successExit.isAllowed)
        assertFalse(successExit.isPolicyPending)
        assertEquals("IDENTITY VERIFIED", successExit.statusHeadline)
        assertEquals(GateDirection.EXIT, successExit.gateDirection)

        // 3. Both directions are audit records, not authorization decisions.
        val logs = database.scanLogDao().getAllLogsFlow().first()
        assertEquals(2, logs.size)
        assertTrue(logs.all { it.decision == "IDENTITY_VERIFIED" && !it.isApproved })
        assertEquals(setOf("ENTRY", "EXIT"), logs.mapNotNull { it.gateDirection }.toSet())
        assertTrue(logs.all { it.gateLocation == "Main Gate 1" })
    }

    

@Test
    fun test02_MealsWorkflow_RemainsPendingUntilPolicyApproved() = runBlocking {
        val mealStaff = AuthUser(
            role = UserRole.MEAL_SERVING_STAFF,
            name = "Chef Mary",
            station = "Main Dining Hall"
        )

        val cases = listOf(
            dayScholarQrPayload to MealType.LUNCH,
            dayScholarQrPayload to MealType.DINNER,
            boarderQrPayload to MealType.LUNCH,
            boarderQrPayload to MealType.DINNER,
            boarderQrPayload to MealType.BREAKFAST
        )
        for ((payload, mealType) in cases) {
            val result = QrUnifiedVerifier.verifyAndProcessScan(
                rawQrCode = payload,
                department = ScanDepartment.MEALS,
                currentUser = mealStaff,
                database = database,
                syncManager = syncManager,
                mealType = mealType
            )
            assertTrue(result is DepartmentVerificationResult.Success)
            val success = result as DepartmentVerificationResult.Success
            assertFalse(success.isAllowed)
            assertTrue(success.isPolicyPending)
            assertEquals(MealServingStatus.POLICY_PENDING, success.mealStatus)
        }
    }

    

    @Test
    fun test03_MealsWorkflow_NoUnapprovedMealRecordsArePersisted() = runBlocking {
        val mealStaff = AuthUser(
            role = UserRole.MEAL_SERVING_STAFF,
            name = "Chef Mary",
            station = "Main Dining Hall"
        )
        val result = QrUnifiedVerifier.verifyAndProcessScan(
            rawQrCode = dayScholarQrPayload,
            department = ScanDepartment.MEALS,
            currentUser = mealStaff,
            database = database,
            syncManager = syncManager,
            mealType = MealType.LUNCH
        )
        assertTrue(result is DepartmentVerificationResult.Success)
        assertTrue((result as DepartmentVerificationResult.Success).isPolicyPending)
        assertTrue(database.mealRecordDao().observeAll().first().isEmpty())
    }

@Test
    fun test04_ClassroomAttendance_RollCallAndDuplicatePrevention() = runBlocking {
        val teacher = AuthUser(
            role = UserRole.TEACHERS,
            name = "Tr. Paul Okot",
            station = "Senior 4 Classroom"
        )

        // Mark present in Lesson 1
        val att1 = QrUnifiedVerifier.verifyAndProcessScan(
            rawQrCode = dayScholarQrPayload,
            department = ScanDepartment.ATTENDANCE,
            currentUser = teacher,
            database = database,
            syncManager = syncManager,
            attendanceSubject = "Mathematics",
            attendanceSessionName = "Morning Lesson 1"
        )
        assertTrue(att1 is DepartmentVerificationResult.Success)
        assertTrue((att1 as DepartmentVerificationResult.Success).isAllowed)

        // Duplicate scan in the same session and lesson date
        val attDup = QrUnifiedVerifier.verifyAndProcessScan(
            rawQrCode = dayScholarQrPayload,
            department = ScanDepartment.ATTENDANCE,
            currentUser = teacher,
            database = database,
            syncManager = syncManager,
            attendanceSubject = "Mathematics",
            attendanceSessionName = "Morning Lesson 1"
        )
        assertTrue("Duplicate attendance must be blocked", attDup is DepartmentVerificationResult.DuplicateAction)

        // Distinct session on the same day is permitted
        val att2 = QrUnifiedVerifier.verifyAndProcessScan(
            rawQrCode = dayScholarQrPayload,
            department = ScanDepartment.ATTENDANCE,
            currentUser = teacher,
            database = database,
            syncManager = syncManager,
            attendanceSubject = "Physics",
            attendanceSessionName = "Afternoon Lesson 4"
        )
        assertTrue(att2 is DepartmentVerificationResult.Success)
        assertTrue((att2 as DepartmentVerificationResult.Success).isAllowed)
    }

    @Test
    fun test05_Examinations_RemainPendingUntilPolicyApproved() = runBlocking {
        val examOfficer = AuthUser(
            role = UserRole.EXAMINATION_STAFF,
            name = "Invigilator Jane",
            station = "Main Hall"
        )

        for (payload in listOf(dayScholarQrPayload, boarderQrPayload)) {
            val result = QrUnifiedVerifier.verifyAndProcessScan(
                rawQrCode = payload,
                department = ScanDepartment.EXAMINATIONS,
                currentUser = examOfficer,
                database = database,
                syncManager = syncManager,
                examCode = "UNEB-UCE-2026"
            )
            assertTrue(result is DepartmentVerificationResult.Success)
            val success = result as DepartmentVerificationResult.Success
            assertFalse(success.isAllowed)
            assertTrue(success.isPolicyPending)
            assertEquals(ExamClearanceStatus.POLICY_PENDING, success.examStatus)
        }
    }

    

@Test
    fun test06_PermissionDenied_RoleMismatch() = runBlocking {
        // Teacher tries to scan for gate entry
        val teacher = AuthUser(
            role = UserRole.TEACHERS,
            name = "Tr. Paul Okot",
            station = "Classroom"
        )

        val deniedGate = QrUnifiedVerifier.verifyAndProcessScan(
            rawQrCode = dayScholarQrPayload,
            department = ScanDepartment.GATE,
            currentUser = teacher,
            database = database,
            syncManager = syncManager
        )
        assertTrue(deniedGate is DepartmentVerificationResult.PermissionDenied)
        assertEquals(StaffPermission.VERIFY_GATE_ACCESS, (deniedGate as DepartmentVerificationResult.PermissionDenied).requiredPermission)

        // Gate guard tries to scan for dining hall meals
        val gateGuard = AuthUser(
            role = UserRole.GATE_STAFF,
            name = "Guard James",
            station = "Gate"
        )
        val deniedMeals = QrUnifiedVerifier.verifyAndProcessScan(
            rawQrCode = dayScholarQrPayload,
            department = ScanDepartment.MEALS,
            currentUser = gateGuard,
            database = database,
            syncManager = syncManager
        )
        assertTrue(deniedMeals is DepartmentVerificationResult.PermissionDenied)
        assertEquals(StaffPermission.RECORD_MEALS, (deniedMeals as DepartmentVerificationResult.PermissionDenied).requiredPermission)
    }

    @Test
    fun test07_InvalidQr_Rejection() = runBlocking {
        val gateGuard = AuthUser(
            role = UserRole.GATE_STAFF,
            name = "Guard James",
            station = "Gate"
        )

        // Bare student ID is rejected
        val bareIdResult = QrUnifiedVerifier.verifyAndProcessScan(
            rawQrCode = "LTC-2026-0001",
            department = ScanDepartment.GATE,
            currentUser = gateGuard,
            database = database,
            syncManager = syncManager
        )
        assertTrue(bareIdResult is DepartmentVerificationResult.InvalidCredential)

        // Unsigned legacy format is rejected
        val legacyResult = QrUnifiedVerifier.verifyAndProcessScan(
            rawQrCode = "LTC:STU:LTC-2026-0001:TOK-DAY-1",
            department = ScanDepartment.GATE,
            currentUser = gateGuard,
            database = database,
            syncManager = syncManager
        )
        assertTrue(legacyResult is DepartmentVerificationResult.InvalidCredential)
    }

    @Test
    fun gatePolicyAndAuditAreIndependentOfStudentFeeStatus() = runBlocking {
        val gateOfficer = AuthUser(
            role = UserRole.GATE_STAFF,
            name = "Officer James",
            station = "Main Gate 1"
        )
        val original = database.studentDao().getStudentById(dayScholarStudentId)
            ?: throw AssertionError("Day scholar fixture missing")

        for ((feeStatus, outstandingAmount) in listOf(
            FeeStatus.CLEARED to 0.0,
            FeeStatus.OUTSTANDING to 480000.0
        )) {
            database.studentDao().insertOrUpdateStudent(
                original.copy(
                    feesStatus = feeStatus.name,
                    outstandingAmount = outstandingAmount
                )
            )

            val result = QrUnifiedVerifier.verifyAndProcessScan(
                rawQrCode = dayScholarQrPayload,
                department = ScanDepartment.GATE,
                currentUser = gateOfficer,
                database = database,
                syncManager = syncManager,
                gateDirection = GateDirection.ENTRY
            )

            assertTrue("A valid signed identity should be recognized for $feeStatus", result is DepartmentVerificationResult.Success)
            val pending = result as DepartmentVerificationResult.Success
            assertTrue("Identity verification must not depend on fee status ($feeStatus)", pending.isAllowed)
            assertFalse("Gate identity verification is not policy pending ($feeStatus)", pending.isPolicyPending)

            val log = database.scanLogDao().getAllLogsFlow().first()
                .filter { it.studentId == dayScholarStudentId }
                .maxByOrNull { it.timestamp }
                ?: throw AssertionError("Gate audit record missing for $feeStatus")
            assertEquals("IDENTITY_VERIFIED", log.decision)
            assertEquals(GateDirection.ENTRY.name, log.gateDirection)
            assertFalse(log.isApproved)
            assertEquals("Gate audit must not copy student fee status", null, log.feeStatus)
            assertTrue("Gate audit reason must not derive a decision from fees", !log.reason.contains("fee", ignoreCase = true))
        }
    }

}
