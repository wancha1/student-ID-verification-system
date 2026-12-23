package com.example.ui.admin

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.CloudSync
import androidx.compose.material.icons.filled.PersonAdd
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SyncProblem
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import android.provider.OpenableColumns
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.importing.StudentCsvImportPreview
import com.example.data.importing.StudentCsvImportValidator
import com.example.data.importing.StudentXlsxImportReader
import com.example.data.local.MealEligibilityEntity
import com.example.data.local.SchoolClassEntity
import com.example.data.local.SchoolStreamEntity
import com.example.model.AuthUser
import com.example.model.FeeStatus
import com.example.model.ScanLog
import com.example.model.StaffPermission
import com.example.model.Student
import com.example.model.SyncInfo
import com.example.model.SyncStatus
import com.example.model.UserRole
import com.example.ui.FeeFilter
import com.example.util.ExportFormat
import com.example.util.ExportManager
import java.util.UUID
import com.example.ui.components.StudentAvatar
import com.example.ui.components.MultiFormatExportDialog
import com.example.ui.theme.ApprovedGreen
import com.example.ui.theme.ApprovedGreenLight
import com.example.ui.theme.ApprovedGreenText
import com.example.ui.theme.GoldBright
import com.example.ui.theme.LocalRoleTheme
import com.example.ui.theme.MonoFontFamily
import com.example.ui.theme.Navy900
import com.example.ui.theme.PendingAmber
import com.example.ui.theme.RejectedRed
import com.example.ui.theme.RejectedRedLight
import com.example.ui.theme.RejectedRedText
import com.example.ui.theme.roleGlassBackground

@Composable
fun AdminDashboardScreen(
    user: AuthUser,
    allStudents: List<Student>,
    filteredStudents: List<Student>,
    scanLogs: List<ScanLog>,
    searchQuery: String,
    feeFilter: FeeFilter,
    onSearchChange: (String) -> Unit,
    onFilterChange: (FeeFilter) -> Unit,
    onSelectStudent: (String) -> Unit,
    onQuickToggleFeeStatus: (studentId: String, currentStatus: FeeStatus) -> Unit,
    onAddStudent: (Student) -> Unit,
    onDecideStudentRegistration: (studentId: String, decision: String, reason: String?) -> Unit = { _, _, _ -> },
    mealEligibility: List<MealEligibilityEntity> = emptyList(),
    schoolClasses: List<SchoolClassEntity> = emptyList(),
    schoolStreams: List<SchoolStreamEntity> = emptyList(),
    onRefreshMealEligibility: () -> Unit = {},
    onSetMealEligibility: (studentIds: List<String>, mealType: String, eligible: Boolean) -> Unit = { _, _, _ -> },
    onBulkAddStudents: (List<Student>) -> Unit = {},
    syncInfo: SyncInfo? = null,
    onTriggerSync: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val totalStudents = allStudents.size
    val clearedCount = allStudents.count { it.feesStatus == FeeStatus.CLEARED }
    val roleTheme = LocalRoleTheme.current

    var showAddStudentDialog by remember { mutableStateOf(false) }
    var classFilterId by remember { mutableStateOf<String?>(null) }
    var classFilterExpanded by remember { mutableStateOf(false) }
    var sortExpanded by remember { mutableStateOf(false) }
    var sortMode by remember { mutableStateOf("NAME") }
    val displayedStudents = filteredStudents
        .filter { classFilterId == null || it.classId == classFilterId }
        .let { roster ->
            when (sortMode) {
                "ADMISSION" -> roster.sortedBy { it.studentNumber.lowercase() }
                "NEWEST" -> roster.sortedByDescending { it.updatedAt }
                else -> roster.sortedWith(compareBy<Student> { it.lastName.lowercase() }.thenBy { it.firstName.lowercase() })
            }
        }
    val classExportStudents = allStudents
        .filter { classFilterId == null || it.classId == classFilterId }
        .sortedWith(compareBy<Student> { it.lastName.lowercase() }.thenBy { it.firstName.lowercase() })
    var importPreview by remember { mutableStateOf<StudentCsvImportPreview?>(null) }
    var importError by remember { mutableStateOf<String?>(null) }
    var pendingClassExport by remember { mutableStateOf("") }
    var showClassExportDialog by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val templateSaver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.openOutputStream(uri)?.bufferedWriter()?.use { writer ->
                    writer.write("student_number,first_name,last_name,gender,class,stream\n")
                    writer.write("LTC-2026-0001,John,Okello,Male,S1,A\n")
                    writer.write("LTC-2026-0002,Mary,Auma,Female,S5,Arts\n")
                } ?: error("Could not create the template file.")
            }.onFailure { importError = it.localizedMessage ?: "Could not create the template file." }
        }
    }
    val classExportSaver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.openOutputStream(uri)?.bufferedWriter()?.use { it.write(pendingClassExport) }
                    ?: error("Could not create the class export file.")
            }.onFailure { importError = it.localizedMessage ?: "Could not export the class roster." }
        }
    }
    val csvPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val result = runCatching {
                val displayName = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0).orEmpty() else "" }.orEmpty()
                val mimeType = context.contentResolver.getType(uri).orEmpty()
                context.contentResolver.openInputStream(uri)?.use { input ->
                    if (mimeType.contains("spreadsheet") || displayName.endsWith(".xlsx", ignoreCase = true)) {
                        StudentXlsxImportReader.toCsv(input)
                    } else {
                        input.bufferedReader().use { it.readText() }
                    }
                } ?: error("The selected file could not be opened.")
            }
            if (result.isFailure) {
                importError = result.exceptionOrNull()?.localizedMessage ?: "Could not read the selected file."
            } else {
                val preview = StudentCsvImportValidator.preview(
                    result.getOrThrow(), schoolClasses, schoolStreams,
                    allStudents.map { it.studentNumber }.toSet()
                )
                importPreview = preview
                importError = preview.fileErrors.firstOrNull()
            }
        }
    }
    var showMealEligibilityDialog by remember { mutableStateOf(false) }
    var studentToReject by remember { mutableStateOf<Student?>(null) }
    var rejectionReason by remember { mutableStateOf("") }

    Box(modifier = modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .roleGlassBackground(roleTheme.primaryColor)
                .padding(horizontal = 16.dp),
            contentPadding = PaddingValues(
                top = 14.dp,
                bottom = if (user.role == UserRole.ADMINISTRATOR) 96.dp else 24.dp
            ),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // 1. Unified Station Header Card (with optional inline sync strip)
            item {
                Card(
                    shape = RoundedCornerShape(18.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Surface(
                            color = Navy900,
                            shape = RoundedCornerShape(
                                topStart = 18.dp,
                                topEnd = 18.dp,
                                bottomStart = if (syncInfo == null) 18.dp else 0.dp,
                                bottomEnd = if (syncInfo == null) 18.dp else 0.dp
                            )
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(16.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Surface(
                                    modifier = Modifier.size(44.dp),
                                    shape = RoundedCornerShape(12.dp),
                                    color = Color.White.copy(alpha = 0.1f)
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Icon(
                                            imageVector = roleTheme.icon,
                                            contentDescription = roleTheme.departmentTagline,
                                            tint = GoldBright,
                                            modifier = Modifier.size(22.dp)
                                        )
                                    }
                                }

                                Spacer(Modifier.width(12.dp))

                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = roleTheme.stationBadge,
                                        color = GoldBright,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Bold,
                                        letterSpacing = 1.sp
                                    )
                                    Text(
                                        text = when (user.role) {
                                            UserRole.ADMINISTRATOR -> "Student Registry"
                                            else -> "Student Roster (Read-Only)"
                                        },
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.Bold,
                                        color = Color.White,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = "Officer: ${user.name}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = Color.White.copy(alpha = 0.78f),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }

                        syncInfo?.let { info ->
                            val syncColor = when (info.status) {
                                SyncStatus.SYNCED -> ApprovedGreen
                                SyncStatus.SYNC_FAILED -> RejectedRed
                                SyncStatus.OFFLINE, SyncStatus.NEEDS_SYNC -> PendingAmber
                                SyncStatus.SYNCING -> MaterialTheme.colorScheme.primary
                            }
                            val syncIcon = when (info.status) {
                                SyncStatus.SYNCED -> Icons.Default.CloudDone
                                SyncStatus.OFFLINE -> Icons.Default.CloudOff
                                SyncStatus.SYNC_FAILED -> Icons.Default.SyncProblem
                                SyncStatus.SYNCING, SyncStatus.NEEDS_SYNC -> Icons.Default.CloudSync
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = syncIcon,
                                    contentDescription = null,
                                    tint = syncColor,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(Modifier.width(8.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = when (info.status) {
                                            SyncStatus.SYNCED -> "Cloud sync up to date"
                                            SyncStatus.SYNCING -> "Synchronizing…"
                                            SyncStatus.NEEDS_SYNC -> "${info.pendingLogsCount} change(s) pending"
                                            SyncStatus.OFFLINE -> "Device offline"
                                            SyncStatus.SYNC_FAILED -> "Sync warning"
                                        },
                                        style = MaterialTheme.typography.labelMedium,
                                        color = syncColor,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    info.errorMessage?.takeIf { it.isNotBlank() }?.let { err ->
                                        Text(
                                            text = err,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                                if (info.status != SyncStatus.SYNCING) {
                                    TextButton(
                                        onClick = onTriggerSync,
                                        enabled = info.isOnline,
                                        modifier = Modifier.heightIn(min = 48.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Refresh,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Spacer(Modifier.width(4.dp))
                                        Text("Sync")
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 2. Concise 2-Metric Row
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    KpiCard(
                        title = "REGISTERED",
                        count = totalStudents.toString(),
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.weight(1f)
                    )
                    if (user.role == UserRole.ADMINISTRATOR) {
                        KpiCard(
                            title = "GATE SCANS",
                            count = scanLogs.size.toString(),
                            color = ApprovedGreen,
                            modifier = Modifier.weight(1f)
                        )
                    } else {
                        KpiCard(
                            title = "FEES CLEARED",
                            count = clearedCount.toString(),
                            color = ApprovedGreen,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }

            // 3. Gate & Fee Pulse (Administrator)
            if (user.role == UserRole.ADMINISTRATOR) {
                item {
                    GateAnalyticsCard(
                        students = allStudents,
                        scanLogs = scanLogs
                    )
                }
            }

            // Admin review queue: only server-confirmed decisions change registration state.
            if (user.role == UserRole.ADMINISTRATOR) {
                item {
                    val pendingRegistrations = allStudents.filter { it.registrationStatus == "PENDING" }
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("Pending registrations", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                                    Text(
                                        "${pendingRegistrations.size} awaiting Admin decision",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Surface(color = PendingAmber.copy(alpha = 0.16f), shape = RoundedCornerShape(10.dp)) {
                                    Text(
                                        pendingRegistrations.size.toString(),
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                        color = PendingAmber,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            }
                            if (pendingRegistrations.isEmpty()) {
                                Text("No registrations are waiting for approval.", style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            } else {
                                pendingRegistrations.forEach { student ->
                                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(Modifier.weight(1f)) {
                                            Text(student.fullName, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            Text("${student.studentNumber} • ${student.gradeClass}", style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                        TextButton(
                                            onClick = { onDecideStudentRegistration(student.id, "APPROVE", null) },
                                            modifier = Modifier.testTag("approve_registration_${student.id}")
                                        ) { Text("Approve", color = ApprovedGreen) }
                                        TextButton(
                                            onClick = { studentToReject = student; rejectionReason = "" },
                                            modifier = Modifier.testTag("reject_registration_${student.id}")
                                        ) { Text("Reject", color = RejectedRed) }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 4. Search + One-Tap Fee Filter Chips
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = onSearchChange,
                        placeholder = { Text("Search name, student no., or class") },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Default.Search,
                                contentDescription = "Search",
                                tint = MaterialTheme.colorScheme.primary
                            )
                        },
                        trailingIcon = {
                            if (searchQuery.isNotEmpty()) {
                                IconButton(onClick = { onSearchChange("") }) {
                                    Icon(
                                        imageVector = Icons.Default.Clear,
                                        contentDescription = "Clear search"
                                    )
                                }
                            }
                        },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedContainerColor = MaterialTheme.colorScheme.surface,
                            unfocusedContainerColor = MaterialTheme.colorScheme.surface
                        ),
                        modifier = Modifier
                            .testTag("input_admin_search_students")
                            .fillMaxWidth()
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        FeeFilterChip(
                            label = "All ($totalStudents)",
                            selected = feeFilter == FeeFilter.ALL,
                            onClick = { onFilterChange(FeeFilter.ALL) },
                            testTag = "filter_students_all"
                        )
                        FeeFilterChip(
                            label = "Cleared ($clearedCount)",
                            selected = feeFilter == FeeFilter.CLEARED,
                            onClick = { onFilterChange(FeeFilter.CLEARED) },
                            selectedContainer = ApprovedGreenLight,
                            selectedLabel = ApprovedGreenText,
                            testTag = "filter_students_cleared"
                        )
                        FeeFilterChip(
                            label = "Owing (${(totalStudents - clearedCount).coerceAtLeast(0)})",
                            selected = feeFilter == FeeFilter.OUTSTANDING,
                            onClick = { onFilterChange(FeeFilter.OUTSTANDING) },
                            selectedContainer = RejectedRedLight,
                            selectedLabel = RejectedRedText,
                            testTag = "filter_students_outstanding"
                        )
                    }
                }
            }

            // 5. Roster Section Header
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Student Directory (${displayedStudents.size})",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Column(horizontalAlignment = Alignment.End) {
                        Text(
                            text = if (user.role == UserRole.ADMINISTRATOR) "Tap row to manage" else "Tap row to view",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Box {
                                OutlinedButton(onClick = { classFilterExpanded = true }) {
                                    Text(classFilterId?.let { id -> schoolClasses.firstOrNull { it.id == id }?.name } ?: "All classes")
                                }
                                DropdownMenu(expanded = classFilterExpanded, onDismissRequest = { classFilterExpanded = false }) {
                                    DropdownMenuItem(text = { Text("All classes") }, onClick = { classFilterId = null; classFilterExpanded = false })
                                    schoolClasses.forEach { item ->
                                        DropdownMenuItem(text = { Text(item.name) }, onClick = { classFilterId = item.id; classFilterExpanded = false })
                                    }
                                }
                            }
                            Box {
                                OutlinedButton(onClick = { sortExpanded = true }) {
                                    Text(when (sortMode) { "ADMISSION" -> "Admission no."; "NEWEST" -> "Newest"; else -> "Name" })
                                }
                                DropdownMenu(expanded = sortExpanded, onDismissRequest = { sortExpanded = false }) {
                                    DropdownMenuItem(text = { Text("Name") }, onClick = { sortMode = "NAME"; sortExpanded = false })
                                    DropdownMenuItem(text = { Text("Admission number") }, onClick = { sortMode = "ADMISSION"; sortExpanded = false })
                                    DropdownMenuItem(text = { Text("Newest first") }, onClick = { sortMode = "NEWEST"; sortExpanded = false })
                                }
                            }
                        }
                    }
                }
            }

            if (user.role == UserRole.ADMINISTRATOR) {
                item {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Meal eligibility", fontWeight = FontWeight.Bold)
                                Text(
                                    "Admin controls Lunch and Dinner access independently of fees.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            TextButton(onClick = { showMealEligibilityDialog = true }) {
                                Text("Manage")
                            }
                        }
                    }
                }
            }

            // 6. Student Directory Rows
            if (displayedStudents.isEmpty()) {
                item {
                    Card(
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(28.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Icon(
                                imageVector = if (allStudents.isEmpty()) Icons.Default.PersonAdd else Icons.Default.Search,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.outline,
                                modifier = Modifier.size(36.dp)
                            )
                            Spacer(Modifier.height(10.dp))
                            Text(
                                text = if (allStudents.isEmpty()) "No student records yet" else "No matching students",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                textAlign = TextAlign.Center
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = if (allStudents.isEmpty()) {
                                    if (user.role == UserRole.ADMINISTRATOR) {
                                        "Tap Register Student below to add your first student."
                                    } else {
                                        "Sync with server to load student records."
                                    }
                                } else {
                                    "Try clearing your search or switching fee filters."
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                }
            } else {
                items(displayedStudents, key = { it.id }) { student ->
                    val isCleared = student.feesStatus == FeeStatus.CLEARED
                    Card(
                        onClick = { onSelectStudent(student.id) },
                        shape = RoundedCornerShape(14.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        border = BorderStroke(
                            1.dp,
                            if (isCleared) MaterialTheme.colorScheme.outlineVariant else RejectedRed.copy(alpha = 0.35f)
                        ),
                        modifier = Modifier
                            .testTag("student_row_${student.id}")
                            .fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            StudentAvatar(student = student, size = 46.dp)

                            Spacer(Modifier.width(12.dp))

                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = student.fullName,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = "${student.gradeClass} • ${student.studentNumber}",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = MonoFontFamily,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }

                            Spacer(Modifier.width(8.dp))

                            if (user.hasPermission(StaffPermission.MANAGE_FEES)) {
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = if (isCleared) ApprovedGreenLight else RejectedRedLight,
                                    border = BorderStroke(
                                        1.dp,
                                        if (isCleared) ApprovedGreen else RejectedRed
                                    ),
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                        .clickable {
                                            onQuickToggleFeeStatus(student.id, student.feesStatus)
                                        }
                                        .testTag("toggle_fee_${student.id}")
                                ) {
                                    Box(
                                        modifier = Modifier.padding(horizontal = 12.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            text = if (isCleared) "CLEARED" else "OWING",
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.Bold,
                                            color = if (isCleared) ApprovedGreenText else RejectedRedText
                                        )
                                    }
                                }
                            } else {
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = if (isCleared) ApprovedGreenLight else RejectedRedLight
                                ) {
                                    Text(
                                        text = if (isCleared) "CLEARED" else "OWING",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = if (isCleared) ApprovedGreenText else RejectedRedText,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                    )
                                }
                                Spacer(Modifier.width(4.dp))
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                                    contentDescription = "Open student profile",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
        }

        // Thumb-friendly primary creation action (Administrator only)
        if (user.role == UserRole.ADMINISTRATOR) {
            Column(
                modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                horizontalAlignment = Alignment.End
            ) {
                androidx.compose.material3.OutlinedButton(
                    onClick = { templateSaver.launch("scholink_student_import_template.csv") },
                    modifier = Modifier.testTag("button_download_student_csv_template")
                ) { Text("Download CSV Template") }
                androidx.compose.material3.OutlinedButton(
                    onClick = { csvPicker.launch(arrayOf("text/csv", "text/comma-separated-values", "text/plain", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "application/octet-stream")) },
                    modifier = Modifier.testTag("button_bulk_import_students")
                ) { Text("Bulk Import CSV / Excel") }
                androidx.compose.material3.OutlinedButton(
                    onClick = { showClassExportDialog = true },
                    enabled = classExportStudents.isNotEmpty(),
                    modifier = Modifier.testTag("button_export_class_roster")
                ) {
                    Text(
                        classFilterId?.let { id -> schoolClasses.firstOrNull { it.id == id }?.name }
                            ?.let { "Export $it Roster" } ?: "Export All Classes"
                    )
                }
                ExtendedFloatingActionButton(
                    onClick = { showAddStudentDialog = true },
                    icon = { Icon(Icons.Default.PersonAdd, contentDescription = null) },
                    text = { Text("Register Student", fontWeight = FontWeight.Bold) },
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.testTag("fab_register_student")
                )
            }
        }
    }

    if (showClassExportDialog) {
        val selectedClassName = classFilterId?.let { id -> schoolClasses.firstOrNull { it.id == id }?.name }
        val safeClassName = selectedClassName?.replace(Regex("[^A-Za-z0-9_-]"), "_") ?: "all_classes"
        MultiFormatExportDialog(
            title = "Export student roster",
            datasetTitle = selectedClassName?.let { "$it Student Roster" } ?: "All Classes Student Roster",
            subtitle = "Exports the complete selected roster, ignoring screen search and fee filters",
            recordCount = classExportStudents.size,
            onDismiss = { showClassExportDialog = false },
            onExport = { format ->
                pendingClassExport = ExportManager.generateStudentsExport(classExportStudents, format)
                showClassExportDialog = false
                classExportSaver.launch("scholink_${safeClassName}_students.${format.extension}")
            }
        )
    }

    if (importPreview != null) {
        val preview = importPreview!!
        AlertDialog(
            onDismissRequest = { importPreview = null },
            title = { Text("Review student import") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("${preview.rows.size} rows found • ${preview.validRows.size} valid • ${preview.invalidRows.size} need correction")
                    Text("Required columns: student_number, first_name, last_name, gender, class, stream", style = MaterialTheme.typography.bodySmall)
                    preview.fileErrors.forEach { Text(it, color = MaterialTheme.colorScheme.error) }
                    preview.invalidRows.take(8).forEach { row ->
                        Text("Row ${row.lineNumber}: ${row.errors.joinToString(" ")}", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                    if (preview.invalidRows.size > 8) Text("And ${preview.invalidRows.size - 8} more rows need correction.", style = MaterialTheme.typography.bodySmall)
                    if (preview.canImport) Text("All rows passed validation. Import will save them together; ID cards are not issued automatically.")
                }
            },
            confirmButton = {
                Button(
                    enabled = preview.canImport,
                    onClick = {
                        val students = preview.validRows.map { row ->
                            Student(
                                id = UUID.randomUUID().toString(),
                                studentNumber = row.studentNumber,
                                firstName = row.firstName,
                                lastName = row.lastName,
                                gradeClass = row.className + "-" + row.streamName,
                                classId = row.classId,
                                streamId = row.streamId,
                                gender = row.gender
                            )
                        }
                        onBulkAddStudents(students)
                        importPreview = null
                    }
                ) { Text("Import ${preview.validRows.size} students") }
            },
            dismissButton = { TextButton(onClick = { importPreview = null }) { Text("Cancel") } }
        )
    }
    if (importError != null) {
        AlertDialog(
            onDismissRequest = { importError = null },
            title = { Text("Import file problem") },
            text = { Text(importError!!) },
            confirmButton = { TextButton(onClick = { importError = null }) { Text("Close") } }
        )
    }
    if (user.role == UserRole.ADMINISTRATOR && showMealEligibilityDialog) {
        MealEligibilityDialog(
            students = allStudents,
            entitlements = mealEligibility,
            onRefresh = onRefreshMealEligibility,
            onDismiss = { showMealEligibilityDialog = false },
            onApply = { studentIds, mealType, eligible ->
                onSetMealEligibility(studentIds, mealType, eligible)
            }
        )
    }

    if (user.role == UserRole.ADMINISTRATOR && studentToReject != null) {
        AlertDialog(
            onDismissRequest = { studentToReject = null; rejectionReason = "" },
            title = { Text("Reject registration") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Reject ${studentToReject?.fullName ?: "this student"}? The reason is recorded in the registration audit.")
                    OutlinedTextField(
                        value = rejectionReason,
                        onValueChange = { rejectionReason = it },
                        label = { Text("Reason for rejection") },
                        supportingText = { Text("Enter at least 10 characters.") },
                        minLines = 2,
                        modifier = Modifier.fillMaxWidth().testTag("input_registration_rejection_reason")
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val target = studentToReject
                        if (target != null && rejectionReason.trim().length >= 10) {
                            onDecideStudentRegistration(target.id, "REJECT", rejectionReason.trim())
                            studentToReject = null
                            rejectionReason = ""
                        }
                    },
                    enabled = rejectionReason.trim().length >= 10
                ) { Text("Confirm rejection") }
            },
            dismissButton = {
                TextButton(onClick = { studentToReject = null; rejectionReason = "" }) { Text("Cancel") }
            }
        )
    }

    if (user.role == UserRole.ADMINISTRATOR && showAddStudentDialog) {
        StudentFormDialog(
            initialStudent = null,
            onDismiss = { showAddStudentDialog = false },
            onSave = { newStudent ->
                onAddStudent(newStudent)
                showAddStudentDialog = false
            },
            classes = schoolClasses,
            streams = schoolStreams
        )
    }
}

@Composable
private fun MealEligibilityDialog(
    students: List<Student>,
    entitlements: List<MealEligibilityEntity>,
    onRefresh: () -> Unit,
    onDismiss: () -> Unit,
    onApply: (List<String>, String, Boolean) -> Unit
) {
    var selectedIds by remember { mutableStateOf(emptySet<String>()) }
    var selectedMealType by remember { mutableStateOf("LUNCH") }
    var searchQuery by remember { mutableStateOf("") }
    val visibleStudents = remember(students, searchQuery) {
        val query = searchQuery.trim()
        if (query.isEmpty()) students else students.filter { student ->
            student.fullName.contains(query, ignoreCase = true) ||
                student.studentNumber.contains(query, ignoreCase = true)
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Manage meal eligibility") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Select specific students, then grant or revoke one meal type. Nothing is assigned automatically.",
                    style = MaterialTheme.typography.bodySmall
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    FilterChip(selected = selectedMealType == "LUNCH", onClick = { selectedMealType = "LUNCH" }, label = { Text("Lunch") })
                    Spacer(Modifier.width(8.dp))
                    FilterChip(selected = selectedMealType == "DINNER", onClick = { selectedMealType = "DINNER" }, label = { Text("Dinner") })
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = onRefresh) { Text("Refresh") }
                }
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text("Find student") },
                    placeholder = { Text("Name or admission number") },
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) }
                )
                Text(
                    "${selectedIds.size} selected • ${visibleStudents.size} shown",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold
                )
                LazyColumn(modifier = Modifier.heightIn(max = 340.dp)) {
                    items(visibleStudents, key = { it.id }) { student ->
                        val current = entitlements.firstOrNull {
                            it.studentId == student.id && it.mealType == selectedMealType
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth().clickable {
                                selectedIds = if (student.id in selectedIds) selectedIds - student.id else selectedIds + student.id
                            }.padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(
                                checked = student.id in selectedIds,
                                onCheckedChange = { checked ->
                                    selectedIds = if (checked) selectedIds + student.id else selectedIds - student.id
                                }
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(student.fullName, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                                Text(
                                    "${student.studentNumber} • ${if (current?.isEligible == true) "Enabled" else "Not enabled"}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Row {
                TextButton(
                    enabled = selectedIds.isNotEmpty(),
                    onClick = {
                        onApply(selectedIds.toList(), selectedMealType, false)
                        onDismiss()
                    }
                ) { Text("Revoke") }
                Button(
                    enabled = selectedIds.isNotEmpty(),
                    onClick = {
                        onApply(selectedIds.toList(), selectedMealType, true)
                        onDismiss()
                    }
                ) { Text("Grant") }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable
private fun FeeFilterChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    testTag: String,
    selectedContainer: Color = MaterialTheme.colorScheme.primaryContainer,
    selectedLabel: Color = MaterialTheme.colorScheme.onPrimaryContainer
) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        },
        shape = RoundedCornerShape(10.dp),
        colors = FilterChipDefaults.filterChipColors(
            selectedContainerColor = selectedContainer,
            selectedLabelColor = selectedLabel
        ),
        modifier = Modifier
            .heightIn(min = 48.dp)
            .testTag(testTag)
    )
}

@Composable
private fun KpiCard(
    title: String,
    count: String,
    color: Color,
    modifier: Modifier = Modifier
) {
    Card(
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                letterSpacing = 0.6.sp
            )
            Text(
                text = count,
                style = MaterialTheme.typography.headlineMedium,
                fontFamily = MonoFontFamily,
                fontWeight = FontWeight.Bold,
                color = color
            )
        }
    }
}
