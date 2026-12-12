package com.example

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import com.example.data.local.MealRecordEntity
import com.example.data.local.MealResolutionAuditEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@Database(
    entities = [MealRecordEntity::class, MealResolutionAuditEntity::class],
    version = 16,
    exportSchema = false
)
abstract class MealResolutionV16MigrationDatabase : RoomDatabase() {
    abstract fun mealRecordDao(): com.example.data.local.MealRecordDao
    abstract fun mealResolutionAuditDao(): com.example.data.local.MealResolutionAuditDao
}

private class MealResolutionV13Database(
    context: Context,
    name: String
) : SQLiteOpenHelper(context, name, null, 13) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE meal_records (
                id TEXT NOT NULL PRIMARY KEY,
                studentId TEXT NOT NULL,
                studentNumber TEXT NOT NULL,
                studentName TEXT NOT NULL,
                gradeClass TEXT NOT NULL,
                mealType TEXT NOT NULL,
                mealDate TEXT NOT NULL,
                timestamp INTEGER NOT NULL,
                serverName TEXT NOT NULL,
                status TEXT NOT NULL,
                notes TEXT NOT NULL DEFAULT '',
                isSyncedToCloud INTEGER NOT NULL DEFAULT 0,
                syncConflict INTEGER NOT NULL DEFAULT 0,
                syncStatus TEXT NOT NULL DEFAULT 'PENDING',
                syncError TEXT,
                retryCount INTEGER NOT NULL DEFAULT 0,
                nextRetryAt INTEGER,
                needsAttention INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL("CREATE UNIQUE INDEX index_meal_records_studentId_mealType_mealDate ON meal_records(studentId, mealType, mealDate)")
        db.execSQL("CREATE INDEX index_meal_records_mealDate ON meal_records(mealDate)")
        db.execSQL("CREATE INDEX index_meal_records_isSyncedToCloud ON meal_records(isSyncedToCloud)")
        db.execSQL(
            """
            CREATE TABLE meal_resolution_audit (
                id TEXT NOT NULL PRIMARY KEY,
                mealRecordId TEXT NOT NULL,
                action TEXT NOT NULL,
                actorName TEXT NOT NULL,
                actorRole TEXT NOT NULL,
                occurredAt INTEGER NOT NULL,
                correctionSummary TEXT
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX index_meal_resolution_audit_mealRecordId ON meal_resolution_audit(mealRecordId)")
        db.execSQL("CREATE INDEX index_meal_resolution_audit_occurredAt ON meal_resolution_audit(occurredAt)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        error("This fixture must remain at Room version 13.")
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MealRoomMigration13To16Test {
    @Test
    fun existingRejectedMealAndAuditSurviveAllResolutionMigrations(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "meal-resolution-v13-to-v16-test.db"
        context.deleteDatabase(name)

        val legacy = MealResolutionV13Database(context, name)
        val writable = legacy.writableDatabase
        writable.execSQL(
            """
            INSERT INTO meal_records (
                id, studentId, studentNumber, studentName, gradeClass, mealType,
                mealDate, timestamp, serverName, status, notes, isSyncedToCloud,
                syncConflict, syncStatus, syncError, retryCount, nextRetryAt, needsAttention
            ) VALUES (
                'rejected-1', 'student-1', 'LTC-001', 'Synthetic Student', 'S1',
                'LUNCH', '2026-12-08', 1765000000000, 'Dining Hall', 'SERVED',
                '', 0, 1, 'REJECTED_BY_SERVER', 'Not eligible', 2, 1765000100000, 1
            )
            """.trimIndent()
        )
        writable.execSQL(
            """
            INSERT INTO meal_resolution_audit (
                id, mealRecordId, action, actorName, actorRole, occurredAt, correctionSummary
            ) VALUES (
                'audit-1', 'rejected-1', 'CORRECTED_AND_REQUEUED',
                'Synthetic Admin', 'ADMINISTRATOR', 1765000200000, 'Corrected student number'
            )
            """.trimIndent()
        )
        legacy.close()

        val migrated = Room.databaseBuilder(
            context,
            MealResolutionV16MigrationDatabase::class.java,
            name
        )
            .addMigrations(
                AppDatabase.MIGRATION_13_14,
                AppDatabase.MIGRATION_14_15,
                AppDatabase.MIGRATION_15_16
            )
            .allowMainThreadQueries()
            .build()

        val meal = migrated.mealRecordDao().getRejectedById("rejected-1")
        val audit = migrated.mealResolutionAuditDao().getForMeal("rejected-1").single()

        assertEquals("LTC-001", meal?.studentNumber)
        assertEquals("REJECTED_BY_SERVER", meal?.syncStatus)
        assertEquals(2, meal?.retryCount)
        assertEquals("Synthetic Admin", audit.actorName)
        assertEquals("Corrected student number", audit.correctionSummary)
        assertNull(meal?.rejectionReceiptId)
        assertNull(audit.rejectionReceiptId)
        assertNull(audit.resolvedMealRecordId)

        migrated.close()
        context.deleteDatabase(name)
    }
}
