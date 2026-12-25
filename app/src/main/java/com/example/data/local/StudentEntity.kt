package com.example.data.local

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.example.model.AccessStatus
import com.example.model.DayScholarStatus
import com.example.model.FeeStatus
import com.example.model.Student

/**
 * Room database schema for local student profiles used for offline verification.
 * Stores ID, student number, name, photo URL, and current access status.
 */
@Entity(
    tableName = "students",
    indices = [
        Index(value = ["studentNumber"], unique = true),
        Index(value = ["accessStatus"]),
        Index(value = ["name"]),
        Index(value = ["isDeleted"]),
        Index(value = ["classId", "streamId"])
    ]
)
data class StudentEntity(
    @PrimaryKey
    val id: String,
    val studentNumber: String,
    val name: String,
    val firstName: String,
    val lastName: String,
    val photoUrl: String?,
    @ColumnInfo(defaultValue = "APPROVED")
    val accessStatus: String,
    val gradeClass: String,
    val isDayScholar: Boolean,
    val dayScholarType: String,
    val transportRoute: String,
    val feesStatus: String,
    val outstandingAmount: Double,
    val gender: String,
    val avatarColorSeed: Long,
    val guardianName: String,
    val guardianPhone: String,
    val emergencyContact: String,
    val homeroomTeacher: String,
    val academicYear: String,
    val notes: String,
    @ColumnInfo(defaultValue = "")
    val qrToken: String = "",
    val updatedAt: Long,
    val isDeleted: Boolean = false,
    @ColumnInfo(defaultValue = "APPROVED")
    val registrationStatus: String = "APPROVED",
    val classId: String? = null,
    val streamId: String? = null
) {
    fun toDomain(): Student {
        val parsedFeeStatus = try {
            FeeStatus.valueOf(feesStatus)
        } catch (_: Exception) {
            FeeStatus.OUTSTANDING
        }

        val parsedDayScholarType = try {
            DayScholarStatus.valueOf(dayScholarType)
        } catch (_: Exception) {
            DayScholarStatus.DAY_SCHOLAR_BUS
        }

        val parsedAccessStatus = try {
            AccessStatus.valueOf(accessStatus)
        } catch (_: Exception) {
            AccessStatus.evaluate(isDayScholar, parsedFeeStatus)
        }

        val resolvedToken = if (qrToken.isNotBlank()) qrToken else id.replace("-", "").take(8).uppercase()

        return Student(
            id = id,
            studentNumber = studentNumber,
            firstName = firstName,
            lastName = lastName,
            gradeClass = gradeClass,
            classId = classId,
            streamId = streamId,
            isDayScholar = isDayScholar,
            dayScholarType = parsedDayScholarType,
            transportRoute = transportRoute,
            feesStatus = parsedFeeStatus,
            outstandingAmount = outstandingAmount,
            gender = gender,
            avatarColorSeed = avatarColorSeed,
            photoUrl = photoUrl,
            accessStatus = parsedAccessStatus,
            guardianName = guardianName,
            guardianPhone = guardianPhone,
            emergencyContact = emergencyContact,
            homeroomTeacher = homeroomTeacher,
            academicYear = academicYear,
            notes = notes,
            qrToken = resolvedToken,
            updatedAt = updatedAt,
            isDeleted = isDeleted,
            registrationStatus = registrationStatus
        )
    }

    companion object {
        fun fromDomain(student: Student): StudentEntity {
            return StudentEntity(
                id = student.id,
                studentNumber = student.studentNumber,
                name = student.name,
                firstName = student.firstName,
                lastName = student.lastName,
                photoUrl = student.photoUrl,
                accessStatus = student.accessStatus.name,
                gradeClass = student.gradeClass,
                classId = student.classId,
                streamId = student.streamId,
                isDayScholar = student.isDayScholar,
                dayScholarType = student.dayScholarType.name,
                transportRoute = student.transportRoute,
                feesStatus = student.feesStatus.name,
                outstandingAmount = student.outstandingAmount,
                gender = student.gender,
                avatarColorSeed = student.avatarColorSeed,
                guardianName = student.guardianName,
                guardianPhone = student.guardianPhone,
                emergencyContact = student.emergencyContact,
                homeroomTeacher = student.homeroomTeacher,
                academicYear = student.academicYear,
                notes = student.notes,
                qrToken = student.qrToken,
                updatedAt = student.updatedAt,
                isDeleted = student.isDeleted,
                registrationStatus = student.registrationStatus
            )
        }
    }
}
