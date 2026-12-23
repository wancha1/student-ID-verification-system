package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import com.example.data.local.AppDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoomV16ToV17MigrationTest {
    @Test
    fun migrationPreservesExistingStudentsAndCreatesNotificationAndClassTables() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.deleteDatabase("scholink-v16-to-v17-test.db")
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name("scholink-v16-to-v17-test.db")
                .callback(object : SupportSQLiteOpenHelper.Callback(16) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE students (id TEXT NOT NULL PRIMARY KEY)")
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build()
        )
        try {
            val db = helper.writableDatabase
            db.execSQL("INSERT INTO students (id) VALUES ('preserved-student-001')")

            AppDatabase.MIGRATION_16_17.migrate(db)

            db.query("SELECT id FROM students WHERE id = 'preserved-student-001'").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("preserved-student-001", cursor.getString(0))
            }
            val expectedTables = listOf(
                "guardian_notifications",
                "staff_notifications",
                "school_classes_local",
                "school_streams_local"
            )
            expectedTables.forEach { table ->
                db.query("SELECT name FROM sqlite_master WHERE type='table' AND name='$table'").use { cursor ->
                    assertTrue("Missing migrated table $table", cursor.moveToFirst())
                }
            }
            db.query("PRAGMA table_info(students)").use { cursor ->
                val columns = buildSet {
                    while (cursor.moveToNext()) add(cursor.getString(cursor.getColumnIndexOrThrow("name")))
                }
                assertTrue("classId column missing", "classId" in columns)
                assertTrue("streamId column missing", "streamId" in columns)
            }
        } finally {
            helper.close()
            context.deleteDatabase("scholink-v16-to-v17-test.db")
        }
    }
}
