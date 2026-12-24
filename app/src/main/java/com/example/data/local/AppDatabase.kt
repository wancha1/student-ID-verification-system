package com.example.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        StudentEntity::class,
        StudentProfileEntity::class,
        CardEntity::class,
        ScanLogEntity::class,
        SyncMetadataEntity::class,
        PendingChangeEntity::class,
        MealRecordEntity::class,
        AttendanceRecordEntity::class,
        ExamExceptionEntity::class,
        MealEligibilityEntity::class,
        MealResolutionAuditEntity::class,
        GuardianNotificationEntity::class,
        StaffNotificationEntity::class,
        SchoolClassEntity::class,
        SchoolStreamEntity::class
    ],
    version = 18,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {

    abstract fun studentDao(): StudentDao
    abstract fun studentProfileDao(): StudentProfileDao
    abstract fun cardDao(): CardDao
    abstract fun scanLogDao(): ScanLogDao
    abstract fun syncMetadataDao(): SyncMetadataDao
    abstract fun pendingChangeDao(): PendingChangeDao
    abstract fun mealRecordDao(): MealRecordDao
    abstract fun attendanceRecordDao(): AttendanceRecordDao
    abstract fun examExceptionDao(): ExamExceptionDao
    abstract fun mealEligibilityDao(): MealEligibilityDao
    abstract fun mealResolutionAuditDao(): MealResolutionAuditDao
    abstract fun guardianNotificationDao(): GuardianNotificationDao
    abstract fun staffNotificationDao(): StaffNotificationDao
    abstract fun schoolClassDao(): SchoolClassDao

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        /**
         * Non-destructive migration from Version 4 to Version 5:
         * Adds `qrToken` column with default empty string to `students` table.
         */
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `students` ADD COLUMN `qrToken` TEXT NOT NULL DEFAULT ''")
            }
        }

        /**
         * Non-destructive migration from Version 5 to Version 6:
         * Adds `pending_changes` table and indices for offline-first change tracking queue.
         */
        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `pending_changes` (
                        `changeId` TEXT NOT NULL,
                        `entityType` TEXT NOT NULL,
                        `recordId` TEXT NOT NULL,
                        `operationType` TEXT NOT NULL,
                        `payloadJson` TEXT,
                        `status` TEXT NOT NULL,
                        `retryCount` INTEGER NOT NULL,
                        `lastError` TEXT,
                        `createdAt` INTEGER NOT NULL,
                        `lastAttemptAt` INTEGER,
                        PRIMARY KEY(`changeId`)
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_pending_changes_status` ON `pending_changes` (`status`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_pending_changes_createdAt` ON `pending_changes` (`createdAt`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_pending_changes_entityType_recordId` ON `pending_changes` (`entityType`, `recordId`)")
            }
        }

        /**
         * Non-destructive migration from Version 6 to Version 7:
         * Adds multi-department operational tables:
         * 1. `meal_records` with unique constraint on (studentId, mealType, mealDate)
         * 2. `attendance_records` with unique constraint on (studentId, lessonDate, sessionName)
         * 3. `exam_exceptions` with unique constraint on (studentId, examCode)
         */
        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // 1. Meal records table
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `meal_records` (
                        `id` TEXT NOT NULL,
                        `studentId` TEXT NOT NULL,
                        `studentNumber` TEXT NOT NULL,
                        `studentName` TEXT NOT NULL,
                        `gradeClass` TEXT NOT NULL,
                        `mealType` TEXT NOT NULL,
                        `mealDate` TEXT NOT NULL,
                        `timestamp` INTEGER NOT NULL,
                        `serverName` TEXT NOT NULL,
                        `status` TEXT NOT NULL,
                        `notes` TEXT NOT NULL DEFAULT '',
                        `isSyncedToCloud` INTEGER NOT NULL DEFAULT 0,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_meal_records_studentId_mealType_mealDate` ON `meal_records` (`studentId`, `mealType`, `mealDate`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_meal_records_mealDate` ON `meal_records` (`mealDate`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_meal_records_isSyncedToCloud` ON `meal_records` (`isSyncedToCloud`)")

                // 2. Attendance records table
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `attendance_records` (
                        `id` TEXT NOT NULL,
                        `studentId` TEXT NOT NULL,
                        `studentNumber` TEXT NOT NULL,
                        `studentName` TEXT NOT NULL,
                        `gradeClass` TEXT NOT NULL,
                        `subject` TEXT NOT NULL,
                        `sessionName` TEXT NOT NULL,
                        `lessonDate` TEXT NOT NULL,
                        `timestamp` INTEGER NOT NULL,
                        `teacherName` TEXT NOT NULL,
                        `isPresent` INTEGER NOT NULL,
                        `notes` TEXT NOT NULL DEFAULT '',
                        `isCorrection` INTEGER NOT NULL DEFAULT 0,
                        `correctedBy` TEXT,
                        `isSyncedToCloud` INTEGER NOT NULL DEFAULT 0,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_attendance_records_studentId_lessonDate_sessionName` ON `attendance_records` (`studentId`, `lessonDate`, `sessionName`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_attendance_records_gradeClass_lessonDate` ON `attendance_records` (`gradeClass`, `lessonDate`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_attendance_records_isSyncedToCloud` ON `attendance_records` (`isSyncedToCloud`)")

                // 3. Examination exceptions table
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `exam_exceptions` (
                        `id` TEXT NOT NULL,
                        `studentId` TEXT NOT NULL,
                        `studentNumber` TEXT NOT NULL,
                        `studentName` TEXT NOT NULL,
                        `examCode` TEXT NOT NULL,
                        `requestedByBursar` TEXT NOT NULL,
                        `recommendationReason` TEXT NOT NULL,
                        `isApproved` INTEGER NOT NULL,
                        `approvedByHeadTeacher` TEXT,
                        `requestedAt` INTEGER NOT NULL,
                        `approvedAt` INTEGER,
                        `isSyncedToCloud` INTEGER NOT NULL DEFAULT 0,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_exam_exceptions_studentId_examCode` ON `exam_exceptions` (`studentId`, `examCode`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_exam_exceptions_isApproved` ON `exam_exceptions` (`isApproved`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_exam_exceptions_isSyncedToCloud` ON `exam_exceptions` (`isSyncedToCloud`)")
            }
        }

        /** Non-destructive migration adding explicit exam exception decision state. */
        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `exam_exceptions` ADD COLUMN `decisionStatus` TEXT NOT NULL DEFAULT 'PENDING'")
                db.execSQL("ALTER TABLE `exam_exceptions` ADD COLUMN `decisionReason` TEXT")
                db.execSQL("ALTER TABLE `exam_exceptions` ADD COLUMN `updatedAt` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("UPDATE `exam_exceptions` SET `decisionStatus` = 'APPROVED' WHERE `isApproved` = 1")
                db.execSQL("UPDATE `exam_exceptions` SET `updatedAt` = COALESCE(`approvedAt`, `requestedAt`)")
            }
        }

        /** Non-destructive migration adding the last server-confirmed meal entitlement snapshot. */
        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `meal_entitlements` (
                        `schoolId` TEXT NOT NULL,
                        `studentId` TEXT NOT NULL,
                        `mealType` TEXT NOT NULL,
                        `isEligible` INTEGER NOT NULL,
                        `effectiveFrom` TEXT NOT NULL,
                        `effectiveUntil` TEXT,
                        `updatedBy` TEXT NOT NULL,
                        `updatedAt` TEXT NOT NULL,
                        `lastSyncedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`schoolId`, `studentId`, `mealType`)
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_meal_entitlements_schoolId_studentId` ON `meal_entitlements` (`schoolId`, `studentId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_meal_entitlements_schoolId_mealType` ON `meal_entitlements` (`schoolId`, `mealType`)")
            }
        }

        /** Adds a persistent terminal state for meal records rejected as a different-device duplicate. */
        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `meal_records` ADD COLUMN `syncConflict` INTEGER NOT NULL DEFAULT 0")
            }
        }

        /** Adds the server approval state; existing local roster rows remain approved. */
        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `students` ADD COLUMN `registrationStatus` TEXT NOT NULL DEFAULT 'APPROVED'")
            }
        }

        /** Adds durable per-meal server rejection state and its displayable reason. */
        val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `meal_records` ADD COLUMN `syncStatus` TEXT NOT NULL DEFAULT 'PENDING'")
                db.execSQL("ALTER TABLE `meal_records` ADD COLUMN `syncError` TEXT")
                db.execSQL("UPDATE `meal_records` SET `syncStatus` = 'SYNCED' WHERE `isSyncedToCloud` = 1 AND `syncConflict` = 0")
                db.execSQL("UPDATE `meal_records` SET `syncStatus` = 'DUPLICATE_CONFLICT' WHERE `syncConflict` = 1")
            }
        }

        /** Adds bounded retry scheduling and an append-only local meal-resolution audit. */
        val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `meal_records` ADD COLUMN `retryCount` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `meal_records` ADD COLUMN `nextRetryAt` INTEGER")
                db.execSQL("ALTER TABLE `meal_records` ADD COLUMN `needsAttention` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS `meal_resolution_audit` (
                        `id` TEXT NOT NULL,
                        `mealRecordId` TEXT NOT NULL,
                        `action` TEXT NOT NULL,
                        `actorName` TEXT NOT NULL,
                        `actorRole` TEXT NOT NULL,
                        `occurredAt` INTEGER NOT NULL,
                        `correctionSummary` TEXT,
                        PRIMARY KEY(`id`)
                    )
                """.trimIndent())
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_meal_resolution_audit_mealRecordId` ON `meal_resolution_audit` (`mealRecordId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_meal_resolution_audit_occurredAt` ON `meal_resolution_audit` (`occurredAt`)")
            }
        }

        /** Persists the server-issued rejection receipt ID alongside the local rejected meal. */
        val MIGRATION_13_14 = object : Migration(13, 14) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `meal_records` ADD COLUMN `rejectionReceiptId` TEXT")
            }
        }

        /** Retains the server rejection receipt reference in the local resolution audit. */
        val MIGRATION_14_15 = object : Migration(14, 15) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `meal_resolution_audit` ADD COLUMN `rejectionReceiptId` TEXT")
            }
        }

        /** Allows a corrected/requeued meal to find its audit via either the rejected or replacement ID. */
        val MIGRATION_15_16 = object : Migration(15, 16) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `meal_resolution_audit` ADD COLUMN `resolvedMealRecordId` TEXT")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_meal_resolution_audit_resolvedMealRecordId` ON `meal_resolution_audit` (`resolvedMealRecordId`)")
            }
        }


        /** Persists guardian alert history and role-scoped staff notifications without discarding v16 data. */
        val MIGRATION_16_17 = object : Migration(16, 17) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS `guardian_notifications` (
                        `id` TEXT NOT NULL, `studentId` TEXT NOT NULL, `studentNumber` TEXT NOT NULL,
                        `studentName` TEXT NOT NULL, `guardianName` TEXT NOT NULL, `guardianPhone` TEXT NOT NULL,
                        `type` TEXT NOT NULL, `channel` TEXT NOT NULL, `message` TEXT NOT NULL,
                        `timestamp` INTEGER NOT NULL, `isDelivered` INTEGER NOT NULL, `gateLocation` TEXT NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                """.trimIndent())
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_guardian_notifications_timestamp` ON `guardian_notifications` (`timestamp`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_guardian_notifications_studentId` ON `guardian_notifications` (`studentId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_guardian_notifications_type` ON `guardian_notifications` (`type`)")

                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS `staff_notifications` (
                        `id` TEXT NOT NULL, `eventId` TEXT NOT NULL, `recipientRole` TEXT NOT NULL,
                        `category` TEXT NOT NULL, `title` TEXT NOT NULL, `message` TEXT NOT NULL,
                        `severity` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `isRead` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                """.trimIndent())
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_staff_notifications_recipientRole_createdAt` ON `staff_notifications` (`recipientRole`, `createdAt`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_staff_notifications_recipientRole_isRead` ON `staff_notifications` (`recipientRole`, `isRead`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_staff_notifications_eventId` ON `staff_notifications` (`eventId`)")
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS school_classes_local (
                        id TEXT NOT NULL PRIMARY KEY,
                        schoolId TEXT NOT NULL,
                        name TEXT NOT NULL,
                        academicLevel TEXT NOT NULL,
                        isActive INTEGER NOT NULL DEFAULT 1,
                        updatedAt INTEGER NOT NULL
                    )
                """.trimIndent())
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_school_classes_local_schoolId_name ON school_classes_local (schoolId, name)")
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS school_streams_local (
                        id TEXT NOT NULL PRIMARY KEY,
                        schoolId TEXT NOT NULL,
                        classId TEXT NOT NULL,
                        name TEXT NOT NULL,
                        isActive INTEGER NOT NULL DEFAULT 1,
                        updatedAt INTEGER NOT NULL
                    )
                """.trimIndent())
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_school_streams_local_schoolId_classId_name ON school_streams_local (schoolId, classId, name)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_school_streams_local_classId_isActive ON school_streams_local (classId, isActive)")
                db.execSQL("ALTER TABLE students ADD COLUMN classId TEXT")
                db.execSQL("ALTER TABLE students ADD COLUMN streamId TEXT")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_students_classId_streamId ON students (classId, streamId)")
            }
        }

        /** Adds nullable direction to new Gate audit records; legacy rows remain UNKNOWN (null). */
        val MIGRATION_17_18 = object : Migration(17, 18) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `gate_scan_logs` ADD COLUMN `gateDirection` TEXT")
            }
        }

        fun getInstance(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "oakridge_student_access.db"
                )
                    .addMigrations(MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12, MIGRATION_12_13, MIGRATION_13_14, MIGRATION_14_15, MIGRATION_15_16, MIGRATION_16_17, MIGRATION_17_18)
                    .build()
                INSTANCE = instance
                instance
            }
        }

        fun createInMemory(context: Context): AppDatabase {
            return Room.inMemoryDatabaseBuilder(
                context.applicationContext,
                AppDatabase::class.java
            )
                .addMigrations(MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12, MIGRATION_12_13, MIGRATION_13_14, MIGRATION_14_15, MIGRATION_15_16, MIGRATION_16_17, MIGRATION_17_18)
                .allowMainThreadQueries()
                .build()
        }
    }
}
