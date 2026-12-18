package com.example.data.sync

import com.example.data.local.StudentEntity
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json

/**
 * Immutable, versioned snapshot of one student mutation at the moment it is
 * committed to the Room outbox. Never reconstruct a queued mutation from the
 * mutable students table during retry.
 */
@Serializable
data class StudentMutationSnapshot(
    val schemaVersion: Int = 1,
    val id: String,
    val studentNumber: String,
    val name: String,
    val firstName: String,
    val lastName: String,
    val photoUrl: String?,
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
    val qrToken: String,
    val updatedAt: Long,
    val isDeleted: Boolean,
    val registrationStatus: String
) {
    fun toEntity(): StudentEntity {
        require(schemaVersion == 1) { "Unsupported student mutation snapshot version: $schemaVersion" }
        return StudentEntity(
            id = id,
            studentNumber = studentNumber,
            name = name,
            firstName = firstName,
            lastName = lastName,
            photoUrl = photoUrl,
            accessStatus = accessStatus,
            gradeClass = gradeClass,
            isDayScholar = isDayScholar,
            dayScholarType = dayScholarType,
            transportRoute = transportRoute,
            feesStatus = feesStatus,
            outstandingAmount = outstandingAmount,
            gender = gender,
            avatarColorSeed = avatarColorSeed,
            guardianName = guardianName,
            guardianPhone = guardianPhone,
            emergencyContact = emergencyContact,
            homeroomTeacher = homeroomTeacher,
            academicYear = academicYear,
            notes = notes,
            qrToken = qrToken,
            updatedAt = updatedAt,
            isDeleted = isDeleted,
            registrationStatus = registrationStatus
        )
    }

    companion object {
        private val json = Json { encodeDefaults = true; explicitNulls = true }

        fun from(entity: StudentEntity) = StudentMutationSnapshot(
            id = entity.id,
            studentNumber = entity.studentNumber,
            name = entity.name,
            firstName = entity.firstName,
            lastName = entity.lastName,
            photoUrl = entity.photoUrl,
            accessStatus = entity.accessStatus,
            gradeClass = entity.gradeClass,
            isDayScholar = entity.isDayScholar,
            dayScholarType = entity.dayScholarType,
            transportRoute = entity.transportRoute,
            feesStatus = entity.feesStatus,
            outstandingAmount = entity.outstandingAmount,
            gender = entity.gender,
            avatarColorSeed = entity.avatarColorSeed,
            guardianName = entity.guardianName,
            guardianPhone = entity.guardianPhone,
            emergencyContact = entity.emergencyContact,
            homeroomTeacher = entity.homeroomTeacher,
            academicYear = entity.academicYear,
            notes = entity.notes,
            qrToken = entity.qrToken,
            updatedAt = entity.updatedAt,
            isDeleted = entity.isDeleted,
            registrationStatus = entity.registrationStatus
        )

        fun encode(entity: StudentEntity): String = json.encodeToString(from(entity))
        fun decode(payload: String): StudentEntity = json.decodeFromString<StudentMutationSnapshot>(payload).toEntity()
    }
}
