package com.example.util

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Canonical school business-date calculations.
 *
 * All date-only school records use Africa/Kampala, regardless of the Android
 * device's configured timezone. Event timestamps remain epoch milliseconds.
 */
object SchoolDateUtils {
    const val TIMEZONE_ID = "Africa/Kampala"

    private val schoolZone: ZoneId = ZoneId.of(TIMEZONE_ID)
    private val dateFormatter: DateTimeFormatter = DateTimeFormatter.ISO_LOCAL_DATE

    /** Returns the Kampala calendar date for an event timestamp. */
    fun dateAt(epochMillis: Long): String =
        Instant.ofEpochMilli(epochMillis)
            .atZone(schoolZone)
            .toLocalDate()
            .format(dateFormatter)

    /** Returns the current date in the school's timezone. */
    fun today(): String = dateAt(System.currentTimeMillis())
}
