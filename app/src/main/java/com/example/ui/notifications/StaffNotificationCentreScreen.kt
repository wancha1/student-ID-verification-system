package com.example.ui.notifications

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.model.StaffNotification
import com.example.model.StaffNotificationSeverity
import com.example.model.UserRole
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StaffNotificationCentreScreen(
    notifications: List<StaffNotification>,
    role: UserRole,
    onBack: () -> Unit,
    onMarkRead: (String) -> Unit,
    onMarkAllRead: () -> Unit
) {
    var unreadOnly by remember { mutableStateOf(false) }
    val visible = remember(notifications, unreadOnly) {
        if (unreadOnly) notifications.filterNot { it.isRead } else notifications
    }
    val dateFormat = remember { SimpleDateFormat("dd MMM yyyy, HH:mm", Locale.getDefault()) }

    BackHandler(onBack = onBack)

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("Notifications", fontWeight = FontWeight.Bold)
                        Text(
                            "${role.title} • ${notifications.count { !it.isRead }} unread",
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    TextButton(onClick = onMarkAllRead, enabled = notifications.any { !it.isRead }) {
                        Icon(Icons.Default.DoneAll, contentDescription = null)
                        Text(" Mark all read")
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(padding)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.Start
            ) {
                FilterChip(
                    selected = !unreadOnly,
                    onClick = { unreadOnly = false },
                    label = { Text("All") }
                )
                FilterChip(
                    selected = unreadOnly,
                    onClick = { unreadOnly = true },
                    label = { Text("Unread") },
                    modifier = Modifier.padding(start = 8.dp)
                )
            }

            if (visible.isEmpty()) {
                Column(modifier = Modifier.fillMaxWidth().padding(28.dp)) {
                    Icon(Icons.Default.Notifications, contentDescription = null)
                    Text(
                        if (unreadOnly) "You're all caught up." else "No staff notifications yet.",
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                    Text(
                        "Important scanner and synchronization events will appear here.",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(visible, key = { it.id }) { notification ->
                        Card(
                            modifier = Modifier.fillMaxWidth().clickable {
                                if (!notification.isRead) onMarkRead(notification.id)
                            },
                            colors = CardDefaults.cardColors(
                                containerColor = if (notification.isRead)
                                    MaterialTheme.colorScheme.surface
                                else MaterialTheme.colorScheme.secondaryContainer
                            )
                        ) {
                            Column(modifier = Modifier.padding(16.dp)) {
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text(notification.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                                    Text(
                                        notification.severity.name,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = when (notification.severity) {
                                            StaffNotificationSeverity.CRITICAL -> MaterialTheme.colorScheme.error
                                            StaffNotificationSeverity.WARNING -> MaterialTheme.colorScheme.tertiary
                                            StaffNotificationSeverity.INFO -> MaterialTheme.colorScheme.primary
                                        }
                                    )
                                }
                                Text(notification.message, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 8.dp))
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text(
                                        "${notification.category} • ${dateFormat.format(Date(notification.createdAt))}",
                                        style = MaterialTheme.typography.labelSmall
                                    )
                                    Text(
                                        if (notification.isRead) "Read" else "Unread",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
