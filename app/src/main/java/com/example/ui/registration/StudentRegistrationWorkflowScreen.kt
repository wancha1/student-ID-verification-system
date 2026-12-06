package com.example.ui.registration

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Divider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.data.registration.StudentRegistrationBatch
import com.example.data.registration.StudentRegistrationPayload
import com.example.data.registration.StudentRegistrationRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull
import java.util.UUID

@Composable
fun StudentRegistrationWorkflowScreen(
    isAdmin: Boolean,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: StudentRegistrationViewModel = viewModel(
        factory = StudentRegistrationViewModel.factory(LocalContext.current)
    )
) {
    val context = LocalContext.current
    val batches by viewModel.batches.collectAsState()
    val requests by viewModel.requests.collectAsState()
    val selectedBatch by viewModel.selectedBatch.collectAsState()
    val selectedRequests by viewModel.selectedRequests.collectAsState()
    val page by viewModel.page.collectAsState()
    val loading by viewModel.loading.collectAsState()
    val submitting by viewModel.submitting.collectAsState()
    val feedback by viewModel.feedback.collectAsState()
    val history by viewModel.history.collectAsState()
    val historyLoading by viewModel.historyLoading.collectAsState()

    var previewRecords by remember { mutableStateOf<List<StudentRegistrationPayload>>(emptyList()) }
    var importError by remember { mutableStateOf<String?>(null) }
    var showRejectDialog by remember { mutableStateOf(false) }
    var historyRequest by remember { mutableStateOf<StudentRegistrationRequest?>(null) }
    var rejectionReason by remember { mutableStateOf("") }
    var editingPayload by remember { mutableStateOf<StudentRegistrationPayload?>(null) }
    var editStudentNumber by remember { mutableStateOf("") }
    var editFirstName by remember { mutableStateOf("") }
    var editLastName by remember { mutableStateOf("") }
    var editGradeClass by remember { mutableStateOf("") }
    var editIsDayScholar by remember { mutableStateOf(false) }
    var editDayScholarType by remember { mutableStateOf("") }
    var editTransportRoute by remember { mutableStateOf("") }
    var editGender by remember { mutableStateOf("") }
    var editGuardianName by remember { mutableStateOf("") }
    var editGuardianPhone by remember { mutableStateOf("") }
    var editEmergencyContact by remember { mutableStateOf("") }
    var editHomeroomTeacher by remember { mutableStateOf("") }
    var editAcademicYear by remember { mutableStateOf("") }
    var editNotes by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()

    val csvPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            scope.launch {
                try {
                    val csv = withContext(Dispatchers.IO) {
                        context.contentResolver.openInputStream(uri)
                            ?.bufferedReader()
                            ?.use { it.readText() }
                            ?: error("Could not open the selected file.")
                    }
                    previewRecords = parseStudentCsv(csv)
                    importError = null
                } catch (error: Exception) {
                    previewRecords = emptyList()
                    importError = error.localizedMessage ?: "Could not read this CSV file."
                }
            }
        }
    }

    LaunchedEffect(Unit) {
        viewModel.refreshBatches()
    }

    Scaffold(modifier = modifier.fillMaxSize()) { insets ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(insets)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = {
                    if (selectedBatch != null) viewModel.closeBatch() else onBack()
                }) {
                    Text("Back")
                }
                Text(
                    text = if (isAdmin) "Registration approvals" else "Student batch submissions",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )
            }

            feedback?.let {
                Text(it, color = MaterialTheme.colorScheme.primary)
            }
            importError?.let {
                Text(it, color = MaterialTheme.colorScheme.error)
            }

            if (selectedBatch == null) {
                if (!isAdmin) {
                    Text(
                        "Upload a CSV roster. Each row becomes a pending registration request; no student record or active card is created until an Admin approves it.",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Text(
                        "Fee clearance and gate access are assigned separately by authorized staff. CSV values cannot grant either permission.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        "CSV columns: student_number, first_name, last_name, grade_class. Optional: is_day_scholar, day_scholar_type, transport_route, gender, guardian_name, guardian_phone, emergency_contact, homeroom_teacher, academic_year, notes.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        "Save the roster as a UTF-8 CSV. Use one student per row; quote values containing commas. Maximum 1,500 students per batch.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedButton(
                        onClick = { csvPicker.launch(arrayOf("text/*", "application/vnd.ms-excel")) },
                        enabled = !submitting
                    ) {
                        Text("Choose student CSV")
                    }

                    if (previewRecords.isNotEmpty()) {
                        Text(
                            "Preview: ${previewRecords.size} students",
                            fontWeight = FontWeight.SemiBold
                        )
                        Text("Showing the first ${minOf(previewRecords.size, 8)} rows")
                        previewRecords.take(8).forEach { record ->
                            Text("${record.studentNumber} • ${record.firstName} ${record.lastName} • ${record.gradeClass}")
                        }
                        Button(
                            onClick = {
                                viewModel.submitBatch(previewRecords) {
                                    previewRecords = emptyList()
                                }
                            },
                            enabled = !submitting
                        ) {
                            Text(if (submitting) "Submitting…" else "Submit ${previewRecords.size} records")
                        }
                    }
                }

                Text(
                    if (isAdmin) "Pending and completed batches" else "Your submitted batches",
                    fontWeight = FontWeight.SemiBold
                )
                if (loading && batches.isEmpty()) {
                    CircularProgressIndicator()
                } else {
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(batches, key = { it.id }) { batch ->
                            BatchCard(batch = batch, onClick = { viewModel.openBatch(batch) })
                        }
                    }
                }
            } else {
                val batch = selectedBatch!!
                Text(
                    "${batch.totalCount} student records • ${batch.submissionType.lowercase()} • ${batch.status.lowercase()}",
                    style = MaterialTheme.typography.bodyMedium
                )
                if (isAdmin) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { viewModel.selectCurrentPage() }) {
                            Text("Select page")
                        }
                        TextButton(onClick = { viewModel.clearSelection() }) {
                            Text("Clear selection")
                        }
                    }
                    Text("${selectedRequests.size} selected across pages")
                }

                if (loading) {
                    CircularProgressIndicator()
                } else {
                    LazyColumn(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(requests, key = { it.id }) { request ->
                            val firstName = request.payload.string("first_name")
                            val lastName = request.payload.string("last_name")
                            val grade = request.payload.string("grade_class")
                            Card(modifier = Modifier.fillMaxWidth()) {
                                Row(
                                    modifier = Modifier.padding(12.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    if (isAdmin && request.status == "PENDING") {
                                        Checkbox(
                                            checked = selectedRequests.containsKey(request.id),
                                            onCheckedChange = { viewModel.toggleSelection(request) }
                                        )
                                    }
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            "${request.studentNumber} • $firstName $lastName",
                                            fontWeight = FontWeight.SemiBold
                                        )
                                        Text(grade, style = MaterialTheme.typography.bodySmall)
                                        Text(
                                            request.status,
                                            color = when (request.status) {
                                                "APPROVED" -> MaterialTheme.colorScheme.primary
                                                "REJECTED" -> MaterialTheme.colorScheme.error
                                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                                            },
                                            style = MaterialTheme.typography.labelMedium
                                        )
                                        if (!request.rejectionReason.isNullOrBlank()) {
                                            Text(
                                                "Reason: ${request.rejectionReason}",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.error
                                            )
                                        }
                                        TextButton(
                                            onClick = {
                                                historyRequest = request
                                                viewModel.loadHistory(request.id)
                                            }
                                        ) {
                                            Text("View history")
                                        }
                                        if (!isAdmin && request.status == "REJECTED") {
                                            OutlinedButton(
                                                onClick = {
                                                    val payload = request.toRegistrationPayload()
                                                    editingPayload = payload
                                                    editStudentNumber = payload.studentNumber
                                                    editFirstName = payload.firstName
                                                    editLastName = payload.lastName
                                                    editGradeClass = payload.gradeClass
                                                    editIsDayScholar = payload.isDayScholar
                                                    editDayScholarType = payload.dayScholarType
                                                    editTransportRoute = payload.transportRoute
                                                    editGender = payload.gender
                                                    editGuardianName = payload.guardianName
                                                    editGuardianPhone = payload.guardianPhone
                                                    editEmergencyContact = payload.emergencyContact
                                                    editHomeroomTeacher = payload.homeroomTeacher
                                                    editAcademicYear = payload.academicYear
                                                    editNotes = payload.notes
                                                },
                                                enabled = !submitting
                                            ) {
                                                Text("Edit & resubmit")
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(onClick = { viewModel.loadPage(page - 1) }, enabled = page > 0 && !loading) {
                        Text("Previous")
                    }
                    Text("Page ${page + 1} of ${maxOf(1, (batch.totalCount + 49) / 50)}")
                    TextButton(
                        onClick = { viewModel.loadPage(page + 1) },
                        enabled = requests.size == 50 && (page + 1) * 50 < batch.totalCount && !loading
                    ) {
                        Text("Next")
                    }
                }

                if (isAdmin) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = { viewModel.approveSelected() },
                            enabled = selectedRequests.isNotEmpty() && !submitting
                        ) {
                            Text(if (submitting) "Processing…" else "Approve selected")
                        }
                        OutlinedButton(
                            onClick = { showRejectDialog = true },
                            enabled = selectedRequests.isNotEmpty() && !submitting
                        ) {
                            Text("Reject selected")
                        }
                    }
                }
            }
        }
    }

    if (editingPayload != null) {
        AlertDialog(
            onDismissRequest = { editingPayload = null },
            title = { Text("Correct rejected student") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = editStudentNumber,
                        onValueChange = { editStudentNumber = it },
                        label = { Text("Student number") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = editFirstName,
                        onValueChange = { editFirstName = it },
                        label = { Text("First name") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = editLastName,
                        onValueChange = { editLastName = it },
                        label = { Text("Last name") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = editGradeClass,
                        onValueChange = { editGradeClass = it },
                        label = { Text("Class / stream") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = editIsDayScholar,
                            onCheckedChange = { editIsDayScholar = it }
                        )
                        Text("Day scholar")
                    }
                    OutlinedTextField(
                        value = editDayScholarType,
                        onValueChange = { editDayScholarType = it },
                        label = { Text("Day scholar type") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = editTransportRoute,
                        onValueChange = { editTransportRoute = it },
                        label = { Text("Transport route") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = editGender,
                        onValueChange = { editGender = it },
                        label = { Text("Gender") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = editGuardianName,
                        onValueChange = { editGuardianName = it },
                        label = { Text("Guardian name") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = editGuardianPhone,
                        onValueChange = { editGuardianPhone = it },
                        label = { Text("Guardian phone") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = editEmergencyContact,
                        onValueChange = { editEmergencyContact = it },
                        label = { Text("Emergency contact") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = editHomeroomTeacher,
                        onValueChange = { editHomeroomTeacher = it },
                        label = { Text("Homeroom teacher") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = editAcademicYear,
                        onValueChange = { editAcademicYear = it },
                        label = { Text("Academic year") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = editNotes,
                        onValueChange = { editNotes = it },
                        label = { Text("Notes") },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val corrected = editingPayload!!.copy(
                            studentNumber = editStudentNumber.trim().uppercase(),
                            firstName = editFirstName.trim(),
                            lastName = editLastName.trim(),
                            gradeClass = editGradeClass.trim(),
                            isDayScholar = editIsDayScholar,
                            dayScholarType = editDayScholarType.trim(),
                            transportRoute = editTransportRoute.trim(),
                            gender = editGender.trim().ifBlank { "Unspecified" },
                            guardianName = editGuardianName.trim(),
                            guardianPhone = editGuardianPhone.trim(),
                            emergencyContact = editEmergencyContact.trim(),
                            homeroomTeacher = editHomeroomTeacher.trim(),
                            academicYear = editAcademicYear.trim(),
                            notes = editNotes.trim()
                        )
                        if (corrected.studentNumber.isNotBlank() &&
                            corrected.firstName.isNotBlank() &&
                            corrected.lastName.isNotBlank() &&
                            corrected.gradeClass.isNotBlank()
                        ) {
                            viewModel.submitBatch(listOf(corrected)) {
                                editingPayload = null
                                viewModel.closeBatch()
                            }
                        }
                    },
                    enabled = !submitting &&
                        editStudentNumber.isNotBlank() &&
                        editFirstName.isNotBlank() &&
                        editLastName.isNotBlank() &&
                        editGradeClass.isNotBlank()
                ) {
                    Text(if (submitting) "Submitting…" else "Resubmit same record")
                }
            },
            dismissButton = {
                TextButton(onClick = { editingPayload = null }) { Text("Cancel") }
            }
        )
    }

    if (historyRequest != null) {
        val student = historyRequest!!
        AlertDialog(
            onDismissRequest = {
                historyRequest = null
                viewModel.clearHistory()
            },
            title = { Text("Registration history • ${student.studentNumber}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (historyLoading) {
                        CircularProgressIndicator()
                    } else if (history.isEmpty()) {
                        Text("No history events were returned.")
                    } else {
                        LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            items(history, key = { it.id }) { event ->
                                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    Text(
                                        event.eventType.replace('_', ' '),
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    Text(event.occurredAt, style = MaterialTheme.typography.bodySmall)
                                    if (!event.reason.isNullOrBlank()) {
                                        Text("Reason: ${event.reason}", color = MaterialTheme.colorScheme.error)
                                    }
                                    Text(
                                        "Submitted values: ${event.payloadSnapshot.string("student_number")} • ${event.payloadSnapshot.string("first_name")} ${event.payloadSnapshot.string("last_name")} • ${event.payloadSnapshot.string("grade_class")}",
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                }
                                Divider()
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    historyRequest = null
                    viewModel.clearHistory()
                }) { Text("Close") }
            }
        )
    }

    if (showRejectDialog) {
        AlertDialog(
            onDismissRequest = { showRejectDialog = false },
            title = { Text("Reject selected students") },
            text = {
                OutlinedTextField(
                    value = rejectionReason,
                    onValueChange = { rejectionReason = it },
                    label = { Text("Required rejection reason") },
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.rejectSelected(rejectionReason)
                        if (rejectionReason.isNotBlank()) {
                            rejectionReason = ""
                            showRejectDialog = false
                        }
                    },
                    enabled = rejectionReason.isNotBlank() && !submitting
                ) {
                    Text("Confirm rejection")
                }
            },
            dismissButton = {
                TextButton(onClick = { showRejectDialog = false }) { Text("Cancel") }
            }
        )
    }
}

@Composable
private fun BatchCard(batch: StudentRegistrationBatch, onClick: () -> Unit) {
    Card(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp)) {
            Text("${batch.totalCount} students", fontWeight = FontWeight.SemiBold)
            Text("${batch.submissionType.lowercase()} • ${batch.status.lowercase()}")
            Text(batch.submittedAt, style = MaterialTheme.typography.bodySmall)
        }
    }
}

private fun StudentRegistrationRequest.toRegistrationPayload(): StudentRegistrationPayload {
    val data = payload
    return StudentRegistrationPayload(
        requestId = id,
        studentId = studentId,
        studentNumber = studentNumber,
        firstName = data.string("first_name"),
        lastName = data.string("last_name"),
        gradeClass = data.string("grade_class"),
        isDayScholar = data["is_day_scholar"]?.jsonPrimitive?.booleanOrNull ?: false,
        dayScholarType = data.string("day_scholar_type").ifBlank { "DAY_SCHOLAR_BUS" },
        transportRoute = data.string("transport_route"),
        gender = data.string("gender").ifBlank { "Unspecified" },
        avatarColorSeed = data["avatar_color_seed"]?.jsonPrimitive?.longOrNull ?: 42L,
        guardianName = data.string("guardian_name"),
        guardianPhone = data.string("guardian_phone"),
        emergencyContact = data.string("emergency_contact"),
        homeroomTeacher = data.string("homeroom_teacher"),
        academicYear = data.string("academic_year"),
        notes = data.string("notes"),
        qrToken = data.string("qr_token")
    )
}

private fun JsonObject.string(key: String): String =
    this[key]?.jsonPrimitive?.contentOrNull.orEmpty()

private fun parseStudentCsv(csv: String): List<StudentRegistrationPayload> {
    val rows = parseCsvRows(csv).filter { row -> row.any { it.isNotBlank() } }
    require(rows.size >= 2) { "CSV must include a header and at least one student row." }

    val headers = rows.first().map { it.trim().removePrefix("\uFEFF").lowercase() }
    val required = listOf("student_number", "first_name", "last_name", "grade_class")
    val missing = required.filter { it !in headers }
    require(missing.isEmpty()) { "Missing required CSV columns: ${missing.joinToString(", ")}" }

    fun field(row: List<String>, name: String): String {
        val index = headers.indexOf(name)
        return if (index >= 0) row.getOrNull(index).orEmpty().trim() else ""
    }

    return rows.drop(1).mapIndexedNotNull { index, row ->
        if (row.all { it.isBlank() }) return@mapIndexedNotNull null
        val studentNumber = field(row, "student_number").uppercase()
        val firstName = field(row, "first_name")
        val lastName = field(row, "last_name")
        val gradeClass = field(row, "grade_class")
        require(studentNumber.isNotBlank() && firstName.isNotBlank() && lastName.isNotBlank() && gradeClass.isNotBlank()) {
            "Row ${index + 2}: student number, first name, last name and grade/class are required."
        }

        val dayScholarText = field(row, "is_day_scholar").lowercase()
        val isDayScholar = when (dayScholarText) {
            "", "false", "no", "0", "boarder" -> false
            "true", "yes", "1", "day" -> true
            else -> error("Row ${index + 2}: is_day_scholar must be true/false, yes/no, day/boarder or 1/0.")
        }
        StudentRegistrationPayload(
            requestId = UUID.randomUUID().toString(),
            studentId = UUID.randomUUID().toString(),
            studentNumber = studentNumber,
            firstName = firstName,
            lastName = lastName,
            gradeClass = gradeClass,
            isDayScholar = isDayScholar,
            dayScholarType = field(row, "day_scholar_type").ifBlank { "DAY_SCHOLAR_BUS" },
            transportRoute = field(row, "transport_route"),
            gender = field(row, "gender").ifBlank { "Unspecified" },
            avatarColorSeed = 42L,
            guardianName = field(row, "guardian_name"),
            guardianPhone = field(row, "guardian_phone"),
            emergencyContact = field(row, "emergency_contact"),
            homeroomTeacher = field(row, "homeroom_teacher"),
            academicYear = field(row, "academic_year"),
            notes = field(row, "notes"),
            qrToken = UUID.randomUUID().toString().replace("-", "").take(8).uppercase()
        )
    }.also {
        require(it.isNotEmpty()) { "No student rows were found in the CSV." }
        require(it.size <= 1500) { "A single batch cannot exceed 1,500 students." }
        require(it.map { record -> record.studentNumber }.distinct().size == it.size) {
            "The CSV contains duplicate student numbers."
        }
    }
}

private fun parseCsvRows(input: String): List<List<String>> {
    val rows = mutableListOf<List<String>>()
    var row = mutableListOf<String>()
    val field = StringBuilder()
    var quoted = false
    var index = 0

    while (index < input.length) {
        val char = input[index]
        when {
            char == '"' && quoted && index + 1 < input.length && input[index + 1] == '"' -> {
                field.append('"')
                index++
            }
            char == '"' -> quoted = !quoted
            char == ',' && !quoted -> {
                row.add(field.toString())
                field.setLength(0)
            }
            (char == '\n' || char == '\r') && !quoted -> {
                if (char == '\r' && index + 1 < input.length && input[index + 1] == '\n') index++
                row.add(field.toString())
                field.setLength(0)
                rows.add(row)
                row = mutableListOf()
            }
            else -> field.append(char)
        }
        index++
    }

    require(!quoted) { "CSV contains an unclosed quoted field." }
    if (field.isNotEmpty() || row.isNotEmpty()) {
        row.add(field.toString())
        rows.add(row)
    }
    return rows
}
