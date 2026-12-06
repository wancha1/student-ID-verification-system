package com.example.data.registration

import com.example.model.Student
import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.postgrest.from
import io.github.jan.supabase.postgrest.postgrest
import io.github.jan.supabase.postgrest.query.Order
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import java.util.UUID

private const val LTC_SCHOOL_ID = "ltc_school_01"
private const val REGISTRATION_PAGE_SIZE = 50

@Serializable
data class StudentRegistrationBatch(
    val id: String,
    @SerialName("school_id") val schoolId: String,
    @SerialName("submitted_by") val submittedBy: String,
    @SerialName("submitted_at") val submittedAt: String,
    @SerialName("submission_type") val submissionType: String,
    val status: String,
    @SerialName("total_count") val totalCount: Int
)

@Serializable
data class StudentRegistrationRequest(
    val id: String,
    @SerialName("school_id") val schoolId: String,
    @SerialName("student_id") val studentId: String,
    @SerialName("student_number") val studentNumber: String,
    @SerialName("current_batch_id") val currentBatchId: String,
    @SerialName("submitted_by") val submittedBy: String,
    val payload: JsonObject,
    val status: String,
    @SerialName("rejection_reason") val rejectionReason: String? = null,
    @SerialName("updated_at") val updatedAt: String
)

@Serializable
data class StudentRegistrationPayload(
    @SerialName("request_id") val requestId: String,
    @SerialName("student_id") val studentId: String,
    @SerialName("student_number") val studentNumber: String,
    @SerialName("first_name") val firstName: String,
    @SerialName("last_name") val lastName: String,
    @SerialName("grade_class") val gradeClass: String,
    @SerialName("is_day_scholar") val isDayScholar: Boolean,
    @SerialName("day_scholar_type") val dayScholarType: String,
    @SerialName("transport_route") val transportRoute: String,
    val gender: String,
    @SerialName("avatar_color_seed") val avatarColorSeed: Long,
    @SerialName("guardian_name") val guardianName: String,
    @SerialName("guardian_phone") val guardianPhone: String,
    @SerialName("emergency_contact") val emergencyContact: String,
    @SerialName("homeroom_teacher") val homeroomTeacher: String,
    @SerialName("academic_year") val academicYear: String,
    val notes: String,
    @SerialName("qr_token") val qrToken: String
) {
    companion object {
        fun fromStudent(
            student: Student,
            requestId: String = UUID.randomUUID().toString()
        ) = StudentRegistrationPayload(
            requestId = requestId,
            studentId = student.id,
            studentNumber = student.studentNumber.trim().uppercase(),
            firstName = student.firstName.trim(),
            lastName = student.lastName.trim(),
            gradeClass = student.gradeClass.trim(),
            isDayScholar = student.isDayScholar,
            dayScholarType = student.dayScholarType.name,
            transportRoute = student.transportRoute,
            gender = student.gender,
            avatarColorSeed = student.avatarColorSeed,
            guardianName = student.guardianName,
            guardianPhone = student.guardianPhone,
            emergencyContact = student.emergencyContact,
            homeroomTeacher = student.homeroomTeacher,
            academicYear = student.academicYear,
            notes = student.notes,
            qrToken = student.qrToken
        )
    }
}

@Serializable
data class StudentRegistrationEvent(
    val id: String,
    @SerialName("request_id") val requestId: String,
    @SerialName("batch_id") val batchId: String,
    @SerialName("actor_user_id") val actorUserId: String,
    @SerialName("event_type") val eventType: String,
    val reason: String? = null,
    @SerialName("payload_snapshot") val payloadSnapshot: JsonObject,
    @SerialName("occurred_at") val occurredAt: String
)

data class StudentRegistrationDecision(
    val requestId: String,
    val decision: String,
    val reason: String? = null
)

class StudentRegistrationService(
    private val client: SupabaseClient,
    private val schoolId: String = LTC_SCHOOL_ID
) {
    suspend fun fetchBatches(limit: Int = 50): List<StudentRegistrationBatch> {
        require(limit in 1..100)
        return client.from("student_registration_batches").select {
            filter { eq("school_id", schoolId) }
            order("submitted_at", Order.DESCENDING)
            range(0L..(limit - 1L))
        }.decodeList()
    }

    suspend fun fetchRequests(
        batchId: String,
        page: Int,
        pageSize: Int = REGISTRATION_PAGE_SIZE
    ): List<StudentRegistrationRequest> {
        require(page >= 0)
        require(pageSize == REGISTRATION_PAGE_SIZE) {
            "Registration review uses fixed pages of 50 records."
        }
        val start = page.toLong() * pageSize
        return client.from("student_registration_requests").select {
            filter {
                eq("school_id", schoolId)
                eq("current_batch_id", batchId)
            }
            order("student_number", Order.ASCENDING)
            range(start..(start + pageSize - 1))
        }.decodeList()
    }

    suspend fun fetchRequestEvents(requestId: String): List<StudentRegistrationEvent> {
        return client.from("student_registration_events").select {
            filter {
                eq("school_id", schoolId)
                eq("request_id", requestId)
            }
            order("occurred_at", Order.ASCENDING)
        }.decodeList()
    }

    suspend fun submitBatch(
        records: List<StudentRegistrationPayload>,
        batchId: String = UUID.randomUUID().toString()
    ): String {
        require(records.isNotEmpty() && records.size <= 1500)
        val encoded = JsonArray(
            records.map { Json.encodeToJsonElement(StudentRegistrationPayload.serializer(), it) }
        )
        client.postgrest.rpc(
            "scholink_submit_student_registration_batch",
            buildJsonObject {
                put("p_school_id", schoolId)
                put("p_batch_id", batchId)
                put("p_records", encoded)
            }
        )
        return batchId
    }

    suspend fun decideBatchChunk(
        batchId: String,
        decisions: List<StudentRegistrationDecision>
    ) {
        require(decisions.isNotEmpty() && decisions.size <= REGISTRATION_PAGE_SIZE)
        require(decisions.all { it.decision == "APPROVED" || (it.decision == "REJECTED" && !it.reason.isNullOrBlank()) }) {
            "Rejections require a reason."
        }
        val encoded = JsonArray(
            decisions.map {
                buildJsonObject {
                    put("request_id", it.requestId)
                    put("decision", it.decision)
                    it.reason?.let { reason -> put("reason", reason) }
                }
            }
        )
        client.postgrest.rpc(
            "scholink_decide_student_registration_batch",
            buildJsonObject {
                put("p_school_id", schoolId)
                put("p_batch_id", batchId)
                put("p_decisions", encoded)
            }
        )
    }
}
