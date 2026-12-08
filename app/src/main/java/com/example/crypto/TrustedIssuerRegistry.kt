package com.example.crypto

import android.content.Context
import android.content.SharedPreferences
import java.security.PublicKey
import java.util.concurrent.ConcurrentHashMap

/**
 * Metadata record for a trusted card-issuing authority public key.
 */
data class TrustedIssuerEntry(
    val kid: String,
    val publicKeyBase64: String,
    val label: String,
    val enrolledAt: Long,
    val isRevoked: Boolean = false
)

/**
 * Persistent registry of authoritative issuer public keys installed on verification devices.
 *
 * Security Guarantee:
 * - Stores PUBLIC verification keys ONLY.
 * - Possesses ZERO signing or private key capabilities.
 * - Supports key rotation and multiple concurrent valid issuer keys.
 * - Retains server-provisioned revocation tombstones; local devices cannot authoritatively revoke keys.
 * - Backed by persistent SharedPreferences so registrations survive process termination and device reboot.
 */
object TrustedIssuerRegistry {

    private const val PREFS_NAME = "ltc_trusted_issuer_registry"
    private const val KEY_PREFIX_PUBKEY = "issuer_pubkey_"
    private const val KEY_PREFIX_LABEL = "issuer_label_"
    private const val KEY_PREFIX_ENROLLED_AT = "issuer_enrolled_at_"
    private const val KEY_PREFIX_REVOKED = "issuer_revoked_"
    private const val KEY_ISSUER_KIDS = "enrolled_issuer_kids"

    @Volatile
    private var appContext: Context? = null

    // In-memory cache for ultra-fast offline lookups at the gate
    private val keyCache = ConcurrentHashMap<String, PublicKey>()
    private val entryCache = ConcurrentHashMap<String, TrustedIssuerEntry>()

    fun initialize(context: Context) {
        appContext = context.applicationContext
        // Rebuild in-memory state from the persisted server-provisioned trust snapshot.
        keyCache.clear()
        entryCache.clear()
        loadAllFromStorage()
    }

    private fun getPrefs(): SharedPreferences? {
        return appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    /**
     * Enrolls or updates an authoritative issuer public key in the trusted registry.
     */
    internal fun registerTrustedKey(
        publicKey: PublicKey,
        label: String = "Authoritative LTC Issuer",
        enrolledAt: Long = System.currentTimeMillis()
    ): TrustedIssuerEntry {
        val kid = CardCryptoUtils.computeKeyId(publicKey)

        // A revoked key identifier is a permanent tombstone. Re-registering the
        // same public key must never reactivate credentials signed by it.
        val existing = getIssuerEntry(kid)
        if (existing?.isRevoked == true) {
            throw SecurityException(
                "Issuer key '$kid' has been revoked and cannot be re-enrolled. Generate and approve a new key."
            )
        }

        // There is no server-authorized enrollment workflow in this release.
        // Never let a local device add or reactivate a trusted issuer.
        throw SecurityException(
            "Local issuer enrollment is disabled. Provision issuer '$kid' through the school server."
        )
    }

    /**
     * Enrolls an issuer public key from its X.509 Base64 representation.
     */
    internal fun registerTrustedKeyBase64(
        publicKeyBase64: String,
        label: String = "Enrolled Issuer",
        enrolledAt: Long = System.currentTimeMillis()
    ): TrustedIssuerEntry {
        val publicKey = CardCryptoUtils.decodePublicKeyFromBase64(publicKeyBase64)
        return registerTrustedKey(publicKey, label, enrolledAt)
    }

    /**
     * Replaces the local trust snapshot with keys fetched from the authenticated school API.
     * This is intentionally internal: callers must obtain the rows from the server, never
     * from QR payloads or user-entered values.
     */
    @Synchronized
    internal fun replaceFromServer(entries: List<TrustedIssuerEntry>) {
        val prefs = getPrefs()
            ?: throw IllegalStateException("Trusted issuer registry is not initialized.")

        val incoming = entries.associateBy { it.kid.trim().lowercase() }
        require(incoming.size == entries.size) { "Server returned duplicate issuer key IDs." }

        entries.forEach { entry ->
            val cleanKid = entry.kid.trim().lowercase()
            require(cleanKid.isNotBlank()) { "Server returned an empty issuer key ID." }
            val decoded = CardCryptoUtils.decodePublicKeyFromBase64(entry.publicKeyBase64)
            require(CardCryptoUtils.computeKeyId(decoded).equals(cleanKid, ignoreCase = true)) {
                "Server issuer key ID does not match its public key."
            }
            val existing = getIssuerEntry(cleanKid)
            require(existing?.isRevoked != true || entry.isRevoked) {
                "A locally retained revoked issuer key cannot be reactivated."
            }
        }

        // Preserve local revocation tombstones even if a server response omits an old key.
        val retainedTombstones = getAllIssuers()
            .filter { it.isRevoked && it.kid !in incoming.keys }
        val snapshot = (entries + retainedTombstones).associateBy { it.kid.trim().lowercase() }

        val editor = prefs.edit().clear()
        editor.putStringSet(KEY_ISSUER_KIDS, snapshot.keys)
        snapshot.values.forEach { entry ->
            val kid = entry.kid.trim().lowercase()
            editor.putString("$KEY_PREFIX_PUBKEY$kid", entry.publicKeyBase64)
            editor.putString("$KEY_PREFIX_LABEL$kid", entry.label)
            editor.putLong("$KEY_PREFIX_ENROLLED_AT$kid", entry.enrolledAt)
            editor.putBoolean("$KEY_PREFIX_REVOKED$kid", entry.isRevoked)
        }
        check(editor.commit()) { "Could not persist the trusted issuer snapshot." }

        keyCache.clear()
        entryCache.clear()
        loadAllFromStorage()
    }

    /**
     * Retrieves the trusted public key for the specified key identifier.
     * Returns null if the kid is unknown or if the key has been revoked.
     */
    fun getPublicKey(kid: String): PublicKey? {
        val cleanKid = kid.trim().lowercase()
        val entry = entryCache[cleanKid] ?: loadEntryFromStorage(cleanKid) ?: return null
        if (entry.isRevoked) {
            return null // Revoked keys cannot verify credentials
        }

        val cached = keyCache[cleanKid]
        if (cached != null) return cached

        return try {
            val key = CardCryptoUtils.decodePublicKeyFromBase64(entry.publicKeyBase64)
            keyCache[cleanKid] = key
            key
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Returns the full metadata entry for the specified kid, including revocation status.
     */
    fun getIssuerEntry(kid: String): TrustedIssuerEntry? {
        val cleanKid = kid.trim().lowercase()
        return entryCache[cleanKid] ?: loadEntryFromStorage(cleanKid)
    }

    /**
     * Checks if the key identifier corresponds to an active, non-revoked trusted issuer.
     */
    fun isTrusted(kid: String): Boolean {
        val cleanKid = kid.trim().lowercase()
        val entry = getIssuerEntry(cleanKid) ?: return false
        return !entry.isRevoked
    }

    /**
     * Local devices cannot authoritatively revoke issuer keys. Revocation must be
     * approved and distributed by the school server; local-only mutation would
     * create inconsistent trust decisions across terminals.
     */
    internal fun revokeIssuer(kid: String): Boolean {
        throw SecurityException(
            "Local issuer revocation is disabled. Revoke issuer '${kid.trim()}' through the school server."
        )
    }

    /**
     * Removes an issuer key from the registry completely.
     */
    internal fun removeIssuer(kid: String): Boolean {
        val cleanKid = kid.trim().lowercase()
        if (getIssuerEntry(cleanKid) == null) return false
        // Keep revoked-key tombstones permanently. Deleting an entry would
        // permit the same public key to be enrolled again on this device.
        throw SecurityException(
            "Issuer entries cannot be physically removed. Revoke the key and retain its tombstone."
        )
    }

    /**
     * Lists all enrolled issuer keys.
     */
    fun getAllIssuers(): List<TrustedIssuerEntry> {
        val kids = getEnrolledKids()
        return kids.mapNotNull { getIssuerEntry(it) }
    }

    private fun persistEntry(entry: TrustedIssuerEntry) {
        val prefs = getPrefs() ?: return
        val kids = prefs.getStringSet(KEY_ISSUER_KIDS, emptySet())?.toMutableSet() ?: mutableSetOf()
        kids.add(entry.kid)

        prefs.edit()
            .putStringSet(KEY_ISSUER_KIDS, kids)
            .putString("$KEY_PREFIX_PUBKEY${entry.kid}", entry.publicKeyBase64)
            .putString("$KEY_PREFIX_LABEL${entry.kid}", entry.label)
            .putLong("$KEY_PREFIX_ENROLLED_AT${entry.kid}", entry.enrolledAt)
            .putBoolean("$KEY_PREFIX_REVOKED${entry.kid}", entry.isRevoked)
            .apply()
    }

    private fun loadEntryFromStorage(kid: String): TrustedIssuerEntry? {
        val prefs = getPrefs() ?: return null
        val pubKey = prefs.getString("$KEY_PREFIX_PUBKEY$kid", null) ?: return null
        val label = prefs.getString("$KEY_PREFIX_LABEL$kid", "Enrolled Issuer") ?: "Enrolled Issuer"
        val enrolledAt = prefs.getLong("$KEY_PREFIX_ENROLLED_AT$kid", System.currentTimeMillis())
        val isRevoked = prefs.getBoolean("$KEY_PREFIX_REVOKED$kid", false)

        val entry = TrustedIssuerEntry(
            kid = kid,
            publicKeyBase64 = pubKey,
            label = label,
            enrolledAt = enrolledAt,
            isRevoked = isRevoked
        )
        entryCache[kid] = entry
        return entry
    }

    private fun loadAllFromStorage() {
        val kids = getEnrolledKids()
        kids.forEach { kid ->
            loadEntryFromStorage(kid)
        }
    }

    private fun getEnrolledKids(): Set<String> {
        val storedKids = getPrefs()?.getStringSet(KEY_ISSUER_KIDS, emptySet()) ?: emptySet()
        val memoryKids = entryCache.keys.toSet()
        return storedKids + memoryKids
    }
}
