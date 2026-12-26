package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import com.example.crypto.CardDateUtils
import com.example.data.RoomStudentRepository
import com.example.model.CardStatus
import com.example.testutil.TestCardCryptoHelper
import com.example.util.CardCryptoManager
import com.example.util.QrCodeUtils
import com.example.util.QrParseResult
import com.example.data.local.StudentEntity
import com.example.data.local.StudentProfileEntity
import com.example.model.AccessStatus
import com.example.model.DayScholarStatus
import com.example.model.FeeStatus
import com.example.model.Student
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
import org.robolectric.annotation.Config
import java.util.UUID
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoomStudentProfileDatabaseTest {

    private lateinit var database: AppDatabase

    @Before
    fun setup() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = AppDatabase.createInMemory(context)
    }

    @After
    fun tearDown() {
        CardCryptoManager.clearIssuerPrivateKey()
        TestCardCryptoHelper.clearTrustedIssuerFixtures()
        database.close()
    }

    @Test
    fun testInsertAndRetrieveStudentProfile() = runBlocking {
        val studentId = UUID.randomUUID().toString()
        val profile = StudentProfileEntity(
            id = studentId,
            studentNumber = "OAK-2026-0001",
            name = "Michael Kasule",
            photoUrl = "https://images.unsplash.com/photo-1534528741775-53994a69daeb",
            accessStatus = AccessStatus.APPROVED.name,
            gradeClass = "Senior 4-A",
            isDayScholar = true,
            isFeesCleared = true,
            outstandingAmount = 0.0
        )

        database.studentProfileDao().insertOrUpdateProfile(profile)

        val retrieved = database.studentProfileDao().getProfileById(studentId)
        assertNotNull(retrieved)
        assertEquals("Michael Kasule", retrieved?.name)
        assertEquals("OAK-2026-0001", retrieved?.studentNumber)
        assertEquals(AccessStatus.APPROVED.name, retrieved?.accessStatus)
        assertTrue(retrieved!!.isAccessApproved)

        // Offline lookup by student number
        val byNumber = database.studentProfileDao().findProfileForOfflineVerification("OAK-2026-0001")
        assertNotNull(byNumber)
        assertEquals(studentId, byNumber?.id)
    }

    @Test
    fun testUpdateAccessStatusForOfflineVerification() = runBlocking {
        val studentId = UUID.randomUUID().toString()
        val profile = StudentProfileEntity(
            id = studentId,
            studentNumber = "OAK-2026-0002",
            name = "Sophia Nanteza",
            photoUrl = null,
            accessStatus = AccessStatus.RESTRICTED_FEES.name,
            gradeClass = "Senior 3-B",
            isDayScholar = true,
            isFeesCleared = false,
            outstandingAmount = 450000.0
        )

        database.studentProfileDao().insertOrUpdateProfile(profile)

        // Verify restricted initially
        val initial = database.studentProfileDao().getProfileById(studentId)
        assertEquals(AccessStatus.RESTRICTED_FEES.name, initial?.accessStatus)

        // Bursar updates status upon payment
        val now = System.currentTimeMillis()
        database.studentProfileDao().updateAccessStatus(studentId, AccessStatus.APPROVED.name, now)

        val updated = database.studentProfileDao().getProfileById(studentId)
        assertEquals(AccessStatus.APPROVED.name, updated?.accessStatus)
        assertTrue(updated!!.isAccessApproved)
    }

    @Test
    fun entryApprovalIgnoresFeesAndBoardingButRequiresAdminRegistrationApproval() {
        val approvedUnpaidBoarder = Student(
            studentNumber = "LTC-2026-GATE-001",
            firstName = "A",
            lastName = "Student",
            gradeClass = "S1",
            isDayScholar = false,
            dayScholarType = DayScholarStatus.BOARDER,
            feesStatus = FeeStatus.OUTSTANDING,
            accessStatus = AccessStatus.RESTRICTED_BOARDER,
            registrationStatus = "APPROVED"
        )
        assertTrue(approvedUnpaidBoarder.isEntryApproved)

        val pendingRegistration = approvedUnpaidBoarder.copy(registrationStatus = "PENDING")
        assertFalse(pendingRegistration.isEntryApproved)
    }

    @Test
    fun testStudentEntityWithAccessStatusAndName() = runBlocking {
        val student = Student(
            id = UUID.randomUUID().toString(),
            studentNumber = "OAK-2026-0003",
            firstName = "Daniel",
            lastName = "Okello",
            gradeClass = "Senior 2-C",
            isDayScholar = true,
            dayScholarType = DayScholarStatus.DAY_SCHOLAR_WALK,
            feesStatus = FeeStatus.CLEARED,
            outstandingAmount = 0.0,
            accessStatus = AccessStatus.APPROVED,
            photoUrl = "https://images.unsplash.com/photo-1539571696357-5a69c17a67c6"
        )

        val entity = StudentEntity.fromDomain(student)
        database.studentDao().insertOrUpdateStudent(entity)

        val retrievedEntity = database.studentDao().getStudentById(student.id)
        assertNotNull(retrievedEntity)
        assertEquals("Daniel Okello", retrievedEntity?.name)
        assertEquals(AccessStatus.APPROVED.name, retrievedEntity?.accessStatus)

        val domainStudent = retrievedEntity?.toDomain()
        assertNotNull(domainStudent)
        assertEquals(AccessStatus.APPROVED, domainStudent?.accessStatus)
        assertTrue(domainStudent!!.isEntryApproved)
    }

    @Test
    fun testPendingChangesQueueTracksOfflineOperations() = runBlocking {
        val changeId = UUID.randomUUID().toString()
        val change = com.example.data.local.PendingChangeEntity(
            changeId = changeId,
            entityType = com.example.data.local.SyncEntityType.FEE_STATUS,
            recordId = "stu-001",
            operationType = com.example.data.local.SyncOperationType.STATUS_CHANGE,
            payloadJson = "{\"feesStatus\":\"CLEARED\"}"
        )

        database.pendingChangeDao().enqueueChange(change)

        // Retired fee mutations remain stored for compatibility, but V1 does not
        // retry them or report them as active synchronization work.
        assertTrue(database.pendingChangeDao().getPendingChanges().none { it.changeId == changeId })
        assertEquals(0, database.pendingChangeDao().getPendingCount())

        val retainedItem = database.pendingChangeDao().getChangeById(changeId)
        assertNotNull(retainedItem)
        assertEquals(com.example.data.local.SyncItemStatus.PENDING, retainedItem?.status)
    }

    @Test
    fun testExistingRecordsSurviveRepositoryInitializationWithoutDestructiveWipe() = runBlocking {
        val student = Student(
            id = "test-preserved-id-01",
            studentNumber = "OAK-2026-0001",
            firstName = "Preserved",
            lastName = "Student",
            gradeClass = "Senior 1",
            isDayScholar = true,
            dayScholarType = DayScholarStatus.DAY_SCHOLAR_WALK,
            feesStatus = FeeStatus.CLEARED,
            outstandingAmount = 0.0,
            accessStatus = AccessStatus.APPROVED
        )

        database.studentDao().insertOrUpdateStudent(StudentEntity.fromDomain(student))

        val repo = com.example.data.RoomStudentRepository(database)
        repo.initialize()

        // Student must NOT be wiped
        val survivor = database.studentDao().getStudentById("test-preserved-id-01")
        assertNotNull("Student with OAK-2026-0001 must not be wiped during initialize()", survivor)
        assertEquals("Preserved Student", survivor?.name)
    }

    @Test
    fun testOfflineMutationsEnqueueDurablePendingChanges() = runBlocking {
        val repo = com.example.data.RoomStudentRepository(database)
        repo.setNetworkOnline(false)

        val student = Student(
            id = "offline-student-100",
            studentNumber = "OAK-2026-0100",
            firstName = "Amina",
            lastName = "Namubiru",
            gradeClass = "Senior 3-A",
            isDayScholar = true,
            dayScholarType = DayScholarStatus.DAY_SCHOLAR_BUS,
            feesStatus = FeeStatus.OUTSTANDING,
            outstandingAmount = 250000.0,
            accessStatus = AccessStatus.RESTRICTED_FEES
        )

        repo.addStudent(student)
        repo.updateFeeStatus(student.id, FeeStatus.CLEARED, 0.0)

        val pending = database.pendingChangeDao().getPendingChanges()
        assertTrue("Student creation must remain queued for V1 synchronization", pending.any {
            it.entityType == com.example.data.local.SyncEntityType.STUDENT &&
                it.operationType == com.example.data.local.SyncOperationType.CREATE
        })
        assertTrue("Retired fee mutations must not be retried in Version 1",
            pending.none { it.entityType == com.example.data.local.SyncEntityType.FEE_STATUS })
    }
    
    @Test
    fun testFailedPendingChangesRemainRetryableAndCounted() = runBlocking {
        val changeId = UUID.randomUUID().toString()
        database.pendingChangeDao().enqueueChange(
            com.example.data.local.PendingChangeEntity(
                changeId = changeId,
                entityType = com.example.data.local.SyncEntityType.FEE_STATUS,
                recordId = "stu-retry-001",
                operationType = com.example.data.local.SyncOperationType.STATUS_CHANGE,
                status = com.example.data.local.SyncItemStatus.FAILED,
                retryCount = 1,
                lastError = "Temporary network failure"
            )
        )

        val retryable = database.pendingChangeDao().getPendingChanges()
        assertTrue("Retired fee mutations must not be retried in Version 1",
            retryable.none { it.changeId == changeId })
        assertEquals(0, database.pendingChangeDao().getPendingCount())

        val retainedItem = database.pendingChangeDao().getChangeById(changeId)
        assertNotNull(retainedItem)
        assertEquals(com.example.data.local.SyncItemStatus.FAILED, retainedItem?.status)
    }

    @Test
    fun registrationNeverIssuesCardAndExplicitIssuanceUsesRandomIdAndAcademicYear() = runBlocking {
        TestCardCryptoHelper.configureTestKeyPair(TestCardCryptoHelper.generateKeyPair())
        val repository = RoomStudentRepository(database)
        val studentNumbers = listOf("LTC/2026/001", "2024.001", "A 12")
        val issuedIdentifiers = mutableSetOf<String>()

        studentNumbers.forEachIndexed { index, studentNumber ->
            val student = Student(
                id = "card-lifecycle-student-$index",
                studentNumber = studentNumber,
                firstName = "Test",
                lastName = "Student $index",
                gradeClass = "Senior 4",
                academicYear = "2026/2027",
                registrationStatus = "APPROVED"
            )

            val pendingCardCreatesBeforeRegistration = database.pendingChangeDao()
                .getPendingChanges()
                .count {
                    it.entityType == com.example.data.local.SyncEntityType.CARD &&
                        it.operationType == com.example.data.local.SyncOperationType.CREATE
                }

            assertTrue("Student $studentNumber should save", repository.addStudent(student).isSuccess)
            assertTrue(
                "Saving $studentNumber must not issue a card",
                repository.getCardsForStudent(student.id).isEmpty()
            )
            val pendingCardCreatesAfterRegistration = database.pendingChangeDao()
                .getPendingChanges()
                .count {
                    it.entityType == com.example.data.local.SyncEntityType.CARD &&
                        it.operationType == com.example.data.local.SyncOperationType.CREATE
                }
            assertEquals(
                "Registration for $studentNumber must not enqueue card creation",
                pendingCardCreatesBeforeRegistration,
                pendingCardCreatesAfterRegistration
            )

            val result = repository.issueCard(student.id)
            assertTrue("Explicit issuance should succeed for $studentNumber: ${result.exceptionOrNull()}", result.isSuccess)
            val card = result.getOrThrow()

            assertEquals(CardStatus.ACTIVE, card.status)
            assertTrue(card.cardIdentifier.matches(Regex("^CRD-[A-F0-9]{32}$")))
            assertFalse("Card ID must not be derived from student number", card.cardIdentifier.contains(studentNumber, ignoreCase = true))
            assertTrue("Each card identifier must be unique", issuedIdentifiers.add(card.cardIdentifier))

            val parsed = QrCodeUtils.parseQrCode(card.qrPayload)
            assertTrue("Issued QR must be a valid signed V2 payload", parsed is QrParseResult.ValidV2Card)
            parsed as QrParseResult.ValidV2Card
            assertEquals(card.cardIdentifier, parsed.cardId)
            assertEquals("2026-01-01", parsed.validFrom)
            assertEquals("2027-12-31", parsed.validUntil)
            assertEquals(CardDateUtils.TIMEZONE_ID, CardDateUtils.INSTITUTIONAL_TIMEZONE.id)
        }
    }

    @Test
    fun customCardIdentifiersAreRejectedWithoutCreatingCredentials() = runBlocking {
        TestCardCryptoHelper.configureTestKeyPair(TestCardCryptoHelper.generateKeyPair())
        val repository = RoomStudentRepository(database)
        val student = Student(
            id = "card-lifecycle-custom-id",
            studentNumber = "A 12",
            firstName = "Custom",
            lastName = "Identifier",
            gradeClass = "Senior 4",
            academicYear = "2026/2027",
            registrationStatus = "APPROVED"
        )

        assertTrue(repository.addStudent(student).isSuccess)
        val result = repository.issueCard(student.id, "A 12", "Must reject student-number card IDs")
        assertTrue("Caller-supplied identifiers must be rejected", result.isFailure)
        assertTrue(repository.getCardsForStudent(student.id).isEmpty())
    }

    @Test
    fun unapprovedRegistrationCannotReceiveCard() = runBlocking {
        TestCardCryptoHelper.configureTestKeyPair(TestCardCryptoHelper.generateKeyPair())
        val repository = RoomStudentRepository(database)
        val student = Student(
            id = "card-lifecycle-pending",
            studentNumber = "LTC/2026/002",
            firstName = "Pending",
            lastName = "Student",
            gradeClass = "Senior 4",
            registrationStatus = "PENDING"
        )

        assertTrue(repository.addStudent(student).isSuccess)
        val result = repository.issueCard(student.id)
        assertTrue("Pending registrations must be blocked from issuance", result.isFailure)
        assertTrue(repository.getCardsForStudent(student.id).isEmpty())
    }



    @Test
    fun registrationPersistsStudentProfileAndCreateOutboxIndependently() = runBlocking {
        val repository = RoomStudentRepository(database)
        repository.setNetworkOnline(false)
        val student = Student(
            id = "registration-persistence-student",
            studentNumber = "LTC-REG-TEST-001",
            firstName = "Registration",
            lastName = "Synthetic",
            gradeClass = "S1-A",
            classId = "class-s1",
            streamId = "stream-s1-a"
        )

        val result = repository.addStudent(student)

        assertTrue("Registration should save: ${result.exceptionOrNull()}", result.isSuccess)
        val stored = database.studentDao().getStudentById(student.id)
        assertNotNull(stored)
        assertEquals("LTC-REG-TEST-001", stored?.studentNumber)
        assertEquals("Registration Synthetic", stored?.name)
        assertEquals(student.id, database.studentProfileDao().getProfileById(student.id)?.id)
        val outbox = database.pendingChangeDao().getPendingChanges().filter {
            it.entityType == com.example.data.local.SyncEntityType.STUDENT && it.recordId == student.id
        }
        assertEquals(1, outbox.size)
        assertEquals(com.example.data.local.SyncOperationType.CREATE, outbox.single().operationType)
    }

    @Test
    fun editPersistsUpdatedStudentProfileAndUpdateOutboxIndependently() = runBlocking {
        val repository = RoomStudentRepository(database)
        repository.setNetworkOnline(false)
        val original = Student(
            id = "edit-persistence-student",
            studentNumber = "LTC-EDIT-TEST-001",
            firstName = "Before",
            lastName = "Edit",
            gradeClass = "S1-A",
            classId = "class-s1",
            streamId = "stream-s1-a"
        )
        database.studentDao().insertOrUpdateStudent(StudentEntity.fromDomain(original))
        database.studentProfileDao().insertOrUpdateProfile(StudentProfileEntity.fromStudent(original))

        val updated = original.copy(firstName = "After", lastName = "Update")
        val result = repository.updateStudent(updated)

        assertTrue("Edit should save: ${result.exceptionOrNull()}", result.isSuccess)
        val stored = database.studentDao().getStudentById(original.id)
        assertNotNull(stored)
        assertEquals("After Update", stored?.name)
        assertEquals("After Update", database.studentProfileDao().getProfileById(original.id)?.name)
        val outbox = database.pendingChangeDao().getPendingChanges().filter {
            it.entityType == com.example.data.local.SyncEntityType.STUDENT && it.recordId == original.id
        }
        assertEquals(1, outbox.size)
        assertEquals(com.example.data.local.SyncOperationType.UPDATE, outbox.single().operationType)
    }

    @Test
    fun bulkRegistrationPersistsOneThousandStudentsAndOutboxEntriesInOneBatch() = runBlocking {
        val repository = RoomStudentRepository(database)
        repository.setNetworkOnline(false)
        val students = (1..1_000).map { index ->
            Student(
                id = "bulk-student-$index",
                studentNumber = "LTC-BULK-${index.toString().padStart(4, '0')}",
                firstName = "Student$index",
                lastName = "Synthetic$index",
                gradeClass = "S1-A",
                classId = "class-s1",
                streamId = "stream-s1-a"
            )
        }

        val result = repository.addStudents(students)

        assertTrue("The 1,000-student local batch should save: ${result.exceptionOrNull()}", result.isSuccess)
        assertEquals(1_000, database.studentDao().getTotalStudentCount())
        assertEquals(1_000, database.pendingChangeDao().getPendingChanges().count {
            it.entityType == com.example.data.local.SyncEntityType.STUDENT
        })
        assertNotNull(database.studentProfileDao().getProfileById("bulk-student-1000"))
    }

    @Test
    fun bulkRegistrationRollsBackStudentsProfilesAndOutboxWhenLocalTransactionFails() = runBlocking {
        val repository = RoomStudentRepository(database)
        repository.setNetworkOnline(false)
        repository.testFailureInterceptor = { operation ->
            if (operation == "addStudents_afterLocalWrites") error("Synthetic transaction failure")
        }
        val students = (1..5).map { index ->
            Student(
                id = "rollback-student-$index",
                studentNumber = "LTC-ROLLBACK-$index",
                firstName = "Rollback",
                lastName = "Student$index",
                gradeClass = "S1-A",
                classId = "class-s1",
                streamId = "stream-s1-a"
            )
        }

        val result = repository.addStudents(students)

        assertTrue(result.isFailure)
        assertEquals(0, database.studentDao().getTotalStudentCount())
        assertTrue(database.pendingChangeDao().getPendingChanges().none {
            it.entityType == com.example.data.local.SyncEntityType.STUDENT
        })
        assertEquals(0, database.studentDao().getActiveCount())
    }

    @Test
    fun migration16To17PreservesStudentsAndAddsNotificationAndClassSchemas() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val databaseName = "scholink-migration-v16-${UUID.randomUUID()}.db"
        val configuration = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(databaseName)
            .callback(object : SupportSQLiteOpenHelper.Callback(16) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    db.execSQL("CREATE TABLE `students` (`id` TEXT NOT NULL, PRIMARY KEY(`id`))")
                    db.execSQL("INSERT INTO `students` (`id`) VALUES ('existing-student')")
                }

                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {
                    error("Unexpected automatic upgrade from $oldVersion to $newVersion")
                }
            })
            .build()
        val helper = FrameworkSQLiteOpenHelperFactory().create(configuration)
        try {
            val db = helper.writableDatabase
            AppDatabase.MIGRATION_16_17.migrate(db)

            fun hasTable(name: String): Boolean =
                db.query(
                    "SELECT name FROM sqlite_master WHERE type = 'table' AND name = ?",
                    arrayOf(name)
                ).use { it.moveToFirst() }

            assertTrue(hasTable("guardian_notifications"))
            assertTrue(hasTable("staff_notifications"))
            assertTrue(hasTable("school_classes_local"))
            assertTrue(hasTable("school_streams_local"))

            val studentColumns = mutableSetOf<String>()
            db.query("PRAGMA table_info(`students`)").use { cursor ->
                val nameIndex = cursor.getColumnIndexOrThrow("name")
                while (cursor.moveToNext()) studentColumns += cursor.getString(nameIndex)
            }
            assertTrue("classId must be added by the migration", "classId" in studentColumns)
            assertTrue("streamId must be added by the migration", "streamId" in studentColumns)
            assertTrue(
                "Existing student data must survive the migration",
                db.query("SELECT id FROM `students` WHERE id = ?", arrayOf("existing-student"))
                    .use { it.moveToFirst() }
            )
        } finally {
            helper.close()
            context.deleteDatabase(databaseName)
        }
    }


    @Test
    fun registrationAndEditPersistAcrossDatabaseRestartWithDurableOutbox() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val databaseName = "scholink-registration-acceptance-${UUID.randomUUID()}.db"
        val migrations = arrayOf(
            AppDatabase.MIGRATION_4_5, AppDatabase.MIGRATION_5_6,
            AppDatabase.MIGRATION_6_7, AppDatabase.MIGRATION_7_8,
            AppDatabase.MIGRATION_8_9, AppDatabase.MIGRATION_9_10,
            AppDatabase.MIGRATION_10_11, AppDatabase.MIGRATION_11_12,
            AppDatabase.MIGRATION_12_13, AppDatabase.MIGRATION_13_14,
            AppDatabase.MIGRATION_14_15, AppDatabase.MIGRATION_15_16,
            AppDatabase.MIGRATION_16_17, AppDatabase.MIGRATION_17_18
        )
        var fileDatabase = Room.databaseBuilder(context, AppDatabase::class.java, databaseName)
            .addMigrations(*migrations)
            .allowMainThreadQueries()
            .build()
        try {
            val repository = RoomStudentRepository(fileDatabase)
            repository.setNetworkOnline(false)
            val original = Student(
                id = "acceptance-registration-001",
                studentNumber = "LTC-ACCEPT-2026-001",
                firstName = "Amina",
                lastName = "Okello",
                gradeClass = "S1-A",
                classId = "class-s1",
                streamId = "stream-s1-a",
                academicYear = "2026/2027"
            )

            val registrationResult = repository.addStudent(original)
            assertTrue("Registration must save locally: ${registrationResult.exceptionOrNull()}", registrationResult.isSuccess)
            assertTrue("Registration must not issue an ID card", repository.getCardsForStudent(original.id).isEmpty())

            val edited = original.copy(
                firstName = "Amina Grace",
                lastName = "Okello",
                gradeClass = "S2-B",
                classId = "class-s2",
                streamId = "stream-s2-b",
                notes = "Edited during acceptance test"
            )
            val editResult = repository.updateStudent(edited)
            assertTrue("Student edit must save locally: ${editResult.exceptionOrNull()}", editResult.isSuccess)

            fileDatabase.close()
            fileDatabase = Room.databaseBuilder(context, AppDatabase::class.java, databaseName)
                .addMigrations(*migrations)
                .allowMainThreadQueries()
                .build()

            val persisted = fileDatabase.studentDao().getStudentById(original.id)
            assertNotNull("Student must survive database restart", persisted)
            assertEquals("Amina Grace", persisted?.firstName)
            assertEquals("S2-B", persisted?.gradeClass)
            assertEquals("class-s2", persisted?.classId)
            assertEquals("stream-s2-b", persisted?.streamId)
            assertEquals("Edited during acceptance test", persisted?.notes)

            val profile = fileDatabase.studentProfileDao().getProfileById(original.id)
            assertNotNull("Student profile must survive database restart", profile)
            assertEquals("Amina Grace Okello", profile?.name)
            assertEquals("LTC-ACCEPT-2026-001", profile?.studentNumber)

            val changes = fileDatabase.pendingChangeDao().getPendingChanges()
                .filter { it.recordId == original.id && it.entityType == com.example.data.local.SyncEntityType.STUDENT }
            assertEquals("Create and edit must both remain durably queued offline", 2, changes.size)
            assertTrue(changes.any { it.operationType == com.example.data.local.SyncOperationType.CREATE })
            assertTrue(changes.any { it.operationType == com.example.data.local.SyncOperationType.UPDATE })
            assertTrue("No card should be created by registration or editing", fileDatabase.cardDao().getCardsForStudent(original.id).isEmpty())
        } finally {
            fileDatabase.close()
            context.deleteDatabase(databaseName)
        }
    }


}
