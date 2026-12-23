package com.example.data.sync

import android.content.Context
import android.net.Uri
import com.example.BuildConfig
import com.example.data.auth.SupabaseClientFactory
import com.example.data.local.AttendanceRecordEntity
import com.example.data.local.CardEntity
import com.example.data.local.ExamExceptionEntity
import com.example.data.local.MealRecordEntity
import com.example.data.local.MealResolutionAuditEntity
import com.example.data.local.MealEligibilityEntity
import com.example.data.local.ScanLogEntity
import com.example.data.local.StudentEntity
import com.example.data.local.SchoolClassEntity
import com.example.data.local.SchoolStreamEntity
import com.example.model.FeeStatus
import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.postgrest.from
import io.github.jan.supabase.postgrest.exception.PostgrestRestException
import io.github.jan.supabase.postgrest.postgrest
import io.github.jan.supabase.postgrest.query.Order
import io.github.jan.supabase.storage.storage
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement
import java.io.File
import kotlinx.coroutines.CancellationException

/**
 * Client-side mirror of the server-side student registry write boundary.
 * Supabase RLS remains authoritative; this guard prevents unauthorized writes
 * from being queued or attempted by read-only operational roles.
 */
internal val SCHOLINK_LTC_SCHOOL_ID = BuildConfig.SCHOLINK_SCHOOL_ID

internal fun canWriteStudentRecords(role: String): Boolean = role in setOf("ADMIN", "HEAD_TEACHER")

/**
 * Supabase is the only production cloud backend for LTC V1.
 *
 * Room remains the offline source of truth on-device. This adapter owns remote
 * roster, private profile, card, gate-log, meal, attendance, exam-exception
 * and private-photo operations.
 */
class SupabaseCloudBackend(
    private val context: Context,
    private val client: SupabaseClient = SupabaseClientFactory.getInstance(context.applicationContext),
    private val schoolId: String = LTC_SCHOOL_ID
) : RemoteCloudDataSource {

    private suspend fun activeMembership(): MembershipRow {
        val user = client.auth.retrieveUserForCurrentSession()
        return client.from("staff_memberships").select {
            filter {
                eq("school_id", schoolId)
                eq("user_id", user.id)
                eq("is_active", true)
            }
        }.decodeSingleOrNull<MembershipRow>()
            ?: throw SecurityException("Active LTC staff membership is required.")
    }

    private suspend fun activeRole(): String = activeMembership().role

    private suspend fun hasFinanceAccess(): Boolean {
        val membership = activeMembership()
        return membership.role == "ADMIN" && membership.hasFinanceAccess
    }

    override suspend fun fetchSchoolClasses(): Result<List<SchoolClassEntity>> = runCatching {
        activeRole()
        client.from("school_classes").select {
            filter { eq("school_id", schoolId) }
            order("name", Order.ASCENDING)
        }.decodeList<SchoolClassRow>().map {
            SchoolClassEntity(it.id, it.schoolId, it.name, it.academicLevel, it.isActive, it.updatedAtMs)
        }
    }

    override suspend fun fetchSchoolStreams(): Result<List<SchoolStreamEntity>> = runCatching {
        activeRole()
        client.from("school_streams").select {
            filter { eq("school_id", schoolId) }
            order("name", Order.ASCENDING)
        }.decodeList<SchoolStreamRow>().map {
            SchoolStreamEntity(it.id, it.schoolId, it.classId, it.name, it.isActive, it.updatedAtMs)
        }
    }
    override suspend fun fetchStudentsUpdatedSince(timestamp: Long): Result<List<StudentEntity>> = runCatching {
        val role = activeRole()
        // Supabase/PostgREST applies a row cap. Page explicitly so a school
        // with 3,000+ students is never silently truncated at the API limit.
        val roster = buildList {
            var offset = 0L
            while (true) {
                val page = client.from("students").select {
                    filter {
                        eq("school_id", schoolId)
                        gt("updated_at_ms", timestamp)
                    }
                    range(offset..(offset + PAGE_SIZE - 1))
                }.decodeList<StudentRow>()
                addAll(page)
                if (page.size < PAGE_SIZE) break
                offset += PAGE_SIZE
            }
        }

        val privateById = if (role == "ADMIN" || role == "HEAD_TEACHER") {
            buildList {
                var offset = 0L
                while (true) {
                    val page = client.from("student_private").select {
                        filter { eq("school_id", schoolId) }
                        range(offset..(offset + PAGE_SIZE - 1))
                    }.decodeList<StudentPrivateRow>()
                    addAll(page)
                    if (page.size < PAGE_SIZE) break
                    offset += PAGE_SIZE
                }
            }.associateBy { it.studentId }
        } else emptyMap()

        // Monetary balances are fetched only for an explicitly authorized Admin.
        val financeById = if (role == "ADMIN" && hasFinanceAccess()) {
            buildList {
                var offset = 0L
                while (true) {
                    val page = client.from("student_finances").select {
                        filter { eq("school_id", schoolId) }
                        range(offset..(offset + PAGE_SIZE - 1))
                    }.decodeList<StudentFinanceRow>()
                    addAll(page)
                    if (page.size < PAGE_SIZE) break
                    offset += PAGE_SIZE
                }
            }.associateBy { it.studentId }
        } else emptyMap()

        roster.map { row ->
            val privateProfile = privateById[row.id]
            val financeProfile = financeById[row.id]
            StudentEntity(
                id = row.id,
                studentNumber = row.studentNumber,
                name = row.name,
                firstName = row.firstName.orEmpty(),
                lastName = row.lastName.orEmpty(),
                photoUrl = downloadPhotoToCache(row.photoPath, row.id),
                accessStatus = row.accessStatus,
                classId = row.classId,
                streamId = row.streamId,
                gradeClass = listOfNotNull(
                    row.className?.takeIf { it.isNotBlank() },
                    row.stream?.takeIf { it.isNotBlank() }
                ).joinToString("-").ifBlank { row.gradeClass },
                isDayScholar = row.isDayScholar,
                dayScholarType = row.dayScholarType ?: "DAY_SCHOLAR_WALK",
                transportRoute = row.transportRoute.orEmpty(),
                feesStatus = row.feeStatus,
                outstandingAmount = financeProfile?.outstandingAmount ?: 0.0,
                gender = row.gender ?: "Male",
                avatarColorSeed = row.avatarColorSeed ?: 42L,
                guardianName = privateProfile?.guardianName.orEmpty(),
                guardianPhone = privateProfile?.guardianPhone.orEmpty(),
                emergencyContact = privateProfile?.emergencyContact.orEmpty(),
                homeroomTeacher = row.homeroomTeacher.orEmpty(),
                academicYear = row.academicYear ?: "2026",
                notes = privateProfile?.notes.orEmpty(),
                qrToken = row.qrToken.orEmpty(),
                updatedAt = row.updatedAtMs,
                isDeleted = row.isDeleted,
                registrationStatus = row.registrationStatus
            )
        }
    }

    override suspend fun fetchCardsUpdatedSince(timestamp: Long): Result<List<CardEntity>> = runCatching {
        activeRole()
        buildList {
            var offset = 0L
            while (true) {
                val page = client.from("cards").select {
                    filter {
                        eq("school_id", schoolId)
                        gt("updated_at_ms", timestamp)
                    }
                    range(offset..(offset + PAGE_SIZE - 1))
                }.decodeList<CardRow>()
                addAll(page)
                if (page.size < PAGE_SIZE) break
                offset += PAGE_SIZE
            }
        }.map { it.toEntity() }
    }

    override suspend fun fetchAllRemoteStudents(): Result<List<StudentEntity>> =
        fetchStudentsUpdatedSince(-1L)

    override suspend fun fetchAllRemoteCards(): Result<List<CardEntity>> =
        fetchCardsUpdatedSince(-1L)

    override suspend fun fetchGateLogsUpdatedSince(timestamp: Long): Result<List<ScanLogEntity>> = runCatching {
        val role = activeRole()
        if (role !in setOf("ADMIN", "HEAD_TEACHER", "GATE_OFFICER")) {
            return@runCatching emptyList()
        }
        buildList {
            var offset = 0L
            while (true) {
                val page = client.from("gate_logs").select {
                    filter {
                        eq("school_id", schoolId)
                        gt("timestamp_ms", timestamp)
                    }
                    range(offset..(offset + PAGE_SIZE - 1))
                }.decodeList<GateLogRow>()
                addAll(page)
                if (page.size < PAGE_SIZE) break
                offset += PAGE_SIZE
            }
        }.map { it.toEntity() }
    }

    override suspend fun fetchMealResolutionEvents(): Result<List<MealResolutionAuditEntity>> = runCatching {
        val role = activeRole()
        if (role !in setOf("ADMIN", "HEAD_TEACHER")) {
            throw SecurityException("Only school leadership can view rejected-meal resolution history.")
        }
        client.postgrest.rpc(
            "scholink_list_meal_resolution_events",
            buildJsonObject { put("p_school_id", schoolId) }
        ).decodeList<MealResolutionEventRow>().map { event ->
            val resolvedId = event.resolvedSnapshot?.get("id")?.let {
                runCatching { it.jsonPrimitive.content }.getOrNull()
            }
            MealResolutionAuditEntity(
                id = event.eventId,
                mealRecordId = event.mealRecordId,
                action = if (event.action == "ACKNOWLEDGE_VOID") "ACKNOWLEDGED_VOID" else event.action,
                actorName = event.actorName,
                actorRole = event.actorRole,
                occurredAt = java.time.Instant.parse(event.occurredAt).toEpochMilli(),
                correctionSummary = event.reason,
                rejectionReceiptId = event.rejectionReceiptId,
                resolvedMealRecordId = resolvedId
            )
        }
    }

    override suspend fun fetchAllRemoteMealRecords(): Result<List<MealRecordEntity>> = runCatching {
        val role = activeRole()
        if (role !in setOf("ADMIN", "HEAD_TEACHER", "MEAL_STAFF")) {
            return@runCatching emptyList()
        }
        buildList {
            var offset = 0L
            while (true) {
                val page = client.from("meals").select {
                    filter { eq("school_id", schoolId) }
                    range(offset..(offset + PAGE_SIZE - 1))
                }.decodeList<MealRow>()
                addAll(page)
                if (page.size < PAGE_SIZE) break
                offset += PAGE_SIZE
            }
        }.map { it.toEntity() }
    }

    override suspend fun fetchAllRemoteAttendanceRecords(): Result<List<AttendanceRecordEntity>> = runCatching {
        val role = activeRole()
        if (role !in setOf("ADMIN", "HEAD_TEACHER", "TEACHER", "DIRECTOR_OF_STUDIES")) {
            return@runCatching emptyList()
        }
        buildList {
            var offset = 0L
            while (true) {
                val page = client.from("attendance_records").select {
                    filter { eq("school_id", schoolId) }
                    range(offset..(offset + PAGE_SIZE - 1))
                }.decodeList<AttendanceRow>()
                addAll(page)
                if (page.size < PAGE_SIZE) break
                offset += PAGE_SIZE
            }
        }.map { it.toEntity() }
    }

    override suspend fun fetchAllRemoteExamExceptions(): Result<List<ExamExceptionEntity>> = runCatching {
        val role = activeRole()
        if (role !in setOf("ADMIN", "HEAD_TEACHER", "BURSAR", "EXAM_STAFF")) {
            return@runCatching emptyList()
        }
        buildList {
            var offset = 0L
            while (true) {
                val page = client.from("exam_exceptions").select {
                    filter { eq("school_id", schoolId) }
                    range(offset..(offset + PAGE_SIZE - 1))
                }.decodeList<ExamExceptionRow>()
                addAll(page)
                if (page.size < PAGE_SIZE) break
                offset += PAGE_SIZE
            }
        }.map { it.toEntity() }
    }

    override suspend fun pushStudentChanges(students: List<StudentEntity>): Result<Unit> = runCatching {
        if (students.isEmpty()) return@runCatching
        val role = activeRole()
        if (role !in setOf("ADMIN", "HEAD_TEACHER")) {
            throw SecurityException("Only an Admin or Head Teacher can submit or edit student records.")
        }

        if (role == "ADMIN") {
            // Admin CSV imports and normal edits are sent as bounded bulk upserts.
            // Head Teacher submissions keep their per-student approval RPC below.
            val studentRows = students.map { student ->
                StudentRow.from(student, schoolId, uploadPhotoIfLocal(student))
            }
            val privateRows = students.map { student ->
                StudentPrivateRow(
                    schoolId = schoolId,
                    studentId = student.id,
                    guardianName = student.guardianName.takeIf { it.isNotBlank() },
                    guardianPhone = student.guardianPhone.takeIf { it.isNotBlank() },
                    emergencyContact = student.emergencyContact.takeIf { it.isNotBlank() },
                    notes = student.notes.takeIf { it.isNotBlank() },
                    updatedAtMs = student.updatedAt
                )
            }
            client.from("students").upsert(studentRows) { onConflict = "school_id,id" }
            client.from("student_private").upsert(privateRows) { onConflict = "school_id,student_id" }
            return@runCatching
        }

        for (student in students) {
            val privateRow = StudentPrivateRow(
                schoolId = schoolId,
                studentId = student.id,
                guardianName = student.guardianName.takeIf { it.isNotBlank() },
                guardianPhone = student.guardianPhone.takeIf { it.isNotBlank() },
                emergencyContact = student.emergencyContact.takeIf { it.isNotBlank() },
                notes = student.notes.takeIf { it.isNotBlank() },
                updatedAtMs = student.updatedAt
            )

            if (role == "HEAD_TEACHER") {
                // Create the pending row first. Storage policy then permits this
                // Head Teacher to upload only this row's pending-registration photo.
                val currentPhoto = student.photoUrl?.trim().orEmpty()
                val remotePhotoPath = currentPhoto.takeIf {
                    it.startsWith("$schoolId/") && it.endsWith("/photo.jpg")
                }
                val initialRow = StudentRow.from(student, schoolId, remotePhotoPath)

                suspend fun submitHeadTeacherRegistration(row: StudentRow) {
                    client.postgrest.rpc(
                        "scholink_submit_head_teacher_registration",
                        buildJsonObject {
                            put("p_school_id", schoolId)
                            put(
                                "p_student",
                                Json.encodeToJsonElement(StudentRow.serializer(), row)
                            )
                            put(
                                "p_private",
                                Json.encodeToJsonElement(StudentPrivateRow.serializer(), privateRow)
                            )
                        }
                    )
                }

                submitHeadTeacherRegistration(initialRow)

                // Local photo bytes are uploaded only after the pending row exists.
                // A second idempotent RPC attaches the stable object path.
                if (currentPhoto.isNotBlank() && remotePhotoPath == null) {
                    val uploadedPhotoPath = uploadPhotoIfLocal(student)
                    if (uploadedPhotoPath != null) {
                        submitHeadTeacherRegistration(initialRow.copy(photoPath = uploadedPhotoPath))
                    }
                }
            } else {
                val photoPath = uploadPhotoIfLocal(student)
                val studentRow = StudentRow.from(student, schoolId, photoPath)
                client.from("students").upsert(studentRow) { onConflict = "school_id,id" }
                client.from("student_private").upsert(privateRow) {
                    onConflict = "school_id,student_id"
                }
            }
        }
    }

    override suspend fun decideStudentRegistration(
        studentId: String,
        decision: String,
        reason: String?
    ): Result<String> = runCatching {
        if (activeRole() != "ADMIN") {
            throw SecurityException("Only an Admin can approve or reject student registrations.")
        }
        if (decision !in setOf("APPROVE", "REJECT")) {
            throw IllegalArgumentException("Choose APPROVE or REJECT.")
        }
        if (decision == "REJECT" && reason.orEmpty().trim().length < 10) {
            throw IllegalArgumentException("A rejection reason of at least 10 characters is required.")
        }
        client.postgrest.rpc(
            "scholink_decide_student_registration",
            buildJsonObject {
                put("p_school_id", schoolId)
                put("p_student_id", studentId)
                put("p_decision", decision)
                put("p_reason", reason?.trim()?.takeIf { decision == "REJECT" }?.let(::JsonPrimitive) ?: JsonNull)
            }
        ).decodeAs<String>()
    }

    override suspend fun pushCardChanges(cards: List<CardEntity>): Result<Unit> = runCatching {
        if (cards.isEmpty()) return@runCatching
        if (activeRole() != "ADMIN") throw SecurityException("Only an administrator can manage student cards.")
        cards.forEach { card ->
            client.from("cards").upsert(CardRow.from(card, schoolId)) {
                onConflict = "school_id,id"
            }
        }
    }

    override suspend fun pushGateLogs(logs: List<ScanLogEntity>): Result<Unit> = runCatching {
        if (logs.isEmpty()) return@runCatching
        if (activeRole() !in setOf("ADMIN", "GATE_OFFICER")) {
            throw SecurityException("Only gate staff can upload gate verification records.")
        }
        logs.forEach { log ->
            val row = GateLogRow.from(log, schoolId)
            client.postgrest.rpc(
                "scholink_insert_gate_log_once",
                buildJsonObject {
                    put("p_row", Json.encodeToJsonElement(GateLogRow.serializer(), row))
                }
            )
        }
    }

    override suspend fun fetchMealEligibility(): Result<List<MealEligibilityEntity>> = runCatching {
        val role = activeRole()
        if (role !in setOf("ADMIN", "MEAL_STAFF")) {
            throw SecurityException("Only Administrators and Meal Staff can view meal eligibility.")
        }
        client.from("meal_entitlements").select {
            filter { eq("school_id", schoolId) }
        }.decodeList<MealEligibilityRow>().map { row ->
            MealEligibilityEntity(
                schoolId = row.schoolId,
                studentId = row.studentId,
                mealType = row.mealType,
                isEligible = row.isEligible,
                effectiveFrom = row.effectiveFrom,
                effectiveUntil = row.effectiveUntil,
                updatedBy = row.updatedBy,
                updatedAt = row.updatedAt,
                lastSyncedAt = System.currentTimeMillis()
            )
        }
    }

    override suspend fun setMealEligibility(
        studentIds: List<String>,
        mealType: String,
        eligible: Boolean,
        effectiveFrom: String,
        effectiveUntil: String?
    ): Result<Unit> = runCatching {
        if (activeRole() != "ADMIN") {
            throw SecurityException("Only an Administrator can change meal eligibility.")
        }
        if (studentIds.isEmpty() || studentIds.any { it.isBlank() } || studentIds.distinct().size != studentIds.size) {
            throw IllegalArgumentException("Select one or more unique students.")
        }
        if (mealType !in setOf("LUNCH", "DINNER")) {
            throw IllegalArgumentException("Only Lunch and Dinner are supported in V1.")
        }
        client.postgrest.rpc(
            "scholink_set_meal_eligibility",
            buildJsonObject {
                put("p_school_id", schoolId)
                put("p_student_ids", JsonArray(studentIds.map(::JsonPrimitive)))
                put("p_meal_type", mealType)
                put("p_is_eligible", eligible)
                put("p_effective_from", effectiveFrom)
                put("p_effective_until", effectiveUntil?.let(::JsonPrimitive) ?: JsonNull)
            }
        )
        Unit
    }

    override suspend fun pushMealRecords(meals: List<MealRecordEntity>): Result<List<MealRecordSyncOutcome>> = runCatching {
        if (meals.isEmpty()) return@runCatching emptyList()
        if (activeRole() !in setOf("ADMIN", "MEAL_STAFF")) {
            throw SecurityException("Only meal staff can upload meal records.")
        }
        meals.map { meal ->
            try {
                val row = MealRow.from(meal, schoolId)
                val serverOutcome = client.postgrest.rpc(
                    "scholink_insert_meal_with_receipt",
                    buildJsonObject {
                        put("p_row", Json.encodeToJsonElement(MealRow.serializer(), row))
                    }
                ).decodeAs<kotlinx.serialization.json.JsonObject>()
                val parsed = parseMealServerOutcome(serverOutcome)
                MealRecordSyncOutcome(meal.id, parsed.status, parsed.reason, parsed.receiptId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (serverError: PostgrestRestException) {
                val httpStatus = serverError.response.status.value
                val outcome = classifyMealHttpStatus(httpStatus)
                MealRecordSyncOutcome(
                    meal.id,
                    outcome,
                    serverError.message?.take(500)
                        ?: if (outcome == MealRecordSyncStatus.REJECTED_BY_SERVER) {
                            "The server rejected this meal record (HTTP $httpStatus)"
                        } else {
                            "Temporary server failure (HTTP $httpStatus); this meal will be retried"
                        }
                )
            } catch (retryable: Exception) {
                MealRecordSyncOutcome(
                    meal.id,
                    MealRecordSyncStatus.RETRYABLE_FAILURE,
                    retryable.message?.take(500) ?: "Temporary sync failure; this meal will be retried"
                )
            }
        }
    }

    override suspend fun resolveRejectedMeal(
        originalMeal: MealRecordEntity, resolvedMeal: MealRecordEntity?, action: String, reason: String, requestId: String, receiptId: String
    ): Result<String> = runCatching {
        if (activeRole() !in setOf("ADMIN", "HEAD_TEACHER")) {
            throw SecurityException("Only an Administrator or Head Teacher can resolve rejected meals.")
        }
        if (action !in setOf("ACKNOWLEDGE_VOID", "CORRECT_AND_REQUEUE") || reason.trim().length < 5 ||
            receiptId.isBlank() ||
            (action == "CORRECT_AND_REQUEUE" && (resolvedMeal == null || resolvedMeal.id == originalMeal.id)) ||
            (action == "ACKNOWLEDGE_VOID" && resolvedMeal != null)) {
            throw IllegalArgumentException("A valid resolution action, reason and snapshot pair are required.")
        }
        client.postgrest.rpc(
            "scholink_resolve_rejected_meal",
            buildJsonObject {
                put("p_school_id", schoolId)
                put("p_request_id", requestId)
                put("p_meal_record_id", originalMeal.id)
                put("p_action", action)
                put("p_reason", reason.trim())
                put("p_meal_snapshot", Json.encodeToJsonElement(MealRow.serializer(), MealRow.from(originalMeal, schoolId)))
                put("p_resolved_snapshot", resolvedMeal?.let {
                    Json.encodeToJsonElement(MealRow.serializer(), MealRow.from(it, schoolId))
                } ?: JsonNull)
                put("p_rejection_receipt_id", receiptId)
            }
        ).decodeAs<String>()
    }

    override suspend fun pushAttendanceRecords(attendance: List<AttendanceRecordEntity>): Result<Unit> = runCatching {
        if (attendance.isEmpty()) return@runCatching
        if (activeRole() !in setOf("ADMIN", "HEAD_TEACHER", "TEACHER", "DIRECTOR_OF_STUDIES")) {
            throw SecurityException("Only teaching staff can upload attendance.")
        }
        attendance.forEach { record ->
            client.from("attendance_records").upsert(AttendanceRow.from(record, schoolId)) {
                onConflict = "school_id,student_id,lesson_date,session_name"
            }
        }
    }

    override suspend fun pushExamExceptions(exceptions: List<ExamExceptionEntity>): Result<Unit> = runCatching {
        if (exceptions.isEmpty()) return@runCatching
        val role = activeRole()
        if (role !in setOf("ADMIN", "HEAD_TEACHER", "BURSAR")) {
            throw SecurityException("Only the bursar or school leadership can sync exam exceptions.")
        }
        if (role == "BURSAR" && exceptions.any { it.decisionStatus != "PENDING" }) {
            throw SecurityException("A bursar can submit requests but cannot decide exam exceptions.")
        }
        exceptions.forEach { record ->
            when (record.decisionStatus) {
                "APPROVED", "REJECTED" -> {
                    if (role !in setOf("ADMIN", "HEAD_TEACHER")) {
                        throw SecurityException("Only school leadership can decide exam exceptions.")
                    }
                    // Final decisions are made server-side and are idempotent on retry.
                    client.postgrest.rpc(
                        "scholink_decide_exam_exception",
                        buildJsonObject {
                            put("p_school_id", schoolId)
                            put("p_record_id", record.id)
                            put("p_decision", record.decisionStatus)
                            record.decisionReason?.let { put("p_reason", it) }
                        }
                    )
                }
                "PENDING" -> client.from("exam_exceptions").upsert(ExamExceptionRow.from(record, schoolId)) {
                    onConflict = "school_id,student_id,exam_code"
                }
                else -> throw IllegalArgumentException("Unknown exam decision status: ${record.decisionStatus}")
            }
        }
    }

    override suspend fun updateRemoteFeeStatus(
        studentId: String,
        newStatus: FeeStatus,
        outstandingAmount: Double,
        updatedAt: Long
    ): Result<Unit> = runCatching {
        if (activeRole() != "ADMIN" || !hasFinanceAccess()) throw SecurityException("Explicit finance permission is required to update fee status.")
        client.from("student_finances").upsert(
            StudentFinanceRow(
                schoolId = schoolId,
                studentId = studentId,
                outstandingAmount = outstandingAmount,
                feeStatus = newStatus.name,
                updatedAtMs = updatedAt
            )
        ) { onConflict = "school_id,student_id" }
    }

    override suspend fun deleteRemoteStudent(studentId: String, updatedAt: Long): Result<Unit> = runCatching {
        if (activeRole() != "ADMIN") throw SecurityException("Only an administrator can deactivate student records.")
        client.from("students").update({
            set("is_deleted", true)
            set("updated_at_ms", updatedAt)
        }) {
            filter {
                eq("school_id", schoolId)
                eq("id", studentId)
            }
        }
    }

    override suspend fun updateRemoteCard(card: CardEntity): Result<Unit> =
        pushCardChanges(listOf(card))

    override suspend fun refreshStudentPhotos(): Result<Map<String, String>> = runCatching {
        activeRole()
        val rows = buildList {
            var offset = 0L
            while (true) {
                val page = client.from("students").select {
                    filter { eq("school_id", schoolId) }
                    range(offset..(offset + PAGE_SIZE - 1))
                }.decodeList<StudentRow>()
                addAll(page)
                if (page.size < PAGE_SIZE) break
                offset += PAGE_SIZE
            }
        }
        rows.filter { !it.photoPath.isNullOrBlank() }.mapNotNull { row ->
            val local = downloadPhotoToCache(row.photoPath, row.id)
            if (local.isNullOrBlank()) null else row.id to local
        }.toMap()
    }

    private suspend fun uploadPhotoIfLocal(student: StudentEntity): String? {
        val current = student.photoUrl?.trim().orEmpty()
        if (current.isBlank()) return null
        if (current.startsWith("$schoolId/") && current.endsWith("/photo.jpg")) return current

        val uri = Uri.parse(current)
        val bytes = when (uri.scheme) {
            "content" -> context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            "file" -> File(uri.path.orEmpty()).takeIf { it.isFile && it.canRead() }?.readBytes()
            null, "" -> File(current).takeIf { it.isFile && it.canRead() }?.readBytes()
            else -> null
        } ?: throw IllegalStateException("Student photo is not readable on this device.")

        require(bytes.isNotEmpty() && bytes.size <= MAX_PHOTO_BYTES) {
            "Student photo must be between 1 byte and 5 MB."
        }
        val path = "$schoolId/${student.id}/photo.jpg"
        client.storage.from(PHOTO_BUCKET).upload(path, bytes) { upsert = true }
        return path
    }

    private suspend fun downloadPhotoToCache(path: String?, studentId: String): String? {
        if (path.isNullOrBlank()) return null
        if (!path.startsWith("$schoolId/") || !path.endsWith("/photo.jpg")) return null
        return runCatching {
            val bytes = client.storage.from(PHOTO_BUCKET).downloadAuthenticated(path)
            if (bytes.isEmpty() || bytes.size > MAX_PHOTO_BYTES) return@runCatching null
            val dir = File(context.filesDir, "student_photos")
            if (!dir.exists()) dir.mkdirs()
            val target = File(dir, "supabase_${Uri.encode(studentId)}.jpg")
            val temp = File(dir, target.name + ".tmp")
            temp.writeBytes(bytes)
            if (!temp.renameTo(target)) {
                temp.copyTo(target, overwrite = true)
                temp.delete()
            }
            Uri.fromFile(target).toString()
        }.getOrNull()
    }

    @Serializable
    private data class MembershipRow(
        @SerialName("school_id") val schoolId: String,
        @SerialName("user_id") val userId: String,
        val role: String,
        @SerialName("is_active") val isActive: Boolean,
        @SerialName("has_finance_access") val hasFinanceAccess: Boolean = false,
        @SerialName("full_name") val fullName: String = ""
    )

    @Serializable
    private data class MealResolutionEventRow(
        @SerialName("event_id") val eventId: String,
        @SerialName("meal_record_id") val mealRecordId: String,
        val action: String,
        val reason: String,
        @SerialName("actor_name") val actorName: String,
        @SerialName("actor_role") val actorRole: String,
        @SerialName("occurred_at") val occurredAt: String,
        @SerialName("resolved_snapshot") val resolvedSnapshot: kotlinx.serialization.json.JsonObject? = null,
        @SerialName("rejection_receipt_id") val rejectionReceiptId: String? = null
    )

    @Serializable
    private data class SchoolClassRow(
        val id: String,
        @SerialName("school_id") val schoolId: String,
        val name: String,
        @SerialName("academic_level") val academicLevel: String,
        @SerialName("is_active") val isActive: Boolean,
        @SerialName("updated_at") val updatedAt: String? = null
    ) {
        val updatedAtMs: Long get() = updatedAt?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() } ?: 0L
    }

    @Serializable
    private data class SchoolStreamRow(
        val id: String,
        @SerialName("school_id") val schoolId: String,
        @SerialName("class_id") val classId: String,
        val name: String,
        @SerialName("is_active") val isActive: Boolean,
        @SerialName("updated_at") val updatedAt: String? = null
    ) {
        val updatedAtMs: Long get() = updatedAt?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() } ?: 0L
    }
    @Serializable
    private data class StudentRow(
        @SerialName("school_id") val schoolId: String,
        val id: String,
        @SerialName("student_number") val studentNumber: String,
        val name: String,
        @SerialName("first_name") val firstName: String? = null,
        @SerialName("last_name") val lastName: String? = null,
        @SerialName("photo_path") val photoPath: String? = null,
        @SerialName("access_status") val accessStatus: String = "APPROVED",
        @SerialName("fee_status") val feeStatus: String = "OUTSTANDING",
        @SerialName("grade_class") val gradeClass: String = "",
        @SerialName("class_id") val classId: String? = null,
        @SerialName("stream_id") val streamId: String? = null,
        @SerialName("class_name") val className: String? = null,
        val stream: String? = null,
        @SerialName("is_day_scholar") val isDayScholar: Boolean = false,
        @SerialName("day_scholar_type") val dayScholarType: String? = null,
        @SerialName("transport_route") val transportRoute: String? = null,
        val gender: String? = null,
        @SerialName("avatar_color_seed") val avatarColorSeed: Long? = null,
        @SerialName("homeroom_teacher") val homeroomTeacher: String? = null,
        @SerialName("academic_year") val academicYear: String? = null,
        @SerialName("qr_token") val qrToken: String? = null,
        @SerialName("updated_at_ms") val updatedAtMs: Long,
        @SerialName("is_deleted") val isDeleted: Boolean = false,
        @SerialName("registration_status") val registrationStatus: String = "APPROVED"
    ) {
        companion object {
            fun from(s: StudentEntity, school: String, photo: String?): StudentRow {
                // Existing Room model stores the combined value (for example,
                // "Senior 3-A"). Persist normalized class and stream columns too.
                val classParts = s.gradeClass.split("-", limit = 2)
                return StudentRow(
                    schoolId = school, id = s.id, studentNumber = s.studentNumber, name = s.name,
                    firstName = s.firstName, lastName = s.lastName, photoPath = photo,
                    accessStatus = s.accessStatus, feeStatus = s.feesStatus, gradeClass = s.gradeClass,
                    className = classParts.firstOrNull()?.trim(),
                    stream = classParts.getOrNull(1)?.trim(),
                    classId = s.classId, streamId = s.streamId,
                    isDayScholar = s.isDayScholar, dayScholarType = s.dayScholarType,
                transportRoute = s.transportRoute, gender = s.gender,
                avatarColorSeed = s.avatarColorSeed, homeroomTeacher = s.homeroomTeacher,
                academicYear = s.academicYear, qrToken = s.qrToken, updatedAtMs = s.updatedAt,
                    isDeleted = s.isDeleted, registrationStatus = s.registrationStatus
                )
            }
        }
    }

    @Serializable
    private data class StudentPrivateRow(
        @SerialName("school_id") val schoolId: String,
        @SerialName("student_id") val studentId: String,
        @SerialName("guardian_name") val guardianName: String?,
        @SerialName("guardian_phone") val guardianPhone: String?,
        @SerialName("emergency_contact") val emergencyContact: String?,
        val notes: String?,
        @SerialName("updated_at_ms") val updatedAtMs: Long
    )

    @Serializable
    private data class StudentFinanceRow(
        @SerialName("school_id") val schoolId: String,
        @SerialName("student_id") val studentId: String,
        @SerialName("outstanding_amount") val outstandingAmount: Double,
        @SerialName("fee_status") val feeStatus: String,
        @SerialName("updated_at_ms") val updatedAtMs: Long
    )

    @Serializable
    private data class CardRow(
        @SerialName("school_id") val schoolId: String,
        val id: String,
        @SerialName("card_identifier") val cardIdentifier: String,
        @SerialName("student_id") val studentId: String,
        @SerialName("student_number") val studentNumber: String,
        @SerialName("qr_payload") val qrPayload: String,
        val status: String,
        @SerialName("issue_date_ms") val issueDate: Long,
        @SerialName("activation_date_ms") val activationDate: Long? = null,
        @SerialName("deactivation_date_ms") val deactivationDate: Long? = null,
        @SerialName("replaced_by_card_id") val replacedByCardId: String? = null,
        val reason: String? = null,
        val notes: String? = null,
        @SerialName("updated_at_ms") val updatedAt: Long,
        @SerialName("is_deleted") val isDeleted: Boolean = false
    ) {
        fun toEntity() = CardEntity(id, cardIdentifier, studentId, studentNumber, qrPayload, status,
            issueDate, activationDate ?: 0L, deactivationDate, replacedByCardId, reason, notes.orEmpty(), updatedAt, isDeleted)
        companion object {
            fun from(c: CardEntity, school: String) = CardRow(school, c.id, c.cardIdentifier, c.studentId,
                c.studentNumber, c.qrPayload, c.status, c.issueDate, c.activationDate,
                c.deactivationDate, c.replacedByCardId, c.reason, c.notes, c.updatedAt, c.isDeleted)
        }
    }

    @Serializable
    private data class GateLogRow(
        @SerialName("school_id") val schoolId: String,
        val id: String,
        @SerialName("student_id") val studentId: String? = null,
        @SerialName("student_number") val studentNumber: String? = null,
        @SerialName("student_name") val studentName: String? = null,
        @SerialName("card_id") val cardId: String? = null,
        @SerialName("card_identifier") val cardIdentifier: String? = null,
        @SerialName("qr_payload") val qrPayload: String? = null,
        val decision: String,
        @SerialName("gate_location") val gateLocation: String? = null,
        @SerialName("timestamp_ms") val timestamp: Long,
        @SerialName("fee_status") val feeStatus: String? = null,
        @SerialName("card_status") val cardStatus: String? = null,
        @SerialName("is_day_scholar") val isDayScholar: Boolean? = null,
        @SerialName("is_approved") val isApproved: Boolean? = null,
        val reason: String? = null,
        @SerialName("is_offline_decision") val isOfflineDecision: Boolean = false,
        @SerialName("data_sync_timestamp_at_scan") val dataSyncTimestampAtScan: Long? = null,
        @SerialName("guard_name") val guardName: String? = null,
        @SerialName("device_identifier") val deviceIdentifier: String? = null
    ) {
        fun toEntity(gradeClassFallback: String = "") = ScanLogEntity(
            id = id,
            studentId = studentId,
            studentNumber = studentNumber,
            studentName = studentName ?: "Student",
            gradeClass = gradeClassFallback,
            cardId = cardId,
            cardIdentifier = cardIdentifier,
            qrPayload = qrPayload.orEmpty(),
            decision = decision,
            feeStatus = feeStatus,
            cardStatus = cardStatus,
            isDayScholar = isDayScholar ?: true,
            isApproved = isApproved ?: (decision == "APPROVED"),
            reason = reason.orEmpty(),
            isOfflineDecision = isOfflineDecision,
            dataSyncTimestampAtScan = dataSyncTimestampAtScan ?: timestamp,
            timestamp = timestamp,
            guardName = guardName ?: "Gate Staff",
            deviceIdentifier = deviceIdentifier ?: "GateTerminal",
            gateLocation = gateLocation ?: "Gate 1 (Main Entrance)",
            isSyncedToCloud = true
        )

        companion object {
            fun from(l: ScanLogEntity, school: String) = GateLogRow(
                school, l.id, l.studentId, l.studentNumber ?: "UNKNOWN", l.studentName,
                l.cardId, l.cardIdentifier, l.qrPayload, l.decision, l.gateLocation,
                l.timestamp, l.feeStatus, l.cardStatus, l.isDayScholar, l.isApproved,
                l.reason, l.isOfflineDecision, l.dataSyncTimestampAtScan, l.guardName, l.deviceIdentifier
            )
        }
    }

    @Serializable
    private data class MealEligibilityRow(
        @SerialName("school_id") val schoolId: String,
        @SerialName("student_id") val studentId: String,
        @SerialName("meal_type") val mealType: String,
        @SerialName("is_eligible") val isEligible: Boolean,
        @SerialName("effective_from") val effectiveFrom: String,
        @SerialName("effective_until") val effectiveUntil: String? = null,
        @SerialName("updated_by") val updatedBy: String,
        @SerialName("updated_at") val updatedAt: String
    )

    @Serializable
    private data class MealRow(
        @SerialName("school_id") val schoolId: String,
        val id: String,
        @SerialName("student_id") val studentId: String,
        @SerialName("student_number") val studentNumber: String,
        @SerialName("student_name") val studentName: String,
        @SerialName("grade_class") val gradeClass: String,
        @SerialName("meal_type") val mealType: String,
        @SerialName("meal_date") val mealDate: String,
        val status: String,
        val notes: String,
        @SerialName("serving_station") val servingStation: String,
        @SerialName("timestamp_ms") val timestamp: Long
    ) {
        fun toEntity() = MealRecordEntity(id, studentId, studentNumber, studentName, gradeClass,
            mealType, mealDate, timestamp, servingStation, status, notes, true, false, "SYNCED", null)
        companion object {
            fun from(m: MealRecordEntity, school: String) = MealRow(
                school, m.id, m.studentId, m.studentNumber, m.studentName, m.gradeClass,
                m.mealType, m.mealDate, m.status, m.notes, m.serverName, m.timestamp
            )
        }
    }

    @Serializable
    private data class AttendanceRow(
        @SerialName("school_id") val schoolId: String,
        val id: String,
        @SerialName("student_id") val studentId: String,
        @SerialName("student_number") val studentNumber: String,
        @SerialName("student_name") val studentName: String,
        @SerialName("grade_class") val gradeClass: String,
        val subject: String,
        @SerialName("session_name") val sessionName: String,
        @SerialName("lesson_date") val lessonDate: String,
        @SerialName("timestamp_ms") val timestamp: Long,
        @SerialName("teacher_name") val teacherName: String,
        @SerialName("is_present") val isPresent: Boolean,
        val notes: String,
        @SerialName("is_correction") val isCorrection: Boolean,
        @SerialName("corrected_by") val correctedBy: String?,
        @SerialName("updated_at_ms") val updatedAt: Long
    ) {
        fun toEntity() = AttendanceRecordEntity(
            id, studentId, studentNumber, studentName, gradeClass, subject, sessionName,
            lessonDate, timestamp, teacherName, isPresent, notes, isCorrection, correctedBy, true
        )
        companion object {
            fun from(a: AttendanceRecordEntity, school: String) = AttendanceRow(
                school, a.id, a.studentId, a.studentNumber, a.studentName, a.gradeClass,
                a.subject, a.sessionName, a.lessonDate, a.timestamp, a.teacherName,
                a.isPresent, a.notes, a.isCorrection, a.correctedBy, a.timestamp
            )
        }
    }

    @Serializable
    private data class ExamExceptionRow(
        @SerialName("school_id") val schoolId: String,
        val id: String,
        @SerialName("student_id") val studentId: String,
        @SerialName("student_number") val studentNumber: String,
        @SerialName("student_name") val studentName: String,
        @SerialName("exam_code") val examCode: String,
        @SerialName("requested_by_bursar") val requestedByBursar: String,
        @SerialName("recommendation_reason") val recommendationReason: String,
        @SerialName("is_approved") val isApproved: Boolean,
        @SerialName("approved_by_head_teacher") val approvedByHeadTeacher: String?,
        @SerialName("requested_at_ms") val requestedAt: Long,
        @SerialName("approved_at_ms") val approvedAt: Long?,
        @SerialName("decision_status") val decisionStatus: String = if (isApproved) "APPROVED" else "PENDING",
        @SerialName("decision_reason") val decisionReason: String? = null,
        @SerialName("updated_at_ms") val updatedAt: Long
    ) {
        fun toEntity() = ExamExceptionEntity(
            id = id,
            studentId = studentId,
            studentNumber = studentNumber,
            studentName = studentName,
            examCode = examCode,
            requestedByBursar = requestedByBursar,
            recommendationReason = recommendationReason,
            isApproved = isApproved,
            approvedByHeadTeacher = approvedByHeadTeacher,
            requestedAt = requestedAt,
            approvedAt = approvedAt,
            isSyncedToCloud = true,
            decisionStatus = decisionStatus,
            decisionReason = decisionReason,
            updatedAt = updatedAt
        )
        companion object {
            fun from(e: ExamExceptionEntity, school: String) = ExamExceptionRow(
                school, e.id, e.studentId, e.studentNumber, e.studentName, e.examCode,
                e.requestedByBursar, e.recommendationReason, e.isApproved,
                e.approvedByHeadTeacher, e.requestedAt, e.approvedAt,
                e.decisionStatus, e.decisionReason,
                e.updatedAt
            )
        }
    }

    private companion object {
        val LTC_SCHOOL_ID = SCHOLINK_LTC_SCHOOL_ID
        const val PHOTO_BUCKET = "student-photos"
        const val MAX_PHOTO_BYTES = 5 * 1024 * 1024
        const val PAGE_SIZE = 500L
    }
}
