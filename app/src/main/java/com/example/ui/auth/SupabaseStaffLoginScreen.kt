package com.example.ui.auth

import android.content.Intent
import android.net.Uri

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.School
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.auth.SupabaseClientFactory
import com.example.data.auth.SupabaseStaffAuthenticator
import com.example.model.UserRole
import kotlinx.coroutines.launch

/**
 * Production staff login. Role and active status are read from the authenticated
 * user's protected staff_memberships row; the UI never chooses a role.
 */
@Composable
fun SupabaseStaffLoginScreen(
    onAuthenticated: (UserRole, String?, Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // A missing build-time configuration must not crash the entire application.
    // Keep the login surface available and show an actionable configuration error.
    val authenticatorResult = remember(context) {
        runCatching {
            SupabaseStaffAuthenticator(SupabaseClientFactory.getInstance(context.applicationContext))
        }
    }
    val authenticator = authenticatorResult.getOrNull()
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var passwordVisible by remember { mutableStateOf(false) }
    var isLoading by remember { mutableStateOf(false) }
    var showRecoveryDialog by remember { mutableStateOf(false) }
    var errorMessage by remember {
        mutableStateOf(
            if (authenticator == null) {
                "This build is not configured for Supabase. Contact the app administrator."
            } else null
        )
    }

    // Keep the authentication experience brand-locked across system light/dark modes.
    val midnight = Color(0xFF061321)
    val deepBlue = Color(0xFF0D2942)
    val glassBlue = Color(0xFF173A59)
    val fieldBlue = Color(0xFF0A2238)
    val champagne = Color(0xFFE8C77A)
    val primaryText = Color(0xFFF7FAFF)
    val secondaryText = Color(0xFFC2D0DE)
    val mutedText = Color(0xFFA9BDCF)

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    colors = listOf(Color(0xFF061321), Color(0xFF102F4B), Color(0xFF071827))
                )
            )
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .imePadding()
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Spacer(Modifier.height(14.dp))
            Box(
                modifier = Modifier
                    .size(76.dp)
                    .clip(RoundedCornerShape(24.dp))
                    .background(
                        Brush.linearGradient(
                            listOf(Color(0xFFF5DFA5), champagne, Color(0xFFB88B3B))
                        )
                    )
                    .border(1.dp, Color.White.copy(alpha = 0.55f), RoundedCornerShape(24.dp)),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.School,
                        contentDescription = null,
                        tint = midnight,
                        modifier = Modifier.size(28.dp)
                    )
                    Text(
                        "LTC",
                        color = midnight,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Black,
                        letterSpacing = 2.sp
                    )
                }
            }
            Spacer(Modifier.height(22.dp))
            Text(
                text = "LIRA TOWN COLLEGE",
                color = Color.White,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 3.sp,
                textAlign = TextAlign.Center
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = "Every student.\nAccounted for.",
                color = Color.White,
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center,
                lineHeight = 34.sp
            )
            Spacer(Modifier.height(12.dp))
            Text(
                text = "A secure identity and access workspace for the people who keep LTC moving.",
                color = Color.White.copy(alpha = 0.76f),
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
                lineHeight = 22.sp,
                modifier = Modifier.fillMaxWidth(0.88f)
            )
            Spacer(Modifier.height(28.dp))

            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .border(
                        BorderStroke(1.dp, Color.White.copy(alpha = 0.34f)),
                        RoundedCornerShape(28.dp)
                    ),
                shape = RoundedCornerShape(28.dp),
                colors = CardDefaults.cardColors(
                    containerColor = glassBlue.copy(alpha = 0.84f)
                ),
                elevation = CardDefaults.cardElevation(defaultElevation = 18.dp)
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(22.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                "STAFF PORTAL",
                                color = champagne,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.ExtraBold,
                                letterSpacing = 2.sp
                            )
                            Spacer(Modifier.height(5.dp))
                            Text(
                                "Welcome back",
                                style = MaterialTheme.typography.headlineSmall,
                                fontWeight = FontWeight.Bold,
                                color = primaryText
                            )
                            Text(
                                "Sign in with your school-issued account.",
                                style = MaterialTheme.typography.bodySmall,
                                color = mutedText
                            )
                        }
                        Surface(
                            shape = CircleShape,
                            color = Color(0xFF1E5A4A).copy(alpha = 0.72f),
                            modifier = Modifier.size(42.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Default.Lock,
                                    contentDescription = "Secure sign in",
                                    tint = Color(0xFF9DE3BE),
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }
                    }

                    Spacer(Modifier.height(2.dp))
                    OutlinedTextField(
                        value = email,
                        onValueChange = { email = it; errorMessage = null },
                        label = { Text("Staff email") },
                        placeholder = { Text("you@ltc.ac.ug") },
                        singleLine = true,
                        enabled = !isLoading,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Email,
                            imeAction = ImeAction.Next
                        ),
                        shape = RoundedCornerShape(15.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = primaryText,
                            unfocusedTextColor = primaryText,
                            focusedContainerColor = fieldBlue.copy(alpha = 0.46f),
                            unfocusedContainerColor = fieldBlue.copy(alpha = 0.34f),
                            focusedLabelColor = champagne,
                            unfocusedLabelColor = secondaryText,
                            focusedPlaceholderColor = mutedText,
                            unfocusedPlaceholderColor = mutedText,
                            focusedBorderColor = champagne,
                            unfocusedBorderColor = Color.White.copy(alpha = 0.30f),
                            cursorColor = champagne
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it; errorMessage = null },
                        label = { Text("Password") },
                        singleLine = true,
                        enabled = !isLoading,
                        visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            IconButton(
                                onClick = { passwordVisible = !passwordVisible },
                                enabled = !isLoading
                            ) {
                                Icon(
                                    imageVector = if (passwordVisible) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                    contentDescription = if (passwordVisible) "Hide password" else "Show password",
                                    tint = secondaryText
                                )
                            }
                        },
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Password,
                            imeAction = ImeAction.Done
                        ),
                        shape = RoundedCornerShape(15.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = primaryText,
                            unfocusedTextColor = primaryText,
                            focusedContainerColor = fieldBlue.copy(alpha = 0.46f),
                            unfocusedContainerColor = fieldBlue.copy(alpha = 0.34f),
                            focusedLabelColor = champagne,
                            unfocusedLabelColor = secondaryText,
                            focusedPlaceholderColor = mutedText,
                            unfocusedPlaceholderColor = mutedText,
                            focusedBorderColor = champagne,
                            unfocusedBorderColor = Color.White.copy(alpha = 0.30f),
                            cursorColor = champagne
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        TextButton(
                            onClick = { showRecoveryDialog = true },
                            enabled = !isLoading,
                            colors = ButtonDefaults.textButtonColors(contentColor = champagne)
                        ) {
                            Text("Forgot password?")
                        }
                    }

                    if (errorMessage != null) {
                        Surface(
                            color = Color(0xFF7F2632).copy(alpha = 0.88f),
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, Color(0xFFFFB7BF).copy(alpha = 0.55f))
                        ) {
                            Text(
                                text = errorMessage.orEmpty(),
                                color = Color(0xFFFFE7EA),
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(12.dp)
                            )
                        }
                    }

                    Button(
                        onClick = {
                            scope.launch {
                                isLoading = true
                                errorMessage = null
                                try {
                                    val staff = requireNotNull(authenticator) {
                                        "Supabase is not configured for this build."
                                    }.signIn(email, password)
                                    password = ""
                                    onAuthenticated(
                                        staff.role,
                                        staff.displayName,
                                        staff.hasExplicitFinanceAccess
                                    )
                                } catch (error: Exception) {
                                    val message = error.message.orEmpty()
                                    errorMessage = when {
                                        message.contains("not provisioned", ignoreCase = true) ->
                                            "Your account is not registered as active Lira Town College staff. Ask the administrator to verify your staff profile."
                                        message.contains("inactive", ignoreCase = true) ->
                                            "This LTC staff account is inactive. Ask the administrator to review it."
                                        message.contains("unsupported role", ignoreCase = true) ->
                                            "Your LTC staff profile has an unsupported role. Ask the administrator to correct it."
                                        message.contains("Invalid login", ignoreCase = true) ||
                                            message.contains("invalid_credentials", ignoreCase = true) ||
                                            message.contains("invalid email or password", ignoreCase = true) ->
                                            "Email or password isn't correct. Check both and try again."
                                        message.contains("Enter your staff email", ignoreCase = true) ->
                                            "Enter your staff email address."
                                        message.contains("Enter your password", ignoreCase = true) ->
                                            "Enter your password."
                                        message.contains("not configured", ignoreCase = true) ||
                                            message.contains("Supabase URL", ignoreCase = true) ->
                                            "This build is not configured for Supabase. Contact the app administrator."
                                        else ->
                                            "Sign-in or staff verification couldn't be completed. Check your connection and try again."
                                    }
                                } finally {
                                    isLoading = false
                                }
                            }
                        },
                        enabled = authenticator != null && !isLoading && email.isNotBlank() && password.isNotBlank(),
                        shape = RoundedCornerShape(15.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = champagne,
                            contentColor = midnight,
                            disabledContainerColor = Color(0xFF718397),
                            disabledContentColor = Color.White.copy(alpha = 0.88f)
                        ),
                        modifier = Modifier.fillMaxWidth().height(54.dp)
                    ) {
                        if (isLoading) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(19.dp),
                                strokeWidth = 2.dp,
                                color = Color.White
                            )
                            Spacer(Modifier.width(10.dp))
                            Text("Verifying account…", fontWeight = FontWeight.SemiBold)
                        } else {
                            Icon(Icons.Default.Lock, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(9.dp))
                            Text("Sign in securely", fontWeight = FontWeight.Bold, letterSpacing = 0.2.sp)
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Surface(color = Color(0xFFE8F4EE), shape = CircleShape, modifier = Modifier.size(7.dp)) {}
                        Spacer(Modifier.width(7.dp))
                        Text(
                            "Role permissions verified by LTC",
                            color = secondaryText,
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                }
            }

            if (showRecoveryDialog) {
                AlertDialog(
                    onDismissRequest = { showRecoveryDialog = false },
                    title = { Text("Recover staff account access") },
                    text = {
                        Text(
                            "Contact the Scholink administrator using your registered staff email. " +
                                "Do not send your password. The administrator will guide you through the secure reset process.\n\n" +
                                "Email: wanchaaaron@gmail.com\nWhatsApp / telephone: +256 772 604 777"
                        )
                    },
                    confirmButton = {
                        TextButton(
                            onClick = {
                                showRecoveryDialog = false
                                val body = "Hello Scholink administrator, I need help recovering access to my staff account. Registered email: " +
                                    email.trim() + ". Please guide me through the secure password reset process."
                                val uri = Uri.parse(
                                    "mailto:wanchaaaron@gmail.com?subject=Scholink%20account%20recovery&body=" +
                                        Uri.encode(body)
                                )
                                runCatching {
                                    context.startActivity(Intent(Intent.ACTION_SENDTO, uri))
                                }.onFailure {
                                    errorMessage = "No email application is available. Use WhatsApp at +256772604777."
                                }
                            }
                        ) { Text("Email administrator") }
                    },
                    dismissButton = {
                        Row {
                            TextButton(
                                onClick = {
                                    showRecoveryDialog = false
                                    val body = "Hello, I need help recovering my Scholink staff account. Registered email: " +
                                        email.trim() + ". Please guide me through the secure password reset process."
                                    val uri = Uri.parse("https://wa.me/256772604777?text=" + Uri.encode(body))
                                    runCatching {
                                        context.startActivity(Intent(Intent.ACTION_VIEW, uri))
                                    }.onFailure {
                                        errorMessage = "Could not open WhatsApp. Call +256772604777."
                                    }
                                }
                            ) { Text("WhatsApp") }
                            TextButton(onClick = { showRecoveryDialog = false }) { Text("Close") }
                        }
                    }
                )
            }

            Spacer(Modifier.height(20.dp))
            Text(
                text = "LTC AT THE CENTRE  •  STUDENT ACCESS SYSTEM",
                color = Color.White.copy(alpha = 0.68f),
                fontSize = 9.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.2.sp,
                textAlign = TextAlign.Center
            )
            Spacer(Modifier.height(12.dp))
        }
    }
}
