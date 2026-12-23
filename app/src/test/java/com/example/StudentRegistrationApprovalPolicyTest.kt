package com.example

import com.example.model.Student
import org.junit.Assert.assertTrue
import org.junit.Test

class StudentRegistrationApprovalPolicyTest {
    @Test
    fun legacyPendingAndRejectedStatesNeverBlockV1Registration() {
        listOf("APPROVED", "PENDING", "REJECTED").forEach { status ->
            val student = Student(
                studentNumber = "LTC-TEST-001",
                firstName = "Synthetic",
                lastName = "Student",
                gradeClass = "S1-A",
                registrationStatus = status
            )
            assertTrue("Legacy status $status must not block V1", student.isEntryApproved)
        }
    }

    @Test
    fun newStudentsAreImmediatelyActive() {
        val student = Student(
            studentNumber = "LTC-TEST-002",
            firstName = "Synthetic",
            lastName = "Student",
            gradeClass = "S1-A"
        )
        assertTrue(student.isEntryApproved)
    }
}
