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
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
                statusMessage = error.message ?: "Issuer enrollment failed."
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
            "An active Admin or Head Teacher can enroll this device directly. The private signing key stays in Android Keystore. " +
                "The server must verify a one-time cryptographic proof before card signing is enabled.",
            style = MaterialTheme.typography.bodyMedium
        )

        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Enroll this device", fontWeight = FontWeight.SemiBold)
                Text(
                    "This device creates or reuses its Keystore key, submits the public key to the school server, " +
                        "then signs a short-lived challenge. No second leadership approval is required."
                )
                Button(
                    onClick = {
                        runAction {
                            val id = coordinator.requestEnrollment(
                                schoolId = BuildConfig.SCHOLINK_SCHOOL_ID,
                                deviceLabel = Build.MODEL.take(120)
                            )
                            requestId = id
                            val enrolled = coordinator.completeEnrollmentProof(
                                requestId = id,
                                deviceLabel = Build.MODEL.take(120)
                            )
                            "This device is enrolled. Key ID: ${enrolled.keyId}. Card signing is enabled."
                        }
                    },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Enroll and verify this device")
                }
            }
        }

        if (requestId.isNotBlank()) {
            Card {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Proof retry", fontWeight = FontWeight.SemiBold)
                    Text(
                        "If the network interrupted proof verification, retry on this same device. " +
                            "The server request is bound to this device's Keystore public key."
                    )
                    Text(
                        "Request ID: $requestId",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Button(
                        onClick = {
                            runAction {
                                val enrolled = coordinator.completeEnrollmentProof(
                                    requestId = requestId,
                                    deviceLabel = Build.MODEL.take(120)
                                )
                                "This device is enrolled. Key ID: ${enrolled.keyId}. Card signing is enabled."
                            }
                        },
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Retry proof on this device")
                    }
                }
            }
        }

        if (busy) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                CircularProgressIndicator()
                Text("Verifying issuer device…")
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
