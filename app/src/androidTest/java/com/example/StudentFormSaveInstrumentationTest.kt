package com.example

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import com.example.model.Student
import com.example.ui.admin.StudentFormDialog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test

/**
 * Verifies the Compose form's save callback, not merely that the dialog opens.
 * No database, cloud backend, or real student data is involved.
 */
class StudentFormSaveInstrumentationTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun registrationFormSubmitsEnteredStudent() {
        var submitted: Student? = null

        composeRule.setContent {
            MaterialTheme {
                StudentFormDialog(
                    initialStudent = null,
                    onDismiss = {},
                    onSave = { submitted = it }
                )
            }
        }

        composeRule.onNodeWithTag("input_form_student_id")
            .performScrollTo()
            .performTextInput("LTC-SYN-9001")
        composeRule.onNodeWithTag("input_form_first_name")
            .performScrollTo()
            .performTextInput("Synthetic")
        composeRule.onNodeWithTag("input_form_last_name")
            .performScrollTo()
            .performTextInput("Registrant")

        composeRule.onNodeWithTag("button_form_save_student")
            .performScrollTo()
            .performClick()

        composeRule.runOnIdle {
            assertNotNull("Save must invoke the callback", submitted)
            assertEquals("LTC-SYN-9001", submitted?.studentNumber)
            assertEquals("Synthetic", submitted?.firstName)
            assertEquals("Registrant", submitted?.lastName)
            assertEquals("Unassigned", submitted?.gradeClass)
        }
    }

    @Test
    fun editFormSubmitsUpdatedFieldsAndPreservesIdentity() {
        val original = Student(
            id = "synthetic-edit-id-9002",
            studentNumber = "LTC-SYN-9002",
            firstName = "Before",
            lastName = "Edit",
            gradeClass = "Senior 2-A"
        )
        var submitted: Student? = null

        composeRule.setContent {
            MaterialTheme {
                StudentFormDialog(
                    initialStudent = original,
                    onDismiss = {},
                    onSave = { submitted = it }
                )
            }
        }

        composeRule.onNodeWithTag("input_form_first_name")
            .performScrollTo()
            .performClick()
        composeRule.onNodeWithTag("input_form_first_name")
            .performTextInput("Updated")
        composeRule.onNodeWithTag("button_form_save_student")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()

        composeRule.runOnIdle {
            assertNotNull("Edit save must invoke the callback", submitted)
            assertEquals(original.id, submitted?.id)
            assertEquals(original.studentNumber, submitted?.studentNumber)
            assertEquals("Updated", submitted?.firstName)
            assertEquals(original.lastName, submitted?.lastName)
        }
    }
}
