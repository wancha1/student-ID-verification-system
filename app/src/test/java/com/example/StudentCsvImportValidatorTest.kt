package com.example

import com.example.data.importing.StudentCsvImportValidator
import com.example.data.local.SchoolClassEntity
import com.example.data.local.SchoolStreamEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StudentCsvImportValidatorTest {
    private val classes = listOf(
        SchoolClassEntity("class-s1", "school-1", "S1", "O_LEVEL"),
        SchoolClassEntity("class-s5", "school-1", "S5", "A_LEVEL")
    )
    private val streams = listOf(
        SchoolStreamEntity("stream-s1-a", "school-1", "class-s1", "A"),
        SchoolStreamEntity("stream-s5-arts", "school-1", "class-s5", "Arts")
    )

    @Test
    fun validRowsResolvePermanentClassAndStreamIds() {
        val csv = "student_number,first_name,last_name,gender,class,stream\nLTC001,John,Okello,Male,S1,A\nLTC002,Mary,Auma,Female,S5,Arts"
        val preview = StudentCsvImportValidator.preview(csv, classes, streams, emptySet())
        assertTrue(preview.canImport)
        assertEquals(2, preview.validRows.size)
        assertEquals("class-s1", preview.rows[0].classId)
        assertEquals("stream-s5-arts", preview.rows[1].streamId)
    }

    @Test
    fun rejectsExistingAndRepeatedAdmissionNumbers() {
        val csv = "student_number,first_name,last_name,gender,class,stream\nLTC001,John,Okello,Male,S1,A\nLTC001,Mary,Auma,Female,S5,Arts\nLTC002,Peter,Ocen,Male,S1,A"
        val preview = StudentCsvImportValidator.preview(csv, classes, streams, setOf("LTC002"))
        assertFalse(preview.canImport)
        assertTrue(preview.rows[0].errors.isNotEmpty())
        assertTrue(preview.rows[1].errors.any { it.contains("duplicated") })
        assertTrue(preview.rows[2].errors.any { it.contains("already exists") })
    }

    @Test
    fun rejectsStreamThatBelongsToAnotherClass() {
        val csv = "student_number,first_name,last_name,gender,class,stream\nLTC001,John,Okello,Male,S1,Arts"
        val preview = StudentCsvImportValidator.preview(csv, classes, streams, emptySet())
        assertFalse(preview.canImport)
        assertTrue(preview.rows.single().errors.any { it.contains("not available in S1") })
    }
}
