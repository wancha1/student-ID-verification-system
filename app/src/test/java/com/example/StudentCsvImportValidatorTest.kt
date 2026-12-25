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

    @Test
    fun validatesOneThousandStudentRowsAndResolvesEveryPermanentClassAndStreamId() {
        val rows = (1..1_000).joinToString("\n") { index ->
            val (className, streamName) = when ((index - 1) % 6) {
                0 -> "S1" to "A"
                1 -> "S2" to "B"
                2 -> "S3" to "C"
                3 -> "S4" to "D"
                4 -> "S5" to "Science 1"
                else -> "S6" to "Arts"
            }
            "LTC${index.toString().padStart(4, '0')},Student${index},Surname${index},Male,$className,$streamName"
        }
        val allClasses = listOf(
            SchoolClassEntity("class-s1", "school-1", "S1", "O_LEVEL"),
            SchoolClassEntity("class-s2", "school-1", "S2", "O_LEVEL"),
            SchoolClassEntity("class-s3", "school-1", "S3", "O_LEVEL"),
            SchoolClassEntity("class-s4", "school-1", "S4", "O_LEVEL"),
            SchoolClassEntity("class-s5", "school-1", "S5", "A_LEVEL"),
            SchoolClassEntity("class-s6", "school-1", "S6", "A_LEVEL")
        )
        val allStreams = allClasses.flatMap { schoolClass ->
            val names = if (schoolClass.name in setOf("S1", "S2", "S3", "S4")) {
                listOf("A", "B", "C", "D")
            } else {
                listOf("Science 1", "Science 2", "Arts")
            }
            names.mapIndexed { index, name ->
                SchoolStreamEntity("stream-${schoolClass.name.lowercase()}-$index", "school-1", schoolClass.id, name)
            }
        }
        val csv = "student_number,first_name,last_name,gender,class,stream\n$rows"

        val preview = StudentCsvImportValidator.preview(csv, allClasses, allStreams, emptySet())

        assertTrue("A valid 1,000-row roster should be importable: ${preview.fileErrors} / ${preview.invalidRows.take(5)}", preview.canImport)
        assertEquals(1_000, preview.rows.size)
        assertEquals(1_000, preview.validRows.size)
        assertEquals(0, preview.invalidRows.size)
        assertTrue(preview.rows.all { it.classId != null && it.streamId != null })
        assertEquals("class-s1", preview.rows.first().classId)
        assertEquals("class-s4", preview.rows.last().classId)
    }
}
