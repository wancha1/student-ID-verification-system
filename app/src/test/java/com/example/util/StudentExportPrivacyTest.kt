package com.example.util

import com.example.model.FeeStatus
import com.example.model.Student
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StudentExportPrivacyTest {

    private fun sensitiveStudent() = Student(
        studentNumber = "SYN-PRIVACY-001",
        firstName = "Synthetic",
        lastName = "Student",
        gradeClass = "Senior 1-A",
        transportRoute = "PRIVATE-ROUTE-SECRET",
        feesStatus = FeeStatus.OUTSTANDING,
        guardianName = "PRIVATE-GUARDIAN-NAME",
        guardianPhone = "+256700123456",
        qrToken = "LEGACY-QR-SECRET"
    )

    @Test
    fun newStudentDefaultsToOutstandingFees() {
        val student = Student(
            studentNumber = "SYN-DEFAULT-001",
            firstName = "New",
            lastName = "Student",
            gradeClass = "Senior 1-A"
        )

        assertEquals(FeeStatus.OUTSTANDING, student.feesStatus)
    }

    @Test
    fun studentExportsExcludePrivateAndLegacyIdentifiersInEveryFormat() {
        val student = sensitiveStudent()

        ExportFormat.values().forEach { format ->
            val exported = ExportManager.generateStudentsExport(listOf(student), format)

            assertTrue("$format should retain student number", exported.contains("SYN-PRIVACY-001"))
            assertTrue("$format should retain student name", exported.contains("Synthetic Student"))
            assertFalse("$format leaked guardian name", exported.contains("PRIVATE-GUARDIAN-NAME"))
            assertFalse("$format leaked guardian phone", exported.contains("+256700123456"))
            assertFalse("$format leaked transport route", exported.contains("PRIVATE-ROUTE-SECRET"))
            assertFalse("$format leaked legacy QR token", exported.contains("LEGACY-QR-SECRET"))
        }
    }
}
