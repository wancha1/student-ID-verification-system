package com.example

import com.example.model.Student
import org.junit.Assert.assertTrue
import org.junit.Test

class StudentRegistrationApprovalPolicyTest {

    private fun student(registrationStatus: String) = Student(
        studentNumber = "LTC-TEST-001",
        firstName = "Synthetic",
        lastName = "Student",
        gradeClass = "Senior 1-A",
        registrationStatus = registrationStatus
    )

    @Test
    fun legacyPendingAndRejectedStatesNeverBlockV1Registration() {
        assertTrue(student("APPROVED").isEntryApproved)
        assertTrue(student("PENDING").isEntryApproved)
        assertTrue(student("REJECTED").isEntryApproved)
    }

    @Test
    fun newStudentsDefaultToImmediatelyActiveRegistration() {
        assertTrue(Student(
            studentNumber = "LTC-TEST-002",
            firstName = "Synthetic",
            lastName = "Student",
            gradeClass = "Senior 1-A"
        ).isEntryApproved)
    }
}
