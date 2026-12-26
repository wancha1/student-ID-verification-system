package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.crypto.TrustedIssuerRegistry
import com.example.data.MockStudentRepository
import com.example.testutil.TestCardCryptoHelper
import com.example.testutil.MainDispatcherRule
import com.example.model.CardStatus
import com.example.model.DayScholarStatus
import com.example.model.FeeStatus
import com.example.model.GateDirection
import com.example.model.GateVerificationDecision
import com.example.model.ScanLog
import com.example.model.Student
import com.example.model.StudentScanResult
import com.example.model.UserRole
import com.example.ui.MainViewModel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ExampleRobolectricTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private lateinit var repository: MockStudentRepository
    private lateinit var viewModel: MainViewModel

    @Before
    fun setup() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        TrustedIssuerRegistry.initialize(context)
        val testKeyPair = TestCardCryptoHelper.generateKeyPair()
        TestCardCryptoHelper.configureTestKeyPair(testKeyPair)
        repository = MockStudentRepository.getInstance()
        runBlocking {
            repository.resetToSampleData()
            repository.clearScanLogs()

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
            repository.addStudent(s1)
            repository.addStudent(s2)
            repository.issueCard(s1.id, null, "Initial card")
            repository.issueCard(s2.id, null, "Initial card")
        }
        viewModel = MainViewModel(repository)
    }

    @Test
    fun testAppNameString() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val appName = context.getString(R.string.app_name)
        assertEquals("Scholink", appName)
        val installedLabel = context.applicationInfo.loadLabel(context.packageManager).toString()
        assertEquals(BuildConfig.SCHOLINK_SCHOOL_NAME, installedLabel)
    }

    @Test
    fun testStudentQrLookup() = runBlocking {
        val student = repository.getStudentByStudentNumber("OAK-2026-0001")!!
        val card = repository.getActiveCardForStudent(student.id)!!

        // Legacy format must be rejected in V2 production path
        val legacyScan = repository.verifyStudentByQr("OAKRIDGE:STU:OAK-2026-0001")
        assertTrue("Legacy OAKRIDGE format must be rejected", legacyScan is StudentScanResult.InvalidQr)

        // Authenticated V2 payload scan
        val scanResult = repository.verifyStudentByQr(card.qrPayload)
        assertTrue(scanResult is StudentScanResult.Success)
        val verifiedStudent = (scanResult as StudentScanResult.Success).student
        assertNotNull(verifiedStudent)
        assertEquals("Michael", verifiedStudent.firstName)
        assertEquals("Senior 4-A", verifiedStudent.gradeClass)
        assertTrue(verifiedStudent.isDayScholar)
        assertEquals(FeeStatus.CLEARED, verifiedStudent.feesStatus)
        assertFalse("A valid identity must remain policy-pending until LTC approves gate policy", scanResult.isApproved)
        assertTrue(scanResult.isPolicyPending)
    }

    @Test
    fun testOutstandingStudentEntryNotApproved() = runBlocking {
        val student = repository.getStudentByStudentNumber("OAK-2026-0002")!!
        val card = repository.getActiveCardForStudent(student.id)!!

        val scanResult = repository.verifyStudentByQr(card.qrPayload)
        assertTrue(scanResult is StudentScanResult.Success)
        val success = scanResult as StudentScanResult.Success
        assertEquals("Sophia", success.student.firstName)
        assertEquals(FeeStatus.OUTSTANDING, success.student.feesStatus)
        assertFalse("Outstanding fee student must NOT be approved for entry", success.isApproved)
    }

    @Test
    fun testCardLifecycle_ReportLostAndReplacement() = runBlocking {
        val studentNumber = "OAK-2026-0001"
        val student = repository.getStudentByStudentNumber(studentNumber)
        assertNotNull(student)

        val activeCard = repository.getActiveCardForStudent(student!!.id)
        assertNotNull(activeCard)
        assertEquals(CardStatus.ACTIVE, activeCard!!.status)

        // 1. Initial scan verifies identity; it does not authorize gate movement.
        val scanResult1 = repository.verifyStudentByQr(activeCard.qrPayload)
        assertTrue(scanResult1 is StudentScanResult.Success)
        assertFalse((scanResult1 as StudentScanResult.Success).isApproved)
        assertTrue(scanResult1.isPolicyPending)

        // 2. Report card lost
        val reportResult = repository.reportCardLost(student.id, activeCard.id, "Student lost wallet on campus")
        assertTrue(reportResult.isSuccess)

        // 3. Scan now returns CardInactive (Denied entry) - NO fallback to any other card!
        val scanResult2 = repository.verifyStudentByQr(activeCard.qrPayload)
        assertTrue("Scanning lost card must yield CardInactive", scanResult2 is StudentScanResult.CardInactive)
        val inactiveResult = scanResult2 as StudentScanResult.CardInactive
        assertEquals(CardStatus.LOST, inactiveResult.cardStatus)

        // 4. Issue replacement card
        val replacementResult = repository.issueReplacementCard(student.id, activeCard.id, "Badge replacement")
        assertTrue(replacementResult.isSuccess)
        val newCard = replacementResult.getOrThrow()
        assertEquals(CardStatus.ACTIVE, newCard.status)

        // 5. Replacement card verifies identity, while movement remains policy-pending.
        val scanResult3 = repository.verifyStudentByQr(newCard.qrPayload)
        assertTrue(scanResult3 is StudentScanResult.Success)
        assertFalse((scanResult3 as StudentScanResult.Success).isApproved)
        assertTrue(scanResult3.isPolicyPending)

        // 6. Old lost card remains inactive and cannot gain access
        val oldCardRescan = repository.verifyStudentByQr(activeCard.qrPayload)
        assertTrue(oldCardRescan is StudentScanResult.CardInactive)
    }

    @Test
    fun testFeeStatusDoesNotAuthorizeGateMovement() = runBlocking {
        val studentNumber = "OAK-2026-0002"
        val initialStudent = repository.getStudentByStudentNumber(studentNumber)
        assertNotNull(initialStudent)
        assertTrue("Registration approval indicator must not depend on fee status", initialStudent!!.isEntryApproved)

        val card = repository.getActiveCardForStudent(initialStudent.id)!!

        // Admin clears the student's fees
        val updateResult = repository.updateFeeStatus(initialStudent.id, FeeStatus.CLEARED)
        assertTrue(updateResult.isSuccess)

        // Clearing fees changes the finance record, not the gate movement policy.
        val scanResult1 = repository.verifyStudentByQr(card.qrPayload)
        assertTrue(scanResult1 is StudentScanResult.Success)
        assertFalse((scanResult1 as StudentScanResult.Success).isApproved)
        assertTrue(scanResult1.isPolicyPending)

        // Reinstating an outstanding balance must leave the gate decision unchanged.
        repository.updateFeeStatus(initialStudent.id, FeeStatus.OUTSTANDING, 480000.0)
        val scanResult2 = repository.verifyStudentByQr(card.qrPayload)
        assertTrue(scanResult2 is StudentScanResult.Success)
        assertFalse((scanResult2 as StudentScanResult.Success).isApproved)
        assertTrue(scanResult2.isPolicyPending)
    }

    @Test
    fun testAdminAddAndRemoveStudent() = runBlocking {
        val newStudent = Student(
            id = UUID.randomUUID().toString(),
            studentNumber = "OAK-2026-0099",
            firstName = "Lucas",
            lastName = "Vance",
            gradeClass = "Senior 3-C",
            dayScholarType = DayScholarStatus.DAY_SCHOLAR_BUS,
            feesStatus = FeeStatus.CLEARED,
            outstandingAmount = 0.0,
            guardianName = "Patricia Vance",
            guardianPhone = "+256 772 349112",
            homeroomTeacher = "Mr. Henderson",
            transportRoute = "North Gate • Route #5"
        )

        val addResult = repository.addStudent(newStudent)
        assertTrue(addResult.isSuccess)
        assertNull("Registration must not issue a card automatically", repository.getActiveCardForStudent(newStudent.id))

        val issued = repository.issueCard(newStudent.id, null, "Initial card")
        assertTrue(issued.isSuccess)
        val card = issued.getOrThrow()

        val scanResult = repository.verifyStudentByQr(card.qrPayload)
        assertTrue(scanResult is StudentScanResult.Success)
        val retrieved = (scanResult as StudentScanResult.Success).student
        assertEquals("Lucas", retrieved.firstName)
        assertFalse("Issuing a card does not approve registration or gate movement", scanResult.isApproved)
        assertTrue(scanResult.isPolicyPending)

        // Delete student
        val deleteResult = repository.deleteStudent(newStudent.id)
        assertTrue(deleteResult.isSuccess)

        val afterDelete = repository.verifyStudentByQr(card.qrPayload)
        assertTrue(afterDelete is StudentScanResult.StudentNotFound)
    }

    @Test
    fun testGuardScanWorkflowAndAuditLogging() = runBlocking {
        viewModel.loginAs(UserRole.GATE_STAFF)
        assertEquals("Gate staff session must be authorized before scanning", UserRole.GATE_STAFF, viewModel.currentUser.value?.role)

        val s1 = repository.getStudentByStudentNumber("OAK-2026-0001")!!
        val card1 = repository.getActiveCardForStudent(s1.id)!!

        val s2 = repository.getStudentByStudentNumber("OAK-2026-0002")!!
        val card2 = repository.getActiveCardForStudent(s2.id)!!

        // Scan cleared student
        viewModel.handleBarcodeScan(card1.qrPayload)
        val clearedResult = withTimeout(5_000) {
            viewModel.activeScanResult.first { it is StudentScanResult.Success && it.student.id == s1.id }
        }
        assertNotNull(clearedResult)
        assertTrue(clearedResult is StudentScanResult.Success && !clearedResult.isApproved && !clearedResult.isPolicyPending && clearedResult.isIdentityVerified)
        assertNull(viewModel.scanError.value)

        // Scan outstanding student
        viewModel.handleBarcodeScan(card2.qrPayload)
        val outstandingResult = withTimeout(5_000) {
            viewModel.activeScanResult.first { it is StudentScanResult.Success && it.student.id == s2.id }
        }
        assertNotNull(outstandingResult)
        assertTrue(outstandingResult is StudentScanResult.Success && !outstandingResult.isApproved && !outstandingResult.isPolicyPending && outstandingResult.isIdentityVerified)

        // Scan invalid barcode format
        viewModel.handleBarcodeScan("NON_SCHOOL_BARCODE_XYZ")
        val invalidResult = withTimeout(5_000) {
            viewModel.activeScanResult.first { it is StudentScanResult.InvalidQr }
        }
        assertNotNull(invalidResult)
        assertTrue(invalidResult is StudentScanResult.InvalidQr)

        // Verify logs contain all scans (newest first)
        val logs = repository.scanLogsFlow.first()
        assertEquals(3, logs.size)
        assertEquals(GateVerificationDecision.INVALID_QR, logs[0].decision)
        assertEquals(GateVerificationDecision.IDENTITY_VERIFIED, logs[1].decision)
        assertEquals(GateDirection.ENTRY, logs[1].gateDirection)
        assertEquals(GateVerificationDecision.IDENTITY_VERIFIED, logs[2].decision)
        assertEquals(GateDirection.ENTRY, logs[2].gateDirection)
    }
}
