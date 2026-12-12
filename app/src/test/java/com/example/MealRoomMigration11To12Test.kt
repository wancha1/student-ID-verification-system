package com.example

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.ColumnInfo
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@Entity(
    tableName = "meal_records",
    indices = [
        Index(value = ["studentId", "mealType", "mealDate"], unique = true),
        Index(value = ["mealDate"]),
        Index(value = ["isSyncedToCloud"])
    ]
)
data class LegacyMealRecordV11(
    @PrimaryKey val id: String,
    val studentId: String,
    val studentNumber: String,
    val studentName: String,
    val gradeClass: String,
    val mealType: String,
    val mealDate: String,
    val timestamp: Long,
    val serverName: String,
    val status: String,
    val notes: String = "",
    val isSyncedToCloud: Boolean = false,
    @ColumnInfo(defaultValue = "0") val syncConflict: Boolean = false
)

@Entity(
    tableName = "meal_records",
    indices = [
        Index(value = ["studentId", "mealType", "mealDate"], unique = true),
        Index(value = ["mealDate"]),
        Index(value = ["isSyncedToCloud"])
    ]
)
data class MealRecordV12(
    @PrimaryKey val id: String,
    val studentId: String,
    val studentNumber: String,
    val studentName: String,
    val gradeClass: String,
    val mealType: String,
    val mealDate: String,
    val timestamp: Long,
    val serverName: String,
    val status: String,
    val notes: String = "",
    val isSyncedToCloud: Boolean = false,
    @ColumnInfo(defaultValue = "0") val syncConflict: Boolean = false,
    @ColumnInfo(defaultValue = "'PENDING'") val syncStatus: String = "PENDING",
    val syncError: String? = null
)

@Dao
interface LegacyMealMigrationDao {
    @Insert
    suspend fun insert(row: LegacyMealRecordV11)
}

@Dao
interface MealMigrationV12Dao {
    @Query("SELECT * FROM meal_records ORDER BY id")
    suspend fun all(): List<MealRecordV12>
}

@Database(entities = [LegacyMealRecordV11::class], version = 11, exportSchema = false)
abstract class MealLegacyV11Database : RoomDatabase() {
    abstract fun meals(): LegacyMealMigrationDao
}

@Database(entities = [MealRecordV12::class], version = 12, exportSchema = false)
abstract class MealV12Database : RoomDatabase() {
    abstract fun meals(): MealMigrationV12Dao
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MealRoomMigration11To12Test {
    @Test
    fun existingMealRowsSurviveMigrationAndReceiveCorrectSyncState(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val file = File(context.cacheDir, "meal-v11-to-v12-test.db")
        if (file.exists()) file.delete()

        val legacy = Room.databaseBuilder(context, MealLegacyV11Database::class.java, file.absolutePath)
            .allowMainThreadQueries()
            .build()
        legacy.meals().insert(
            LegacyMealRecordV11(
                id = "meal-synced",
                studentId = "student-1",
                studentNumber = "LTC-001",
                studentName = "Synthetic Student",
                gradeClass = "S1",
                mealType = "LUNCH",
                mealDate = "2026-12-08",
                timestamp = 1_765_000_000_000L,
                serverName = "Test station",
                status = "SERVED",
                isSyncedToCloud = true
            )
        )
        legacy.meals().insert(
            LegacyMealRecordV11(
                id = "meal-conflict",
                studentId = "student-2",
                studentNumber = "LTC-002",
                studentName = "Synthetic Student Two",
                gradeClass = "S2",
                mealType = "DINNER",
                mealDate = "2026-12-08",
                timestamp = 1_765_000_100_000L,
                serverName = "Test station",
                status = "SERVED",
                syncConflict = true
            )
        )
        legacy.close()

        val migrated = Room.databaseBuilder(context, MealV12Database::class.java, file.absolutePath)
            .addMigrations(AppDatabase.MIGRATION_11_12)
            .allowMainThreadQueries()
            .build()
        val rows = migrated.meals().all().associateBy { it.id }

        assertEquals(2, rows.size)
        assertEquals("SYNCED", rows.getValue("meal-synced").syncStatus)
        assertEquals("DUPLICATE_CONFLICT", rows.getValue("meal-conflict").syncStatus)
        assertEquals(true, rows.getValue("meal-conflict").syncConflict)
        assertEquals("LTC-001", rows.getValue("meal-synced").studentNumber)

        migrated.close()
        file.delete()
    }
}
