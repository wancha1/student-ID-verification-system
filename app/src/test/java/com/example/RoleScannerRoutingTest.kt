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
import com.example.model.FeeStatus
import com.example.model.GateVerificationDecision
import com.example.model.MealServingStatus
import com.example.model.MealType
import com.example.model.ScanDepartment
import com.example.model.StudentScanResult
import com.example.model.UserRole
import com.example.testutil.TestCardCryptoHelper
import com.example.testutil.MainDispatcherRule
import com.example.ui.MainViewModel
import com.example.util.CardCryptoManager
import com.example.util.QrUnifiedVerifier
import com.example.util.SecurityManager
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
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
import java.security.KeyPair

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoleScannerRoutingTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private lateinit var context: Context
    private lateinit var database: AppDatabase
    private lateinit var cloudBackend: InMemoryCloudBackend
    private lateinit var syncManager: SyncManager
    private lateinit var repository: RoomStudentRepository
    private lateinit var viewModel: MainViewModel

    private lateinit var testKeyPair: KeyPair
    private lateinit var testSigner: SoftwareCardSigner
    private val studentId = "STU-ROUTING-01"
    private val cardId = "CRD-ROUTING-01"
    private lateinit var qrPayload: String

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        SecurityManager.resetForTesting(context)
        TrustedIssuerRegistry.initialize(context)
        TestCardCryptoHelper.clearTrustedIssuerFixtures()
        CardCryptoManager.resetForTesting()

        SecurityManager.provisionInitialAdmin(context, "System Admin", "1234")
        SecurityManager.setRolePin(context, UserRole.GATE_STAFF, "2222")
        SecurityManager.setRolePin(context, UserRole.MEAL_SERVING_STAFF, "3333")

        database = AppDatabase.createInMemory(context)
        cloudBackend = InMemoryCloudBackend()
        syncManager = SyncManager(database, cloudBackend)
        repository = RoomStudentRepository(database, remoteCloudDataSource = cloudBackend)
        viewModel = MainViewModel(repository)

        testKeyPair = TestCardCryptoHelper.generateKeyPair()
        testSigner = SoftwareCardSigner(testKeyPair)
        CardCryptoManager.setActiveSigner(testSigner)
        TestCardCryptoHelper.seedTrustedIssuer(testSigner.publicKey, "Authority")

        val now = System.currentTimeMillis()
        val student = StudentEntity(
            id = studentId,
            studentNumber = "LTC-2026-9001",
            name = "Grace Auma",
            firstName = "Grace",
            lastName = "Auma",
            photoUrl = null,
            accessStatus = AccessStatus.APPROVED.name,
            gradeClass = "Senior 4-Sci",
            isDayScholar = true,
            dayScholarType = DayScholarStatus.DAY_SCHOLAR_WALK.name,
            transportRoute = "North Gate",
            feesStatus = FeeStatus.CLEARED.name,
            outstandingAmount = 0.0,
            gender = "Female",
            avatarColorSeed = 42L,
            guardianName = "Auma Betty",
            guardianPhone = "+256 701 112233",
            emergencyContact = "+256 701 112233",
            homeroomTeacher = "Teacher Akello",
            academicYear = "2026",
            notes = "Routing test student",
            qrToken = "TOK-ROUTING",
            updatedAt = now,
            isDeleted = false
        )

        qrPayload = CardCryptoManager.signCardPayload(
            cardId = cardId,
            validFrom = "2026-01-01",
            validUntil = "2026-12-31",
        )

        val card = CardEntity(
            id = "crd-routing-01",
            cardIdentifier = cardId,
            studentId = studentId,
            studentNumber = "LTC-2026-9001",
            qrPayload = qrPayload,
            status = CardStatus.ACTIVE.name,
            issueDate = now,
            activationDate = now,
            deactivationDate = null,
            replacedByCardId = null,
            reason = "Active card",
            notes = "Test card",
            updatedAt = now,
            isDeleted = false
        )

        runBlocking {
            database.studentDao().insertOrUpdateStudent(student)
            database.cardDao().insertOrUpdateCard(card)
        }
    }

    @After
    fun tearDown() {
        database.close()
        CardCryptoManager.resetForTesting()
        TestCardCryptoHelper.clearTrustedIssuerFixtures()
        SecurityManager.resetForTesting(context)
    }

    @Test
    fun testGateStaffScannerFlowAndBackHandling() = runBlocking {
        // Authenticate as Gate Staff
        val authed = viewModel.authenticateAndLogin(context, UserRole.GATE_STAFF, "2222")
        assertTrue("Gate staff should authenticate with valid PIN", authed)
        assertEquals(UserRole.GATE_STAFF, viewModel.currentUser.value?.role)

        // Open scanner
        viewModel.openScanner()
        assertTrue("Scanner should be open", viewModel.isScannerOpen.value)

        // Close scanner (simulating BackHandler)
        viewModel.closeScanner()
        assertFalse("Scanner should be closed after Back navigation", viewModel.isScannerOpen.value)
    }

    @Test
    fun gateScanNeverAuthorizesMovementBeforeSchoolPolicyApproval() = runBlocking {
        val authed = viewModel.authenticateAndLogin(context, UserRole.GATE_STAFF, "2222")
        assertTrue("Gate staff should authenticate", authed)

        viewModel.handleBarcodeScan(qrPayload, context)
        val scanResult = withTimeout(5_000) { viewModel.activeScanResult.first { it != null } }
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertTrue("Expected a valid identity result, got: $scanResult", scanResult is StudentScanResult.Success)
        val result = scanResult as StudentScanResult.Success
        assertFalse("A valid identity alone must not authorize gate movement", result.isApproved)
        assertTrue("Gate movement must remain policy-pending", result.isPolicyPending)
        assertTrue(result.reason.contains("No movement authorization was issued"))
    }

    @Test
    fun manualRosterLookupShowsIdentityAndWritesPolicyPendingAudit() = runBlocking {
        assertTrue(viewModel.authenticateAndLogin(context, UserRole.GATE_STAFF, "2222"))
        viewModel.handleManualGateLookup(studentId, "FORGOT_CARD", context)
        val result = withTimeout(5_000) {
            viewModel.activeScanResult.first { it != null }
        }
        assertTrue(result is StudentScanResult.Success)
        val identity = result as StudentScanResult.Success
        assertEquals(studentId, identity.student.id)
        assertNull("Manual lookup must not claim a QR card was verified", identity.card)
        assertFalse(identity.isApproved)
        assertTrue(identity.isPolicyPending)
        assertTrue(identity.reason.contains("MANUAL_NAME_LOOKUP"))
        assertTrue(identity.reason.contains("selected_reason=FORGOT_CARD"))
        assertTrue(identity.reason.contains("no gate movement authorization was issued", ignoreCase = true))

        val logs = withTimeout(5_000) {
            repository.scanLogsFlow.first { entries -> entries.any { it.reason.contains("MANUAL_NAME_LOOKUP") } }
        }
        val log = logs.first { it.reason.contains("MANUAL_NAME_LOOKUP") }
        assertEquals(GateVerificationDecision.POLICY_PENDING, log.decision)
        assertFalse(log.isApproved)
        assertEquals(null, log.cardIdentifier)
        assertEquals("MANUAL_LOOKUP", log.qrPayload)
    }

    @Test
    fun manualRosterLookupRejectsMissingOrUnknownReason() = runBlocking {
        assertTrue(viewModel.authenticateAndLogin(context, UserRole.GATE_STAFF, "2222"))
        viewModel.handleManualGateLookup(studentId, "", context)
        assertTrue(repository.scanLogsFlow.first().isEmpty())
        assertTrue(viewModel.userFeedbackMessage.value?.contains("valid reason") == true)
    }

    @Test
    fun testMealStaffScannerFlow() = runBlocking {
        val authed = viewModel.authenticateAndLogin(context, UserRole.MEAL_SERVING_STAFF, "3333")
        assertTrue("Meal staff should authenticate", authed)

        viewModel.openMealScanner()
        assertTrue("Meal scanner should be open", viewModel.isMealScannerOpen.value)

        viewModel.closeMealScanner()
        assertFalse("Meal scanner should close on Back", viewModel.isMealScannerOpen.value)
    }

    @Test
    fun unsupportedLegacyRolesCannotAuthenticate() = runBlocking {
        assertFalse(
            "Examination role is excluded from V1",
            viewModel.authenticateAndLogin(context, UserRole.EXAMINATION_STAFF, "5555")
        )
        assertFalse(
            "Teacher role is excluded from V1",
            viewModel.authenticateAndLogin(context, UserRole.TEACHERS, "4444")
        )
    }

    @Test
    fun testSessionLockAndPersistence() {
        viewModel.loginAs(UserRole.ADMINISTRATOR, "System Admin")
        assertEquals(UserRole.ADMINISTRATOR, viewModel.currentUser.value?.role)

        // Save session
        SecurityManager.saveActiveSession(context, viewModel.currentUser.value)

        // Restore in a fresh environment
        val restored = SecurityManager.getActiveSession(context)
        assertNotNull("Session must be restored across restarts", restored)
        assertEquals(UserRole.ADMINISTRATOR, restored?.role)
        assertEquals("System Admin", restored?.name)

        // Lock session / logout
        viewModel.lockSession()
        assertNull("Current user should be null after locking", viewModel.currentUser.value)
        SecurityManager.clearActiveSession(context)
        assertNull("Restored session should be null after logout", SecurityManager.getActiveSession(context))
    }
}
