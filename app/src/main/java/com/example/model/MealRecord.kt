package com.example.model

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

enum class MealType(
    val displayName: String,
    val operatingHours: String,
    val iconName: String
) {
    BREAKFAST("Breakfast", "06:30 - 08:30", "BakeryDining"),
    LUNCH("Lunch", "12:00 - 14:00", "Restaurant"),
    DINNER("Supper", "18:00 - 20:00", "DinnerDining"),
    SPECIAL_SNACK("Evening Tea", "16:00 - 17:00", "Coffee");

    /** Breakfast and evening tea are retained only for historical record compatibility. */
    val isEnabledForServing: Boolean get() = this == LUNCH || this == DINNER;

    val label: String get() = displayName
    val timeWindow: String get() = operatingHours
}

enum class MealSyncState { PENDING, SYNCED, DUPLICATE_CONFLICT, REJECTED_BY_SERVER, VOIDED }

enum class MealServingStatus {
    SERVED,
    BLOCKED_DOUBLE_SERVING,
    BLOCKED_NO_MEAL_CLEARANCE,
    POLICY_PENDING
}

data class MealRecord(
    val id: String = UUID.randomUUID().toString(),
    val studentId: String,
    val studentNumber: String,
    val studentName: String,
    val gradeClass: String,
    val mealType: MealType,
    val mealDate: String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date()),
    val timestamp: Long = System.currentTimeMillis(),
    val serverName: String = "Chef Jackson Omondi",
    val status: MealServingStatus = MealServingStatus.SERVED,
    val notes: String = "",
    /** True when another device or the server rejected this event as a terminal conflict. */
    val syncConflict: Boolean = false,
    val syncStatus: MealSyncState = MealSyncState.PENDING,
    val syncError: String? = null,
    val retryCount: Int = 0,
    val nextRetryAt: Long? = null,
    val needsAttention: Boolean = false,
    /** Immutable server receipt required to reconcile a terminal rejection. */
    val rejectionReceiptId: String? = null
)

sealed class MealVerificationResult {
    data class Success(val record: MealRecord) : MealVerificationResult()
    data class BlockedDoubleServing(
        val student: Student,
        val mealType: MealType,
        val previousRecord: MealRecord
    ) : MealVerificationResult()
    data class StudentNotFound(val rawCode: String) : MealVerificationResult() {
        val scannedCode: String get() = rawCode
    }
    data class VerificationProblem(val message: String) : MealVerificationResult()
    data class BlockedNoClearance(val student: Student, val reason: String) : MealVerificationResult()
    data class PolicyPending(val student: Student, val reason: String) : MealVerificationResult()
}
