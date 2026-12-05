package com.example.crypto

import android.content.Context
import android.provider.Settings
import android.util.Base64
import com.example.BuildConfig
import com.example.data.auth.SupabaseClientFactory
import com.example.util.CardCryptoManager
import io.github.jan.supabase.auth.auth
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.time.Instant

data class IssuerEnrollmentResult(val requestId: String, val keyId: String, val enrolledAtMs: Long)

/** End-to-end issuer enrollment client. Private signing material stays in Android Keystore. */
class IssuerEnrollmentCoordinator(context: Context) {
    private val appContext = context.applicationContext
    private val supabase = SupabaseClientFactory.getInstance(appContext)
    private val baseUrl = BuildConfig.SUPABASE_URL.trimEnd('/')
    private val publishableKey = BuildConfig.SUPABASE_PUBLISHABLE_KEY

    suspend fun requestEnrollment(
        schoolId: String,
        deviceLabel: String,
        preferStrongBox: Boolean = true
    ): String {
        require(schoolId.isNotBlank()) { "School ID is required." }
        // Generate the device key before the approval request so leadership approves
        // this exact public key; a different key cannot be substituted afterward.
        if (!KeystoreIssuerManager.hasIssuerKey()) {
            KeystoreIssuerManager.generateIssuerKey(preferStrongBox = preferStrongBox)
        }
        val signer = KeystoreIssuerManager.getSigner()
            ?: throw IllegalStateException("The Android Keystore issuer key is unavailable.")
        val publicKeyBase64 = CardCryptoUtils.encodePublicKeyToBase64(signer.publicKey)
        val response = post(
            "/rest/v1/rpc/scholink_request_issuer_enrollment",
            JSONObject()
                .put("p_school_id", schoolId)
                .put("p_device_fingerprint_sha256", deviceFingerprintSha256())
                .put("p_device_label", deviceLabel.take(120))
                .put("p_public_key_base64", publicKeyBase64)
        )
        val raw = response.trim().removeSurrounding("\"", "\"")
        require(raw.matches(Regex("^[0-9a-fA-F-]{36}$"))) { "The server did not return a valid issuer request ID." }
        return raw
    }

    suspend fun decideEnrollmentRequest(requestId: String, decision: String, reason: String? = null) {
        require(decision == "APPROVE" || decision == "REJECT") { "Decision must be APPROVE or REJECT." }
        post(
            "/rest/v1/rpc/scholink_decide_issuer_enrollment",
            JSONObject()
                .put("p_request_id", requestId)
                .put("p_decision", decision)
                .put("p_reason", reason)
        )
    }

    suspend fun emergencyApproveEnrollmentRequest(requestId: String, reason: String) {
        require(reason.trim().length >= 20) { "Emergency approval requires a reason of at least 20 characters." }
        post(
            "/rest/v1/rpc/scholink_emergency_approve_issuer_enrollment",
            JSONObject().put("p_request_id", requestId).put("p_reason", reason.trim())
        )
    }

    suspend fun completeApprovedEnrollment(
        requestId: String,
        deviceLabel: String = "Scholink Authoritative Issuer",
        preferStrongBox: Boolean = true
    ): IssuerEnrollmentResult {
        require(requestId.matches(Regex("^[0-9a-fA-F-]{36}$"))) { "Invalid issuer request ID." }
        if (!KeystoreIssuerManager.hasIssuerKey()) {
            throw IllegalStateException(
                "This device no longer has the key associated with the approved request. " +
                    "Submit a new enrollment request from this device."
            )
        }
        val signer = KeystoreIssuerManager.getSigner()
            ?: throw IllegalStateException("The approved issuer key is unavailable in Android Keystore.")
        val publicKeyBase64 = CardCryptoUtils.encodePublicKeyToBase64(signer.publicKey)

        val challengeResponse = post(
            "/rest/v1/rpc/scholink_issue_issuer_enrollment_challenge",
            JSONObject().put("p_request_id", requestId).put("p_public_key_base64", publicKeyBase64)
        )
        val challenge = JSONArray(challengeResponse).optJSONObject(0)
            ?: throw IllegalStateException("The server did not return an issuer proof challenge.")

        val challengeId = challenge.getString("challenge_id")
        val returnedRequestId = challenge.getString("request_id")
        val schoolId = challenge.getString("school_id")
        val deviceFingerprint = challenge.getString("device_fingerprint_sha256")
        val publicKeyFingerprint = challenge.getString("public_key_fingerprint_sha256")
        val nonceBase64 = challenge.getString("nonce_base64")
        val expiresAt = challenge.getString("expires_at")

        require(returnedRequestId.equals(requestId, ignoreCase = true)) {
            "The challenge belongs to a different enrollment request."
        }
        require(deviceFingerprint == deviceFingerprintSha256()) {
            "This approved request belongs to a different device."
        }
        require(publicKeyFingerprint == sha256Hex(Base64.decode(publicKeyBase64, Base64.DEFAULT))) {
            "The challenge is not bound to this device's public key."
        }
        require(Instant.parse(expiresAt).toEpochMilli() > System.currentTimeMillis()) {
            "The issuer proof challenge has expired. Request a fresh challenge."
        }

        val proofMessage = listOf(
            "SCHOLINK-ISSUER-ENROLLMENT-V1", challengeId, requestId, schoolId,
            deviceFingerprint, publicKeyFingerprint, nonceBase64,
            Instant.parse(expiresAt).epochSecond.toString()
        ).joinToString("\n").toByteArray(Charsets.UTF_8)

        // Android JCA returns ASN.1 DER; the server strictly converts it to WebCrypto P1363.
        val signatureDer = signer.sign(proofMessage)
        val signatureBase64Url = Base64.encodeToString(
            signatureDer, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        )
        val result = JSONObject(post(
            "/functions/v1/issuer-enrollment-proof",
            JSONObject()
                .put("request_id", requestId)
                .put("challenge_id", challengeId)
                .put("nonce_base64", nonceBase64)
                .put("signature_base64url", signatureBase64Url)
                .put("public_key_base64", publicKeyBase64)
                .put("device_label", deviceLabel.take(120))
        ))
        require(result.optBoolean("enrolled", false)) {
            result.optString("error", "Issuer enrollment was not completed.")
        }
        val enrolledKeyId = result.getString("key_id")
        require(enrolledKeyId == signer.keyId) {
            "The server enrolled a different public key. Signing remains disabled."
        }
        CardCryptoManager.setActiveSigner(signer)
        return IssuerEnrollmentResult(
            requestId, enrolledKeyId,
            result.optLong("enrolled_at_ms", System.currentTimeMillis())
        )
    }

    /**
     * Downloads the school-scoped trust snapshot for verifier terminals.
     * Public keys and revocation state are accepted only from the authenticated server response.
     */
    suspend fun syncTrustedIssuerKeys(schoolId: String): Int {
        require(schoolId.isNotBlank()) { "School ID is required." }
        val rows = JSONArray(get(
            "/rest/v1/trusted_issuers?select=key_id,public_key_base64,label,enrolled_at_ms,is_revoked" +
                "&school_id=eq." + java.net.URLEncoder.encode(schoolId, "UTF-8") +
                "&order=key_id.asc"
        ))
        val entries = buildList {
            for (index in 0 until rows.length()) {
                val row = rows.optJSONObject(index)
                    ?: throw IllegalStateException("Trusted issuer response contains an invalid row.")
                val keyId = row.optString("key_id").trim().lowercase()
                val publicKey = row.optString("public_key_base64").trim()
                require(keyId.isNotBlank() && publicKey.isNotBlank()) {
                    "Trusted issuer response is missing its key ID or public key."
                }
                add(
                    TrustedIssuerEntry(
                        kid = keyId,
                        publicKeyBase64 = publicKey,
                        label = row.optString("label", "School issuer"),
                        enrolledAt = row.optLong("enrolled_at_ms", 0L),
                        isRevoked = row.optBoolean("is_revoked", true)
                    )
                )
            }
        }
        // An unexpectedly empty response must not erase a previously provisioned
        // active trust snapshot. Revocations are represented explicitly as tombstones.
        if (entries.isEmpty() && TrustedIssuerRegistry.getAllIssuers().any { !it.isRevoked }) {
            throw IllegalStateException(
                "The server returned an empty issuer trust snapshot; the previously verified snapshot was retained."
            )
        }
        TrustedIssuerRegistry.replaceFromServer(entries)
        return entries.count { !it.isRevoked }
    }

    suspend fun restoreTrustedIssuerSigner(schoolId: String): Boolean {
        val signer = KeystoreIssuerManager.getSigner() ?: run {
            CardCryptoManager.clearIssuerPrivateKey()
            return false
        }
        val rows = try {
            JSONArray(get(
                "/rest/v1/trusted_issuers?select=key_id,public_key_base64,is_revoked" +
                    "&school_id=eq." + java.net.URLEncoder.encode(schoolId, "UTF-8") +
                    "&key_id=eq." + signer.keyId +
                    "&is_revoked=eq.false"
            ))
        } catch (error: Exception) {
            CardCryptoManager.clearIssuerPrivateKey()
            throw error
        }
        val expectedPublicKey = CardCryptoUtils.encodePublicKeyToBase64(signer.publicKey)
        val trusted = (0 until rows.length()).any { index ->
            val row = rows.optJSONObject(index)
            row?.optString("key_id") == signer.keyId &&
                row.optString("public_key_base64") == expectedPublicKey &&
                row.optBoolean("is_revoked", true) == false
        }
        if (trusted) {
            CardCryptoManager.setActiveSigner(signer)
            return true
        }
        CardCryptoManager.clearIssuerPrivateKey()
        return false
    }

    private suspend fun get(path: String): String = withContext(Dispatchers.IO) {
        val accessToken = supabase.auth.currentSessionOrNull()?.accessToken
            ?: throw SecurityException("A valid signed-in staff session is required.")
        val connection = (URL(baseUrl + path).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 20_000
            setRequestProperty("apikey", publishableKey)
            setRequestProperty("Authorization", "Bearer $accessToken")
            setRequestProperty("Accept", "application/json")
        }
        try {
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val responseText = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (status !in 200..299) {
                throw IllegalStateException("Trusted issuer lookup failed ($status): ${responseText.take(250)}")
            }
            responseText
        } finally {
            connection.disconnect()
        }
    }

    fun activatePreviouslyEnrolledKeyAfterServerConfirmation(serverKeyId: String) {
        val signer = KeystoreIssuerManager.getSigner()
            ?: throw IllegalStateException("No issuer key exists in Android Keystore.")
        require(signer.keyId == serverKeyId) { "The server's trusted issuer key does not match this device." }
        CardCryptoManager.setActiveSigner(signer)
    }

    private suspend fun post(path: String, body: JSONObject): String = withContext(Dispatchers.IO) {
        val accessToken = supabase.auth.currentSessionOrNull()?.accessToken
            ?: throw SecurityException("A valid signed-in staff session is required.")
        val connection = (URL(baseUrl + path).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = 20_000
            doOutput = true
            setRequestProperty("apikey", publishableKey)
            setRequestProperty("Authorization", "Bearer $accessToken")
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Accept", "application/json")
        }
        try {
            connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val responseText = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (status !in 200..299) {
                val message = runCatching { JSONObject(responseText).optString("message") }.getOrNull()
                    ?.takeIf { it.isNotBlank() } ?: responseText.take(300)
                throw IllegalStateException("Issuer enrollment request failed ($status): $message")
            }
            responseText
        } finally {
            connection.disconnect()
        }
    }

    private fun deviceFingerprintSha256(): String {
        val androidId = Settings.Secure.getString(appContext.contentResolver, Settings.Secure.ANDROID_ID)
            ?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Android could not provide a stable device identifier.")
        val material = "SCHOLINK-DEVICE-V1|" + androidId + "|" + appContext.packageName
        return sha256Hex(material.toByteArray(Charsets.UTF_8))
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
}
