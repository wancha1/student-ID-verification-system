package com.example

import com.example.model.AccessStatus
import com.example.model.FeeStatus
import com.example.model.Student
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StudentRegistrationApprovalPolicyTest {

    private fun student(registrationStatus: String) = Student(
        studentNumber = "LTC-TEST-001",
        firstName = "Synthetic",
        lastName = "Student",
        gradeClass = "Senior 1-A",
        isDayScholar = true,
        feesStatus = FeeStatus.CLEARED,
        accessStatus = AccessStatus.APPROVED,
        registrationStatus = registrationStatus
    )

    @Test
    fun approvedRegistrationCanPassTheRegistrationGate() {
        assertTrue(student("APPROVED").isEntryApproved)
    }

    @Test
    fun pendingRegistrationCannotPassEvenWhenFeesAndAccessAreApproved() {
        assertFalse(student("PENDING").isEntryApproved)
    }

    @Test
    fun rejectedRegistrationCannotPassEvenWhenFeesAndAccessAreApproved() {
        assertFalse(student("REJECTED").isEntryApproved)
    }
}
