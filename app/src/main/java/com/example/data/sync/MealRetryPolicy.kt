package com.example.data.sync

data class MealRetrySchedule(
    val retryCount: Int,
    val nextRetryAt: Long?,
    val needsAttention: Boolean
)

/** Bounded exponential retry policy for retryable and unknown meal sync outcomes. */
internal object MealRetryPolicy {
    const val MAX_ATTEMPTS = 5
    private const val BASE_DELAY_MS = 30_000L
    private const val MAX_DELAY_MS = 6 * 60 * 60 * 1000L

    fun next(currentRetryCount: Int, now: Long): MealRetrySchedule {
        val attempt = currentRetryCount + 1
        if (attempt >= MAX_ATTEMPTS) {
            return MealRetrySchedule(attempt, null, needsAttention = true)
        }
        val exponent = (attempt - 1).coerceAtMost(10)
        val delay = (BASE_DELAY_MS * (1L shl exponent)).coerceAtMost(MAX_DELAY_MS)
        return MealRetrySchedule(attempt, now + delay, needsAttention = false)
    }
}
