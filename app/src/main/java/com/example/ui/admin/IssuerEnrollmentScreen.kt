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
    var statusMessage by rememberSaveable { mutableStateOf<String?>(null) }
    var enrolledKeyId by rememberSaveable { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    val isLeadership = userRole == UserRole.ADMINISTRATOR ||
        userRole == UserRole.HEAD_TEACHER_MANAGEMENT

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
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text(
            "Issuer device enrollment",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold
        )
        Text(
            "Enroll this device directly. Admin and Head Teacher do not need cross-role approval in V1. " +
                "The private signing key stays inside Android Keystore. A server challenge must still be signed " +
                "by this device before its public key becomes trusted.",
            style = MaterialTheme.typography.bodyMedium
        )

        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
        ) {
            Column(
                Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("Enroll this device", fontWeight = FontWeight.SemiBold)
                Text(
                    "Scholink will create or reuse this device's Keystore key, register its public key, " +
                        "prove possession, and activate the issuer only after the server verifies the signature."
                )
                Button(
                    onClick = {
                        if (busy) return@Button
                        scope.launch {
                            busy = true
                            statusMessage = null
                            enrolledKeyId = null
                            try {
                                val requestId = coordinator.requestEnrollment(
                                    schoolId = BuildConfig.SCHOLINK_SCHOOL_ID,
                                    deviceLabel = Build.MODEL.take(120)
                                )
                                val result = coordinator.completeApprovedEnrollment(
                                    requestId = requestId,
                                    deviceLabel = Build.MODEL.take(120)
                                )
                                enrolledKeyId = result.keyId
                                statusMessage = "This device is now an active trusted issuer. Student card signing is enabled."
                            } catch (error: Exception) {
                                statusMessage = error.message ?: "Issuer enrollment failed."
                            } finally {
                                busy = false
                            }
                        }
                    },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(if (busy) "Enrolling device…" else "Enroll this device")
                }
            }
        }

        if (busy) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                CircularProgressIndicator()
                Text("Generating key and completing server proof…")
            }
        }

        statusMessage?.let { message ->
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = if (enrolledKeyId != null)
                        MaterialTheme.colorScheme.secondaryContainer
                    else MaterialTheme.colorScheme.errorContainer
                )
            ) {
                Column(
                    Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(message, style = MaterialTheme.typography.bodyMedium)
                    enrolledKeyId?.let { keyId ->
                        Text(
                            "Trusted key ID: $keyId",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}
