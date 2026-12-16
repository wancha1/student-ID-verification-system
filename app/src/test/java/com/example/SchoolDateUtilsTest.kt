package com.example

import com.example.util.SchoolDateUtils
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant
import java.util.TimeZone

class SchoolDateUtilsTest {

    @Test
    fun dateChangesAtKampalaMidnightNotUtcMidnight() {
        val justBeforeKampalaMidnight = Instant.parse("2026-12-15T20:59:59Z").toEpochMilli()
        val atKampalaMidnight = Instant.parse("2026-12-15T21:00:00Z").toEpochMilli()

        assertEquals("2026-12-15", SchoolDateUtils.dateAt(justBeforeKampalaMidnight))
        assertEquals("2026-12-16", SchoolDateUtils.dateAt(atKampalaMidnight))
    }

    @Test
    fun dateIsIndependentOfDeviceDefaultTimezone() {
        val originalTimezone = TimeZone.getDefault()
        val eventInstant = Instant.parse("2026-12-15T21:30:00Z").toEpochMilli()

        try {
            TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
            val losAngelesResult = SchoolDateUtils.dateAt(eventInstant)

            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tokyo"))
            val tokyoResult = SchoolDateUtils.dateAt(eventInstant)

            assertEquals("2026-12-16", losAngelesResult)
            assertEquals(losAngelesResult, tokyoResult)
        } finally {
            TimeZone.setDefault(originalTimezone)
        }
    }
}
