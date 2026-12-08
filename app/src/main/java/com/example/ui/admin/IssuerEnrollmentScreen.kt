package com.example.ui.admin

import android.os.Build
import com.example.BuildConfig
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.crypto.IssuerEnrollmentCoordinator
import com.example.model.UserRole
import kotlinx.coroutines.launch

@Composable
fun IssuerEnrollmentScreen(
    userRole: UserRole,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val coordinator = remember(context) { IssuerEnrollmentCoordinator(context) }
    var requestId by rememberSaveable { mutableStateOf("") }
    var reason by rememberSaveable { mutableStateOf("") }
    var statusMessage by rememberSaveable { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    val isLeadership = userRole == UserRole.ADMINISTRATOR ||
        userRole == UserRole.HEAD_TEACHER_MANAGEMENT

    fun runAction(action: suspend () -> String) {
        if (busy) return
        scope.launch {
            busy = true
            statusMessage = null
            try {
                statusMessage = action()
            } catch (error: Exception) {
                statusMessage = error.message ?: "Issuer enrollment action failed."
            } finally {
                busy = false
            }
        }
    }

    if (!isLeadership) {
        Surface(modifier = modifier.fillMaxSize()) {
            Text(
                "Issuer enrollment is restricted to the Admin and Head Teacher.",
                modifier = Modifier.padding(24.dp)
            )
        }
        return
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text(
            "Issuer device enrollment",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold
        )
        Text(
            "A trusted issuer device signs student QR cards. Its private key stays inside Android Keystore. " +
                "The device must be approved before it can issue cards.",
            style = MaterialTheme.typography.bodyMedium
        )

        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("1. Request this device", fontWeight = FontWeight.SemiBold)
                Text(
                    "Generate or reuse this device's Keystore key and submit its public-key fingerprint for approval. " +
                        "The approval is bound to this exact key."
                )
                Button(
                    onClick = {
                        runAction {
                            val id = coordinator.requestEnrollment(
                                schoolId = BuildConfig.SCHOLINK_SCHOOL_ID,
                                deviceLabel = Build.MODEL.take(120)
                            )
                            requestId = id
                            "Request submitted. Share this request ID with the other leadership approver: $id"
                        }
                    },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Request issuer approval")
                }
            }
        }

        Card {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("2. Approve or reject a request", fontWeight = FontWeight.SemiBold)
                Text(
                    "Enter the request ID supplied by the requesting device. An Admin request must be decided by a Head Teacher; " +
                        "a Head Teacher request must be decided by an Admin."
                )
                OutlinedTextField(
                    value = requestId,
                    onValueChange = { requestId = it.trim() },
                    label = { Text("Issuer request ID") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = reason,
                    onValueChange = { reason = it },
                    label = { Text("Decision reason (required for rejection / emergency)") },
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            runAction {
                                coordinator.decideEnrollmentRequest(requestId, "APPROVE", reason.takeIf { it.isNotBlank() })
                                "Request approved. The requesting device must complete proof-of-possession."
                            }
                        },
                        enabled = !busy && requestId.isNotBlank(),
                        modifier = Modifier.weight(1f)
                    ) { Text("Approve") }
                    TextButton(
                        onClick = {
                            runAction {
                                require(reason.trim().length >= 10) {
                                    "A rejection reason of at least 10 characters is required."
                                }
                                coordinator.decideEnrollmentRequest(requestId, "REJECT", reason)
                                "Request rejected and audited."
                            }
                        },
                        enabled = !busy && requestId.isNotBlank(),
                        modifier = Modifier.weight(1f)
                    ) { Text("Reject") }
                }
                if (userRole == UserRole.ADMINISTRATOR) {
                    TextButton(
                        onClick = {
                            runAction {
                                coordinator.emergencyApproveEnrollmentRequest(requestId, reason)
                                "Emergency single-Admin approval recorded. This is a lower-assurance exception."
                            }
                        },
                        enabled = !busy && requestId.isNotBlank() && reason.trim().length >= 20,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Emergency approve (Admin exception)")
                    }
                }
            }
        }

        Card {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("3. Complete device proof", fontWeight = FontWeight.SemiBold)
                Text(
                    "Use this action on the same physical device that submitted the request. " +
                        "The server issues a 120-second one-time challenge; the Keystore key signs it. " +
                        "Only a successful server response activates card signing."
                )
                Button(
                    onClick = {
                        runAction {
                            val enrolled = coordinator.completeApprovedEnrollment(
                                requestId = requestId,
                                deviceLabel = Build.MODEL.take(120)
                            )
                            "Issuer enrolled. Key ID: " + enrolled.keyId + ". Card signing is enabled on this device."
                        }
                    },
                    enabled = !busy && requestId.isNotBlank(),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Prove key possession and enable card issuance")
                }
            }
        }

        if (busy) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                CircularProgressIndicator()
                Text("Processing issuer enrollment…")
            }
        }
        statusMessage?.let { message ->
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
            ) {
                Text(message, modifier = Modifier.padding(14.dp), style = MaterialTheme.typography.bodyMedium)
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}
