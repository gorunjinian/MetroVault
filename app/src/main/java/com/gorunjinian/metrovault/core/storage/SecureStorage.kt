package com.gorunjinian.metrovault.core.storage

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Stable
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import androidx.core.content.edit
import com.gorunjinian.metrovault.core.crypto.BiometricPasswordManager
import com.gorunjinian.metrovault.core.crypto.FingerprintSettings
import com.gorunjinian.metrovault.core.crypto.FingerprintSlot
import com.gorunjinian.metrovault.core.crypto.KeyDerivation
import com.gorunjinian.metrovault.core.crypto.LoginAttemptManager
import com.gorunjinian.metrovault.core.crypto.SealedSecret
import com.gorunjinian.metrovault.core.crypto.SessionKeyManager
import com.gorunjinian.metrovault.core.logging.AppLog
import com.gorunjinian.metrovault.data.model.CosignerInfo
import com.gorunjinian.metrovault.data.model.WalletKeys
import com.gorunjinian.metrovault.data.model.WalletMetadata
import com.gorunjinian.metrovault.data.model.WalletSecrets
import org.json.JSONArray
import java.io.File

/**
 * Secure password record with per-user salt.
 * Stored format: salt:hash:iterations[:version] (Base64 encoded)
 *
 * Version semantics for [hash]:
 * - [VERSION_LEGACY] (3-part records): hash is the raw PBKDF2 master key.
 *   Insecure at rest — the same bytes derive the wallet encryption key — so
 *   legacy records are upgraded in place on the first successful verification.
 * - [VERSION_VERIFIER]: hash = HKDF(masterKey, "password-verification"), which
 *   is one-way with respect to the master key and safe to store.
 */
data class PasswordHash(
    val hash: ByteArray,
    val salt: ByteArray,
    val iterations: Int,
    val version: Int = VERSION_VERIFIER
) {
    fun toStorageString(): String {
        val saltB64 = Base64.getEncoder().encodeToString(salt)
        val hashB64 = Base64.getEncoder().encodeToString(hash)
        return "$saltB64:$hashB64:$iterations:$version"
    }

    /** Whether [masterKey], derived with this record's salt, comes from its password. */
    fun matches(masterKey: ByteArray): Boolean {
        if (version < VERSION_VERIFIER) return MessageDigest.isEqual(masterKey, hash)
        val verifier = KeyDerivation.deriveVerifier(masterKey)
        return try {
            MessageDigest.isEqual(verifier, hash)
        } finally {
            verifier.fill(0)
        }
    }

    companion object {
        const val VERSION_LEGACY = 1
        const val VERSION_VERIFIER = 2

        /** A record no password matches, which looks like any other. */
        fun filler(iterations: Int): PasswordHash {
            val random = SecureRandom()
            return PasswordHash(
                hash = ByteArray(32).also { random.nextBytes(it) },
                salt = ByteArray(32).also { random.nextBytes(it) },
                iterations = iterations
            )
        }

        fun fromStorageString(str: String): PasswordHash {
            val parts = str.split(":")
            require(parts.size == 3 || parts.size == 4) { "Invalid password hash format" }
            return PasswordHash(
                salt = Base64.getDecoder().decode(parts[0]),
                hash = Base64.getDecoder().decode(parts[1]),
                iterations = parts[2].toInt(),
                version = if (parts.size == 4) parts[3].toInt() else VERSION_LEGACY
            )
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PasswordHash) return false
        return hash.contentEquals(other.hash) &&
                salt.contentEquals(other.salt) &&
                iterations == other.iterations &&
                version == other.version
    }

    override fun hashCode(): Int {
        var result = hash.contentHashCode()
        result = 31 * result + salt.contentHashCode()
        result = 31 * result + iterations
        result = 31 * result + version
        return result
    }
}

/**
 * Result of a login-password verification attempt.
 *
 * @property lockedOut true when the failure was caused by rate limiting, not a
 *   wrong password — callers must not treat this as stale credentials.
 * @property isDuress true when the entered password is the duress password.
 *   [success] is false and no session was opened; the caller runs
 *   [SecureStorage.enterDuressSession], which wipes all data and opens the
 *   fake session that stands in for a normal unlock.
 * @property interrupted true when the password was right but the app was
 *   locked while it was being checked, so no session was opened. Not a
 *   failed attempt: the user unlocks again when they come back.
 */
data class PasswordVerification(
    val success: Boolean,
    val isDecoy: Boolean = false,
    val errorMessage: String? = null,
    val lockedOut: Boolean = false,
    val isDuress: Boolean = false,
    val interrupted: Boolean = false
)

/**
 * Secure storage for passwords and wallet data.
 *
 * Architecture:
 * - Password verification: PBKDF2 (at login only, iteration count stored per
 *   record) + one-way HKDF verifier stored on disk — the stored verifier
 *   cannot be used to derive the wallet encryption key
 * - Wallet data: each vault is one block encrypted under its own password key
 *   (derived via HKDF at login), see [SealedVault]
 * - Storage: [AppStorage], one file encrypted under an Android Keystore key
 *
 * What someone who gets past the Keystore layer can read without a password:
 * three password records, two encrypted blocks and the settings. Those are
 * the same whatever is set up. The records of the decoy and duress passwords
 * and the decoy vault's block are random when unused, and which of them are
 * real is noted inside the main vault only.
 *
 * A vault can be read and changed only in a session of its own. In any other
 * moment, after a lock for one, it can't be read: loading one thing then gives
 * null, loading a list throws [IllegalStateException], and saving gives false.
 * It never looks like an empty vault.
 *
 * Performance:
 * - Login: ~200ms (PBKDF2 key derivation)
 * - All other operations: a few ms (just AES-GCM), and saving waits for the disk
 *
 * Marked as @Stable for Compose: identity doesn't change, prevents unnecessary recomposition.
 */
@Stable
class SecureStorage internal constructor(
    private val context: Context,
    appStorage: () -> AppStorage,
    /** PBKDF2 iterations of new password records. Tests need fewer. */
    private val iterations: Int = PBKDF2_ITERATIONS
) {

    constructor(context: Context) : this(context, { AppStorage.get(context) })

    private val storage by lazy(appStorage)

    private val sessionKeyManager = SessionKeyManager.getInstance()
    private val loginAttemptManager = LoginAttemptManager(context)

    companion object {
        private const val TAG = "SecureStorage"
        internal const val KEY_PASSWORD_HASH = "password_hash"
        private const val KEY_DECOY_PASSWORD_HASH = "decoy_password_hash"
        // Lives in the main vault's section: it is a verifier only, nothing is
        // encrypted under it, and it is wiped together with everything else.
        private const val KEY_DURESS_PASSWORD_HASH = "duress_password_hash"

        /** A vault, sealed ([SealedVault]). */
        internal const val KEY_VAULT = "vault"

        // What a section holds besides its vault. Anything else in it is an entry of a vault that
        // isn't sealed yet: releases up to 4.1.0 stored all of them side by side
        private val OUTSIDE_VAULT =
            setOf(KEY_PASSWORD_HASH, KEY_DECOY_PASSWORD_HASH, KEY_DURESS_PASSWORD_HASH, KEY_VAULT)

        // Shared rejection text for any password that collides with one of the
        // other passwords. Kept neutral, although only a main session sets or
        // changes passwords: a decoy session must never see it (#91).
        private const val PASSWORD_UNAVAILABLE = "This password is unavailable — choose a different one"

        // Kept outside AppStorage, as ordinary preference files. The first only by older releases
        private val PLAIN_FILES = listOf(BiometricPasswordManager.PREFS_NAME, LoginAttemptManager.PREFS_NAME)

        // Names inside a vault
        private const val KEY_WALLET_IDS = "wallet_ids"
        private const val KEY_WALLET_ORDER = "wallet_order"
        private const val KEY_KEY_IDS = "wallet_key_ids"       // Index of all WalletKeys IDs
        private const val KEY_MIGRATION_VERSION = "migration_version"
        private const val CURRENT_MIGRATION_VERSION = 2        // v2 = WalletKeys refactoring
        private const val KEY_AUTO_OPEN = "auto_open_single_wallet"
        private const val PREFIX_WALLET_META = "wallet_meta_"

        // Seeds, each encrypted with the vault's key once more
        private const val PREFIX_WALLET_KEY = "wallet_key_"
        private const val PREFIX_WALLET_SECRETS = "wallet_secrets_"

        // Inside the main vault only: which records outside are real, and the fingerprint slot that
        // triggers the duress wipe, with the secret it holds. Both flags are there once the vault
        // is sealed, and only from then on is an unused record filled with random bytes
        internal const val KEY_HAS_DECOY = "has_decoy_password"
        internal const val KEY_HAS_DURESS = "has_duress_password"
        private const val KEY_DURESS_SLOT = "duress_fingerprint_slot"
        private const val KEY_DURESS_SLOT_SECRET = "duress_fingerprint_secret"

        // Iteration count for NEWLY created password records (OWASP figure for
        // PBKDF2-HMAC-SHA256). Records with fewer are made anew at the next
        // unlock with their password. Raising it needs the unused records to
        // follow, or they stand out from the real ones.
        private const val PBKDF2_ITERATIONS = 600_000

        // Held while a vault is read, changed and saved, so that two changes at once don't drop
        // each other's. For all instances: they share one storage
        private val VAULT_LOCK = Any()
    }

    /** The two vaults: the section of the storage each is in, and what belongs to it elsewhere. */
    private enum class Vault(
        val section: StorageSection,
        val recordName: String,
        val fingerprintTarget: String,
        /** The setting [KEY_AUTO_OPEN] was until it moved into the vault. */
        val oldAutoOpenSetting: String
    ) {
        MAIN(
            StorageSection.MAIN, KEY_PASSWORD_HASH,
            BiometricPasswordManager.TARGET_MAIN, "auto_open_single_wallet_main"
        ),
        DECOY(
            StorageSection.DECOY, KEY_DECOY_PASSWORD_HASH,
            BiometricPasswordManager.TARGET_DECOY, "auto_open_single_wallet_decoy"
        );

        companion object {
            fun of(isDecoy: Boolean) = if (isDecoy) DECOY else MAIN
        }
    }

    // Every vault read and write goes through these. During a duress session
    // they resolve to RAM-only stores so the fake session never touches disk;
    // otherwise to the encrypted storage. Only the wipe, the startup safety
    // net and what a duress session doesn't offer address the storage directly.
    private val mainPrefs: MapPreferences
        get() = if (DuressSession.isActive) DuressSession.mainPrefs else storage.main

    private val decoyPrefs: MapPreferences
        get() = if (DuressSession.isActive) DuressSession.decoyPrefs else storage.decoy

    // ============================================================================
    // SEALED VAULTS
    // ============================================================================

    /** Runs [use] with the encryption key of the vault that [masterKey] is for. */
    private fun <T> withVaultKey(masterKey: ByteArray, use: (ByteArray) -> T): T {
        val key = KeyDerivation.deriveWalletEncryptionKey(masterKey)
        return try {
            use(key)
        } finally {
            key.fill(0)
        }
    }

    /**
     * The entries of [vault], whose [section] this is.
     *
     * @throws VaultUnavailableException when [masterKey] is not the vault's
     */
    private fun entriesOf(
        vault: Vault,
        section: Map<String, Any>,
        masterKey: ByteArray,
        inDuressSession: Boolean
    ): Map<String, Any> {
        val sealed = section[KEY_VAULT] as? String
        if (sealed != null) return withVaultKey(masterKey) { SealedVault.open(sealed, it) }

        // Not sealed yet, so it can be read with any key. Sealing it with one that isn't its own
        // would lock its owner out. A duress session's vaults know no other key than its own
        if (!inDuressSession && parsePasswordRecord(section[vault.recordName])?.matches(masterKey) != true) {
            throw VaultUnavailableException("The session isn't this vault's")
        }
        return section - OUTSIDE_VAULT
    }

    /**
     * The entries of a vault, for reading.
     *
     * @throws IllegalStateException when the session has ended or is the other vault's
     */
    private fun openVault(isDecoy: Boolean): Map<String, Any> = readVault(isDecoy) { entries, _ -> entries }

    /** [openVault] for what also needs the vault's key: [read] gets the one its seeds are encrypted with. */
    private fun <T> readVault(isDecoy: Boolean, read: (entries: Map<String, Any>, key: ByteArray) -> T): T {
        val vault = Vault.of(isDecoy)
        fun open() = sessionKeyManager.withMasterKey { masterKey ->
            val inDuressSession = DuressSession.isActive
            val section = when {
                !inDuressSession -> if (isDecoy) storage.decoy else storage.main
                else -> if (isDecoy) DuressSession.decoyPrefs else DuressSession.mainPrefs
            }
            val entries = entriesOf(vault, section.all, masterKey, inDuressSession)
            withVaultKey(masterKey) { read(entries, it) }
        }
        return try {
            open()
        } catch (_: VaultUnavailableException) {
            // A password change saves the vault under the new key and then moves the session to it.
            // Between the two the keys differ: wait for it to finish, then look again
            synchronized(VAULT_LOCK) { open() }
        }
    }

    /**
     * Changes the entries of a vault and saves it, waiting for the disk. Returns whether the
     * change got there, so nothing is reported saved that a crash or a full disk would lose.
     *
     * @throws IllegalStateException when the session has ended or is the other vault's
     */
    private fun changeVault(isDecoy: Boolean, change: (MutableMap<String, Any>) -> Unit): Boolean =
        changeWithVault(Vault.of(isDecoy)) { entries, _ -> change(entries) }

    /**
     * [changeVault] for a [change] that needs the vault's key, to encrypt a seed, or that also
     * touches something outside the vault: all in one write.
     */
    private fun changeWithVault(
        vault: Vault,
        change: StorageEdit.(entries: MutableMap<String, Any>, key: ByteArray) -> Unit
    ): Boolean = synchronized(VAULT_LOCK) {
        sessionKeyManager.withMasterKey { masterKey ->
            val write: StorageEdit.() -> Unit = { writeVault(vault, masterKey, change = change) }
            if (DuressSession.isActive) DuressSession.edit(write) else storage.edit(write)
        }
    }

    /** A record made for a vault, with its key. [samePassword] when only the record is new. */
    private class NewRecord(val record: PasswordHash, val masterKey: ByteArray, val samePassword: Boolean)

    /**
     * Seals [vault] again after [change], and with [renewed] under a new key. Part of the edit
     * under way: if anything here fails, nothing is saved.
     *
     * The first time, all that older releases left readable goes in with it ([takeIn]).
     *
     * @param masterKey the key the vault is under now
     */
    private fun StorageEdit.writeVault(
        vault: Vault,
        masterKey: ByteArray,
        renewed: NewRecord? = null,
        byFingerprint: Boolean = false,
        change: StorageEdit.(entries: MutableMap<String, Any>, key: ByteArray) -> Unit = { _, _ -> }
    ) {
        val section = this[vault.section]
        val entries = HashMap(entriesOf(vault, section, masterKey, inDuressSession))
        withVaultKey(masterKey) { oldKey ->
            withVaultKey(renewed?.masterKey ?: masterKey) { newKey ->
                if (renewed != null) {
                    reEncryptSeeds(entries, oldKey, newKey)
                    section[vault.recordName] = renewed.record.toStorageString()
                }
                if (!inDuressSession) {
                    if (KEY_VAULT !in section) takeIn(vault, entries)
                    updateFingerprint(vault, entries, oldKey, newKey, renewed?.samePassword != false, byFingerprint)
                }
                change(entries, newKey)
                if (KEY_VAULT !in section) section.keys.retainAll(OUTSIDE_VAULT)
                section[KEY_VAULT] = SealedVault.seal(entries, newKey)
            }
        }
    }

    /**
     * Completes [entries], those of a [vault] about to be sealed for the first time: its setting
     * moves in from the settings, and the main vault notes which of the other passwords are set
     * before the unused ones are filled up.
     */
    private fun StorageEdit.takeIn(vault: Vault, entries: MutableMap<String, Any>) {
        settings.remove(vault.oldAutoOpenSetting)?.let { entries[KEY_AUTO_OPEN] = it }
        if (vault != Vault.MAIN) return

        entries[KEY_HAS_DURESS] = KEY_DURESS_PASSWORD_HASH in main
        entries[KEY_HAS_DECOY] = KEY_DECOY_PASSWORD_HASH in decoy
        if (entries[KEY_HAS_DECOY] != true) settings.remove(Vault.DECOY.oldAutoOpenSetting)
        if (KEY_DURESS_PASSWORD_HASH !in main) main[KEY_DURESS_PASSWORD_HASH] = fillerRecord()
        // An older release can have lost the decoy vault's record, but not its wallets. They open
        // with no password, so they stay as they are until a decoy password is set again
        if (decoy.isEmpty()) fillUnusedDecoy()
    }

    private fun fillerRecord(): String = PasswordHash.filler(iterations).toStorageString()

    /** Makes the decoy vault look like one that is in use. */
    private fun StorageEdit.fillUnusedDecoy() {
        decoy[KEY_DECOY_PASSWORD_HASH] = fillerRecord()
        decoy[KEY_VAULT] = SealedVault.filler()
    }

    /** What a vault holds before its first wallet. */
    private fun newVault(): Map<String, Any> = mapOf(KEY_MIGRATION_VERSION to CURRENT_MIGRATION_VERSION)

    /**
     * Re-encrypts the seeds in [entries], which carry a layer of their own, from [oldKey] to
     * [newKey]. This covers WalletKeys and any legacy WalletSecrets left by old versions.
     *
     * One that [oldKey], which is known to be right, can't decrypt was unreadable before. It is
     * kept unchanged rather than blocking the others.
     *
     * @throws IllegalStateException when none can be decrypted although there are some: then
     *   something is systematically wrong, and going on would orphan the entire vault
     */
    private fun reEncryptSeeds(entries: MutableMap<String, Any>, oldKey: ByteArray, newKey: ByteArray) {
        var seeds = 0
        var reEncrypted = 0
        for (entry in entries) {
            val isSeed = entry.key.startsWith(PREFIX_WALLET_KEY) || entry.key.startsWith(PREFIX_WALLET_SECRETS)
            val value = entry.value
            if (!isSeed || value !is String) continue // the list of key ids has the same prefix
            seeds++
            val plaintext = try {
                KeyDerivation.decryptAesGcm(decodeBase64(value), oldKey)
            } catch (_: Exception) {
                AppLog.w(TAG) { "Seed undecryptable with verified old key - preserving as-is" }
                continue
            }
            try {
                entry.setValue(encodeBase64(KeyDerivation.encryptAesGcm(plaintext, newKey)))
            } finally {
                plaintext.fill(0)
            }
            reEncrypted++
        }
        check(seeds == 0 || reEncrypted > 0) { "None of $seeds seeds could be decrypted" }
        AppLog.d(TAG) { "$reEncrypted of $seeds seeds re-encrypted" }
    }

    // ============================================================================
    // PASSWORD MANAGEMENT
    // ============================================================================

    /**
     * Creates a new verifier-format password record for [password].
     */
    private fun createPasswordRecord(password: String): Pair<PasswordHash, ByteArray> {
        val salt = sessionKeyManager.generateSalt()
        val masterKey = KeyDerivation.pbkdf2(password, salt, iterations)
        val record = PasswordHash(KeyDerivation.deriveVerifier(masterKey), salt, iterations)
        return record to masterKey
    }

    /**
     * Sets the main password. Called on first launch. The records of the other
     * two passwords and the decoy vault are filled up in the same write, so
     * the app never looks different from one where they are in use.
     */
    fun setMainPassword(password: String): Boolean {
        return !hasMainPassword() && try {
            val [record, masterKey] = createPasswordRecord(password)
            val vault = newVault() + mapOf(KEY_HAS_DECOY to false, KEY_HAS_DURESS to false)
            val sealed = try {
                withVaultKey(masterKey) { SealedVault.seal(vault, it) }
            } finally {
                masterKey.fill(0)
            }
            val saved = storage.edit {
                main[KEY_PASSWORD_HASH] = record.toStorageString()
                main[KEY_VAULT] = sealed
                main[KEY_DURESS_PASSWORD_HASH] = fillerRecord()
                fillUnusedDecoy()
            }
            if (saved) AppLog.d(TAG) { "Password set" }
            saved
        } catch (e: Exception) {
            AppLog.e(TAG, e) { "Failed to set password: ${e.message}" }
            false
        }
    }

    /**
     * Sets the decoy password. It must differ from the main and duress passwords.
     *
     * @return Pair<success, errorMessage>
     */
    fun setDecoyPassword(password: String): Pair<Boolean, String?> {
        if (hasDecoyPassword()) return false to "A decoy password is already set"

        val match = matchPasswordRecords(password)
        if (match.main || match.duress) {
            AppLog.w(TAG) { "Password cannot match existing password" }
            return false to PASSWORD_UNAVAILABLE
        }

        return try {
            val [record, masterKey] = createPasswordRecord(password)
            val saved = try {
                changeWithVault(Vault.MAIN) { mainVault, _ ->
                    check(mainVault[KEY_HAS_DECOY] != true) { "A decoy password is already set" }
                    // Without a sealed vault, these are entries an older release left without a record
                    val left = if (KEY_VAULT in decoy) emptyMap() else decoy - OUTSIDE_VAULT
                    decoy.clear()
                    decoy[KEY_DECOY_PASSWORD_HASH] = record.toStorageString()
                    decoy[KEY_VAULT] = withVaultKey(masterKey) { SealedVault.seal(newVault() + left, it) }
                    mainVault[KEY_HAS_DECOY] = true
                }
            } finally {
                masterKey.fill(0)
            }
            if (!saved) return false to "Failed to save decoy password"
            AppLog.d(TAG) { "Password set" }
            true to null
        } catch (e: Exception) {
            AppLog.e(TAG, e) { "Failed to set password: ${e.message}" }
            false to "Failed to save decoy password"
        }
    }

    /**
     * Sets or replaces the duress password — the password that, when entered on
     * the unlock screen, destroys all app data (see [wipeAllData]).
     *
     * It must differ from both vault passwords: a collision would make the
     * login ambiguous and could wipe the device on a legitimate unlock. There
     * is no old-password step because nothing is encrypted under it; the
     * caller is already authenticated in the main vault.
     *
     * @return Pair<success, errorMessage>
     */
    fun setDuressPassword(password: String): Pair<Boolean, String?> {
        if (classifyPassword(password) != PasswordOwner.NONE) {
            AppLog.w(TAG) { "Duress password cannot match a vault password" }
            return false to PASSWORD_UNAVAILABLE
        }

        return try {
            val [record, masterKey] = createPasswordRecord(password)
            masterKey.fill(0)
            if (!saveDuressRecord(record.toStorageString(), inUse = true)) {
                return false to "Failed to save duress password"
            }
            AppLog.d(TAG) { "Duress password set" }
            true to null
        } catch (e: Exception) {
            AppLog.e(TAG, e) { "Failed to set duress password: ${e.message}" }
            false to "Failed to save duress password"
        }
    }

    /**
     * Removes the duress password. Entering it afterward is just a wrong password.
     */
    fun removeDuressPassword(): Boolean {
        return try {
            val removed = saveDuressRecord(fillerRecord(), inUse = false)
            if (removed) AppLog.d(TAG) { "Duress password removed" }
            removed
        } catch (e: Exception) {
            AppLog.e(TAG, e) { "Failed to remove duress password: ${e.message}" }
            false
        }
    }

    private fun saveDuressRecord(record: String, inUse: Boolean): Boolean = changeWithVault(Vault.MAIN) { mainVault, _ ->
        main[KEY_DURESS_PASSWORD_HASH] = record
        mainVault[KEY_HAS_DURESS] = inUse
        // The duress fingerprint's tag says whether there is a duress password
        val slot = FingerprintSettings.read(settings)
        val secret = mainVault[KEY_DURESS_SLOT_SECRET] as? String
        if (slot != null && slot.ciphertext == mainVault[KEY_DURESS_SLOT] && secret != null) {
            settings[FingerprintSettings.KEY_TAG] = duressTag(secret, slot.ciphertext, inUse)
        }
    }

    private fun encodeBase64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    private fun decodeBase64(text: String): ByteArray = Base64.getDecoder().decode(text)

    fun hasMainPassword(): Boolean = mainPrefs.contains(KEY_PASSWORD_HASH)

    /** Whether a decoy password is set. Only a main session can tell; any other gets no. */
    fun hasDecoyPassword(): Boolean = isInUse(KEY_HAS_DECOY) { decoyPrefs.contains(KEY_DECOY_PASSWORD_HASH) }

    /** Whether a duress password is set. Only a main session can tell; any other gets no. */
    fun hasDuressPassword(): Boolean = isInUse(KEY_HAS_DURESS) { mainPrefs.contains(KEY_DURESS_PASSWORD_HASH) }

    /** What the main vault says under [flag]. Until it is sealed no record is a filler: then [isStored] says it. */
    private fun isInUse(flag: String, isStored: () -> Boolean): Boolean = try {
        openVault(isDecoy = false)[flag] as? Boolean ?: isStored()
    } catch (e: IllegalStateException) {
        AppLog.w(TAG) { "Only a main session can tell which passwords are set: ${e.message}" }
        false
    }

    /** The password record at [key], or null when there is none or it doesn't parse. */
    private fun readPasswordRecord(prefs: SharedPreferences, key: String): PasswordHash? =
        parsePasswordRecord(prefs.getString(key, null))

    private fun parsePasswordRecord(stored: Any?): PasswordHash? = try {
        (stored as? String)?.let { PasswordHash.fromStorageString(it) }
    } catch (e: Exception) {
        AppLog.e(TAG) { "Invalid stored password record: ${e.message}" }
        null
    }

    /**
     * Rewrites a matched legacy record, which stored the raw master key, in the
     * one-way verifier format. The master key (and thus the wallet encryption
     * key) is unchanged, so no data re-encryption is needed.
     */
    private fun upgradeLegacyRecord(
        prefs: SharedPreferences,
        key: String,
        stored: PasswordHash,
        masterKey: ByteArray
    ) {
        if (stored.version >= PasswordHash.VERSION_VERIFIER) return
        if (prefs.save(key, verifierRecord(stored, masterKey).toStorageString())) {
            AppLog.d(TAG) { "Upgraded password record to verifier format" }
        }
    }

    /** [stored] in the verifier format, for the same [masterKey]: salt and iterations stay. */
    private fun verifierRecord(stored: PasswordHash, masterKey: ByteArray) =
        PasswordHash(KeyDerivation.deriveVerifier(masterKey), stored.salt, stored.iterations)

    /** Saves [value] and waits for the disk. Returns whether it got there. */
    @SuppressLint("UseKtx") // the KTX edit {} drops commit()'s result
    private fun SharedPreferences.save(key: String, value: String): Boolean = edit().putString(key, value).commit()

    /**
     * Brings a vault up to date at an unlock with its password, in one write:
     * - one that isn't sealed yet, from an older release, is sealed;
     * - a record from before 3.9.5, with fewer iterations or its key in the clear, is replaced.
     *   The password stays the same but the key changes, so its seeds are encrypted anew;
     * - what the fingerprint opens goes out of the settings, once that is known for certain.
     *
     * A vault with seeds of which none can be decrypted keeps its key and salt: up to 3.8.7,
     * changing the decoy password from a main session left the decoy seeds like that, and a main
     * wallet made next under the decoy vault's key. Only the key in the clear goes then.
     *
     * If it can't be saved, on a full disk for one, the vault opens as it is and the next
     * unlock tries again.
     *
     * @param byFingerprint whether the password came out of the fingerprint slot
     * @return the vault's new master key, or null when it is still under [masterKey]. The caller
     *   wipes it.
     */
    private fun bringUpToDate(
        vault: Vault,
        password: String,
        stored: PasswordHash,
        masterKey: ByteArray,
        byFingerprint: Boolean
    ): ByteArray? {
        if (DuressSession.isActive) return null
        fun write(renewed: NewRecord?, sameKeyRecord: PasswordHash? = null): Boolean = try {
            synchronized(VAULT_LOCK) {
                storage.edit {
                    writeVault(vault, masterKey, renewed, byFingerprint)
                    if (sameKeyRecord != null) this[vault.section][vault.recordName] = sameKeyRecord.toStorageString()
                }
            }
        } catch (e: Exception) {
            AppLog.e(TAG, e) { "A vault can't be brought up to date: ${e.message}" }
            false
        }

        val isCurrent = stored.version >= PasswordHash.VERSION_VERIFIER && stored.iterations >= iterations
        if (!isCurrent) {
            val [record, newMasterKey] = createPasswordRecord(password)
            if (write(NewRecord(record, newMasterKey, samePassword = true))) return newMasterKey
            newMasterKey.fill(0)
        }
        val slot = FingerprintSettings.read(storage.settings.all)
        val targetCanGo = slot != null && canHideTarget(slot, vault, byFingerprint)
        val withoutKey = if (stored.version < PasswordHash.VERSION_VERIFIER) verifierRecord(stored, masterKey) else null
        if (withoutKey != null || targetCanGo || !storageOf(vault).contains(KEY_VAULT)) {
            write(renewed = null, sameKeyRecord = withoutKey)
        }
        return null
    }

    private fun storageOf(vault: Vault): MapPreferences = if (vault == Vault.DECOY) storage.decoy else storage.main

    /**
     * Verifies password with rate limiting.
     * On success, initializes the session key for subsequent operations.
     *
     * The duress password is recognized only here — the unlock path — and is
     * reported via [PasswordVerification.isDuress] rather than acted on, so
     * the caller controls the wipe. It is checked even while rate-limit locked
     * out: a user under coercion must always be able to trigger it.
     *
     * Every attempt, locked out or not, does the same work against all three
     * records ([UnlockRecordCheck]), so how long an answer takes doesn't show
     * which records exist or which one matched. Precedence is unchanged:
     * main, then decoy, then duress (they never collide anyway), and while
     * locked out only the duress password is acted on.
     *
     * Only the main password clears the failed-attempt count (#90). The decoy
     * password is the one given out under coercion: if it cleared the count,
     * its holder could guess twice for free, unlock the decoy to start over,
     * and never reach a lockout or the wipe.
     *
     * A vault from an older release is also brought up to date here, the one
     * place that has its password ([bringUpToDate]).
     *
     * @param byFingerprint whether the password came out of the fingerprint slot. Then a
     *   failure doesn't count toward lockout/wipe, and it can't be the duress password: only a
     *   human typing that may wipe the device
     * @param generation [SessionKeyManager.currentGeneration] read when the
     *   user acted, before any derivation; if the app is locked after that,
     *   no session is started (see [PasswordVerification.interrupted])
     */
    fun verifyPassword(
        password: String,
        byFingerprint: Boolean = false,
        generation: Long = sessionKeyManager.currentGeneration()
    ): PasswordVerification {
        val allowDuress = !byFingerprint
        val lockedOut = loginAttemptManager.isLockedOut()
        val mainRecord = readPasswordRecord(mainPrefs, KEY_PASSWORD_HASH)
        val decoyRecord = readPasswordRecord(decoyPrefs, KEY_DECOY_PASSWORD_HASH)
        val matches = UnlockRecordCheck.check(
            password,
            main = mainRecord,
            decoy = decoyRecord,
            duress = readPasswordRecord(mainPrefs, KEY_DURESS_PASSWORD_HASH),
            iterations = iterations
        )
        try {
            if (lockedOut) {
                if (allowDuress && matches.duress != null) {
                    return PasswordVerification(success = false, isDuress = true)
                }
                val remaining = loginAttemptManager.getRemainingLockoutTime()
                return PasswordVerification(
                    success = false,
                    errorMessage = "Too many failed attempts. Try again in ${loginAttemptManager.formatRemainingTime(remaining)}",
                    lockedOut = true
                )
            }

            // Main password, then decoy
            val vaults = listOf(
                Triple(Vault.MAIN, mainRecord, matches.main),
                Triple(Vault.DECOY, decoyRecord, matches.decoy)
            )
            for ([vault, record, masterKey] in vaults) {
                if (record == null || masterKey == null) continue
                if (byFingerprint && !isSlotOf(vault, masterKey)) {
                    AppLog.w(TAG) { "The fingerprint slot was set up for something else" }
                    break
                }
                val newMasterKey = bringUpToDate(vault, password, record, masterKey, byFingerprint)
                val started = try {
                    sessionKeyManager.initializeSessionWithMasterKey(newMasterKey ?: masterKey, generation)
                } finally {
                    newMasterKey?.fill(0)
                }
                if (!started) return PasswordVerification(success = false, interrupted = true)
                if (vault == Vault.MAIN) loginAttemptManager.resetAttempts()
                AppLog.d(TAG) { "Password verified, session initialized" }
                return PasswordVerification(success = true, isDecoy = vault == Vault.DECOY)
            }

            // Neither vault matched: last, the duress password
            if (allowDuress && matches.duress != null) {
                return PasswordVerification(success = false, isDuress = true)
            }
        } finally {
            matches.wipe()
        }

        // Failed
        if (byFingerprint) {
            return PasswordVerification(success = false, errorMessage = "Incorrect password")
        }
        val lockoutUntil = loginAttemptManager.recordFailedAttempt()
        val message = if (lockoutUntil > System.currentTimeMillis()) {
            "Incorrect password. Locked out for ${loginAttemptManager.formatRemainingTime(lockoutUntil - System.currentTimeMillis())}"
        } else {
            "Incorrect password"
        }
        return PasswordVerification(success = false, errorMessage = message)
    }

    /** Which of the three password records a password matched. */
    private class RecordMatch(val main: Boolean, val decoy: Boolean, val duress: Boolean)

    /**
     * Checks [password] against the main, decoy and duress records with the same
     * work whatever is set up ([UnlockRecordCheck]), for every prompt after the
     * unlock screen. Checking one record at a time and stopping at a match made
     * those prompts a tell too: in a main session a wrong password took twice
     * as long as the right one, in a decoy session both took as long, and in a
     * duress session the answer came at once. A legacy record that matched is
     * upgraded, as at unlock.
     *
     * Reads through [mainPrefs] and [decoyPrefs], so a duress session checks
     * its RAM records, missing ones costing a derivation like anywhere else.
     */
    private fun matchPasswordRecords(password: String): RecordMatch {
        val records = listOf(
            Triple(mainPrefs, KEY_PASSWORD_HASH, readPasswordRecord(mainPrefs, KEY_PASSWORD_HASH)),
            Triple(decoyPrefs, KEY_DECOY_PASSWORD_HASH, readPasswordRecord(decoyPrefs, KEY_DECOY_PASSWORD_HASH)),
            Triple(mainPrefs, KEY_DURESS_PASSWORD_HASH, readPasswordRecord(mainPrefs, KEY_DURESS_PASSWORD_HASH))
        )
        val matches = UnlockRecordCheck.check(
            password,
            main = records[0].third,
            decoy = records[1].third,
            duress = records[2].third,
            iterations = iterations
        )
        try {
            val keys = listOf(matches.main, matches.decoy, matches.duress)
            for ([index, masterKey] in keys.withIndex()) {
                val [prefs, key, record] = records[index]
                if (record != null && masterKey != null) upgradeLegacyRecord(prefs, key, record, masterKey)
            }
            return RecordMatch(
                main = matches.main != null,
                decoy = matches.decoy != null,
                duress = matches.duress != null
            )
        } finally {
            matches.wipe()
        }
    }

    /** Which vault a password belongs to. See [classifyPassword]. */
    enum class PasswordOwner { MAIN, DECOY, NONE }

    /**
     * Identifies which vault a password belongs to, without rate limiting,
     * with the same work every time ([matchPasswordRecords]).
     *
     * The duress password is never a vault owner: every prompt other than the
     * unlock screen treats it as an incorrect password.
     *
     * Inside a duress session the "decoy" record is whatever [DuressSession]
     * holds in RAM (the duress password's verifier, or nothing, in which case
     * any non-empty password passes) so the fake session can answer prompts.
     */
    fun classifyPassword(password: String): PasswordOwner {
        val match = matchPasswordRecords(password)
        return when {
            DuressSession.acceptsAnyPassword ->
                if (password.isNotEmpty()) PasswordOwner.DECOY else PasswordOwner.NONE
            match.main -> PasswordOwner.MAIN
            match.decoy -> PasswordOwner.DECOY
            else -> PasswordOwner.NONE
        }
    }

    // ============================================================================
    // PASSWORD CHANGE (Atomic with crash recovery)
    // ============================================================================

    /**
     * Changes the main password with atomic transaction safety.
     *
     * @return Pair<success, errorMessage>
     */
    fun changeMainPassword(oldPassword: String, newPassword: String): Pair<Boolean, String?> {
        if (DuressSession.isActive) return changePasswordInDuressSession(oldPassword, newPassword)
        val oldMatch = matchPasswordRecords(oldPassword)
        if (!oldMatch.main || oldMatch.decoy) return false to "Current password is incorrect"
        // The passwords must never collide: a shared vault password would make
        // login ambiguous and half-open both vaults, and a vault password equal
        // to the duress password could wipe the device on a legitimate unlock.
        val newMatch = matchPasswordRecords(newPassword)
        if (newMatch.decoy || newMatch.duress) {
            return false to PASSWORD_UNAVAILABLE
        }

        return try {
            if (changePasswordInternal(oldPassword, newPassword, isDecoy = false)) {
                true to null
            } else {
                false to "Password change failed — no data was modified"
            }
        } catch (e: Exception) {
            AppLog.e(TAG, e) { "Failed to change password: ${e.message}" }
            false to "Password change failed — no data was modified"
        }
    }

    /**
     * Changes the decoy password with atomic transaction safety.
     *
     * Only a main session offers this (#91). Refusing a new password that is
     * already in use answers whether it is the main or the duress password,
     * and accepting it would only move that answer to the next unlock, where
     * a guess that is the main password opens the main vault. A decoy session
     * could test guesses that way with no lockout and no wipe.
     *
     * @return Pair<success, errorMessage>
     */
    fun changeDecoyPassword(oldPassword: String, newPassword: String): Pair<Boolean, String?> {
        if (DuressSession.isActive) return changePasswordInDuressSession(oldPassword, newPassword)
        if (!matchPasswordRecords(oldPassword).decoy) return false to "Current password is incorrect"
        val newMatch = matchPasswordRecords(newPassword)
        if (newMatch.main || newMatch.duress) {
            return false to PASSWORD_UNAVAILABLE
        }

        return try {
            if (changePasswordInternal(oldPassword, newPassword, isDecoy = true)) {
                true to null
            } else {
                false to "Password change failed — no data was modified"
            }
        } catch (e: Exception) {
            AppLog.e(TAG, e) { "Failed to change password: ${e.message}" }
            false to "Password change failed — no data was modified"
        }
    }

    /**
     * Password change inside a duress session. No screen offers one, since a
     * duress session runs in decoy mode (see [changeDecoyPassword]); this
     * keeps any call off the disk. Nothing on disk is involved and
     * the in-memory wallet blobs stay under the random session key, so only
     * the RAM verifier is replaced; from then on prompts accept the new
     * password only. The response mirrors a real change so the fake session
     * behaves normally, and so does the work: the same two record checks as
     * [changeDecoyPassword], then the two derivations of
     * [changePasswordInternal], so it takes as long.
     */
    private fun changePasswordInDuressSession(oldPassword: String, newPassword: String): Pair<Boolean, String?> {
        val oldMatch = matchPasswordRecords(oldPassword)
        if (!DuressSession.acceptsAnyPassword && !oldMatch.decoy) {
            return false to "Current password is incorrect"
        }
        // A real change's collision check; there is nothing to collide with here
        matchPasswordRecords(newPassword)
        return try {
            // A real change derives the old key again before the new one
            KeyDerivation.pbkdf2(oldPassword, sessionKeyManager.generateSalt(), iterations).fill(0)
            val [record, masterKey] = createPasswordRecord(newPassword)
            masterKey.fill(0)
            DuressSession.decoyPrefs.edit { putString(KEY_DECOY_PASSWORD_HASH, record.toStorageString()) }
            DuressSession.passwordRecordStored()
            true to null
        } catch (e: Exception) {
            AppLog.e(TAG, e) { "Failed to change duress-session password: ${e.message}" }
            false to "Password change failed — no data was modified"
        }
    }

    /**
     * Internal implementation for atomic password change.
     *
     * Fully self-contained: the old vault key is re-derived from
     * [oldPassword] + the vault's stored salt rather than taken from the
     * ambient session. This makes the operation correct regardless of which
     * vault the current session belongs to (e.g. changing the decoy password
     * while logged into the main vault).
     *
     * The new password record and the vault under its new key go to disk in ONE
     * atomic commit, and with them the end of a fingerprint setup that still
     * holds the old password ([updateFingerprint]). If the app crashes before
     * that, all data remains in the old format and the old password still works.
     * The session then moves to the new key, but only if it belongs to the
     * vault being changed.
     */
    private fun changePasswordInternal(oldPassword: String, newPassword: String, isDecoy: Boolean): Boolean {
        val vault = Vault.of(isDecoy)
        val stored = readPasswordRecord(storageOf(vault), vault.recordName) ?: return false

        val oldMasterKey = KeyDerivation.pbkdf2(oldPassword, stored.salt, stored.iterations)
        try {
            if (!stored.matches(oldMasterKey)) return false
            val [record, newMasterKey] = createPasswordRecord(newPassword)
            try {
                val renewed = NewRecord(record, newMasterKey, samePassword = false)
                synchronized(VAULT_LOCK) {
                    if (!storage.edit { writeVault(vault, oldMasterKey, renewed) }) {
                        AppLog.e(TAG) { "Commit failed during password change" }
                        return false
                    }
                    // Changing the decoy password from a main session must NOT touch the main
                    // session key, and vice versa. Compared and replaced in one step, so a lock in
                    // between cannot reopen the session.
                    withVaultKey(oldMasterKey) { sessionKeyManager.rollSession(it, newMasterKey) }
                }
                AppLog.d(TAG) { "Password changed" }
                return true
            } finally {
                newMasterKey.fill(0)
            }
        } finally {
            oldMasterKey.fill(0)
        }
    }

    // ============================================================================
    // FINGERPRINT
    // ============================================================================

    /** What the tag of a duress slot is made of, besides the slot: its secret, while there is a duress password. */
    private fun duressTag(secret: String, ciphertext: String, hasPassword: Boolean): String =
        if (hasPassword) FingerprintSettings.tagOf(secret.toByteArray(), ciphertext) else FingerprintSettings.randomTag()

    /** Whether the stored fingerprint slot was set up for [vault], which [masterKey] is for. */
    private fun isSlotOf(vault: Vault, masterKey: ByteArray): Boolean {
        val slot = FingerprintSettings.read(storage.settings.all) ?: return false
        if (slot.plainTarget != null) return slot.plainTarget == vault.fingerprintTarget
        return withVaultKey(masterKey) { FingerprintSettings.tagOf(it, slot.ciphertext) } == slot.tag
    }

    /**
     * Whether what [slot] opens can go out of the settings at an unlock of [vault]. See
     * [FingerprintSettings] for why not sooner.
     */
    private fun canHideTarget(slot: FingerprintSlot, vault: Vault, byFingerprint: Boolean): Boolean = when {
        !slot.isCurrent || slot.plainTarget == null -> false
        slot.plainTarget == vault.fingerprintTarget -> byFingerprint
        else -> vault == Vault.MAIN && slot.plainTarget == BiometricPasswordManager.TARGET_DURESS
    }

    /**
     * Keeps the fingerprint setup in step with a [vault] being saved: a slot that opens it follows
     * it to its new key, or goes when the password it holds has changed. A target still in the
     * settings goes out of them if it can.
     *
     * An older release's slot can still wait in its own file, if moving it failed at this launch.
     * Without the target the next one couldn't move it ([takeOverFingerprintSlot]).
     */
    private fun StorageEdit.updateFingerprint(
        vault: Vault,
        entries: MutableMap<String, Any>,
        oldKey: ByteArray,
        newKey: ByteArray,
        samePassword: Boolean,
        byFingerprint: Boolean
    ) {
        val slot = FingerprintSettings.read(settings)
        if (slot == null) {
            val opensThis = FingerprintSettings.plainTarget(settings) == vault.fingerprintTarget
            when {
                !PreferenceFiles(context).exists(BiometricPasswordManager.PREFS_NAME) ->
                    FingerprintSettings.dropPlainTarget(settings)
                opensThis && !samePassword -> FingerprintSettings.remove(settings)
            }
            return
        }
        val opensThis = if (slot.plainTarget != null) {
            slot.plainTarget == vault.fingerprintTarget
        } else {
            slot.tag == FingerprintSettings.tagOf(oldKey, slot.ciphertext)
        }
        when {
            opensThis && !samePassword -> FingerprintSettings.remove(settings)
            opensThis && (slot.plainTarget == null || canHideTarget(slot, vault, byFingerprint)) ->
                FingerprintSettings.hideTarget(
                    settings, vault.fingerprintTarget, FingerprintSettings.tagOf(newKey, slot.ciphertext)
                )
            canHideTarget(slot, vault, byFingerprint) -> {
                // Its secret is only behind the fingerprint, so this slot's tag can never tell
                // whether there is a duress password
                entries[KEY_DURESS_SLOT] = slot.ciphertext
                entries.remove(KEY_DURESS_SLOT_SECRET)
                FingerprintSettings.hideTarget(
                    settings, BiometricPasswordManager.TARGET_DURESS, FingerprintSettings.randomTag()
                )
            }
        }
    }

    /**
     * What the fingerprint opens, as far as the open vault may know: the main vault knows every
     * target, a decoy session only whether it is its own. [BiometricPasswordManager.TARGET_NONE]
     * when there is no fingerprint setup, or not one to tell about.
     */
    fun fingerprintTarget(isDecoy: Boolean): String {
        val vault = Vault.of(isDecoy)
        val none = BiometricPasswordManager.TARGET_NONE
        val settings = storage.settings.all
        val slot = FingerprintSettings.read(settings)
        if (slot == null || settings[FingerprintSettings.KEY_ENABLED] != true) return none
        return try {
            when {
                sessionKeyManager.withMasterKey { isSlotOf(vault, it) } -> vault.fingerprintTarget
                isDecoy -> none
                slot.plainTarget != null -> slot.plainTarget
                openVault(isDecoy = false)[KEY_DURESS_SLOT] == slot.ciphertext -> BiometricPasswordManager.TARGET_DURESS
                else -> BiometricPasswordManager.TARGET_DECOY
            }
        } catch (e: IllegalStateException) {
            AppLog.w(TAG) { "Can't tell what the fingerprint opens: ${e.message}" }
            none
        }
    }

    /**
     * Sets up fingerprint unlock for [target] in place of any other. The slot, what tells the
     * vaults that it is theirs and the setting that turns it on are saved in one write.
     *
     * @param secret what the fingerprint gives: the vault's password, which the caller has
     *   checked, or a random one for the duress target
     * @param cipher from [BiometricPasswordManager.getEncryptCipher], authenticated by the user
     */
    fun enableFingerprint(target: String, secret: String, cipher: Cipher, isDecoy: Boolean): Boolean {
        val fingerprints = BiometricPasswordManager(context)
        val sealed = fingerprints.seal(secret, target, cipher) ?: return false
        if (!saveFingerprint(target, secret, sealed, isDecoy)) return false
        fingerprints.deleteUnusedKeys(FingerprintSettings.read(storage.settings.all))
        return true
    }

    internal fun saveFingerprint(target: String, secret: String, sealed: SealedSecret, isDecoy: Boolean): Boolean = try {
        if (isDecoy) {
            // The settings only, which in a duress session are on disk too, until it ends
            require(target == BiometricPasswordManager.TARGET_DECOY) { "A decoy session sets up its own vault only" }
            val tag = sessionKeyManager.withMasterKey { masterKey ->
                withVaultKey(masterKey) { FingerprintSettings.tagOf(it, sealed.ciphertext) }
            }
            storage.edit { FingerprintSettings.write(settings, sealed, target, tag) }
        } else {
            val decoyTag = if (target == BiometricPasswordManager.TARGET_DECOY) decoyTag(secret, sealed) else null
            changeWithVault(Vault.MAIN) { mainVault, key ->
                mainVault.remove(KEY_DURESS_SLOT)
                mainVault.remove(KEY_DURESS_SLOT_SECRET)
                val tag = when (target) {
                    BiometricPasswordManager.TARGET_DURESS -> {
                        mainVault[KEY_DURESS_SLOT] = sealed.ciphertext
                        mainVault[KEY_DURESS_SLOT_SECRET] = secret
                        duressTag(secret, sealed.ciphertext, mainVault[KEY_HAS_DURESS] == true)
                    }
                    else -> decoyTag ?: FingerprintSettings.tagOf(key, sealed.ciphertext)
                }
                FingerprintSettings.write(settings, sealed, target, tag)
            }
        }
    } catch (e: Exception) {
        AppLog.e(TAG, e) { "Failed to save the fingerprint setup: ${e.message}" }
        false
    }

    /** The tag of a slot for the decoy vault, whose key a main session only has from its [password]. */
    private fun decoyTag(password: String, sealed: SealedSecret): String {
        val record = checkNotNull(readPasswordRecord(storage.decoy, KEY_DECOY_PASSWORD_HASH)) { "No decoy password" }
        val masterKey = KeyDerivation.pbkdf2(password, record.salt, record.iterations)
        try {
            check(record.matches(masterKey)) { "Not the decoy password" }
            return withVaultKey(masterKey) { FingerprintSettings.tagOf(it, sealed.ciphertext) }
        } finally {
            masterKey.fill(0)
        }
    }

    /** Removes the fingerprint setup, whatever it opens, and its Keystore keys. */
    fun disableFingerprint() {
        storage.edit { FingerprintSettings.remove(settings) }
        BiometricPasswordManager(context).deleteAllKeys()
    }

    /**
     * Moves the fingerprint slot of releases up to 4.1.0 from its own file into the storage, and
     * deletes the Keystore keys that no slot needs any more. Run at startup, before any screen
     * reads the slot. Safe to stop anywhere and to repeat: the old file goes last. Until it is
     * gone, the slot counts as waiting to be moved ([updateFingerprint]).
     *
     * @throws java.io.IOException when the old file can't be read now
     */
    fun takeOverFingerprintSlot() {
        val files = PreferenceFiles(context)
        if (!files.exists(BiometricPasswordManager.PREFS_NAME)) return
        val oldFile = try {
            files.read(BiometricPasswordManager.PREFS_NAME)
        } catch (e: DamagedFileException) {
            AppLog.w(TAG) { "The old fingerprint setup is lost: ${e.message}" }
            emptyMap<String, Any>()
        }
        if (!storage.edit { FingerprintSettings.takeOver(oldFile, settings) }) return
        BiometricPasswordManager(context).deleteUnusedKeys(FingerprintSettings.read(storage.settings.all))
        files.delete(BiometricPasswordManager.PREFS_NAME)
    }

    // ============================================================================
    // SETTINGS OF A VAULT
    // ============================================================================

    /** Whether the vault's only wallet opens by itself after an unlock. */
    fun opensSingleWallet(isDecoy: Boolean): Boolean = try {
        openVault(isDecoy).let { it[KEY_AUTO_OPEN] ?: storage.settings.all[Vault.of(isDecoy).oldAutoOpenSetting] } == true
    } catch (e: IllegalStateException) {
        AppLog.w(TAG) { "Can't read a setting of the vault: ${e.message}" }
        false
    }

    fun setOpensSingleWallet(enabled: Boolean, isDecoy: Boolean): Boolean = try {
        changeVault(isDecoy) { it[KEY_AUTO_OPEN] = enabled }
    } catch (e: Exception) {
        AppLog.e(TAG, e) { "Failed to save a setting of the vault: ${e.message}" }
        false
    }

    // ============================================================================
    // WALLET METADATA (JSON in the vault)
    // ============================================================================

    /**
     * Saves wallet metadata.
     * Stored as plain JSON - its vault is encrypted as a whole.
     */
    fun saveWalletMetadata(metadata: WalletMetadata, isDecoy: Boolean): Boolean {
        return try {
            val saved = changeVault(isDecoy) { it.putWallet(metadata) }
            if (saved) AppLog.d(TAG) { "Saved wallet metadata" }
            saved
        } catch (e: Exception) {
            AppLog.e(TAG, e) { "Failed to save metadata: ${e.message}" }
            false
        }
    }

    /**
     * Saves a wallet that wasn't there before, last in the display order, along
     * with [key] if its key is a new one or changes with it. All in one write: a
     * lock can come at any moment, and must not leave a key without its wallet.
     */
    fun saveNewWallet(metadata: WalletMetadata, key: WalletKeys?, isDecoy: Boolean): Boolean {
        return try {
            val saved = changeWithVault(Vault.of(isDecoy)) { entries, vaultKey ->
                if (key != null) entries.putKey(key, vaultKey)
                entries.putWallet(metadata)
                entries[KEY_WALLET_ORDER] = JSONArray(orderIn(entries).orEmpty() + metadata.id).toString()
            }
            if (saved) AppLog.d(TAG) { "Saved a new wallet" }
            saved
        } catch (e: Exception) {
            AppLog.e(TAG, e) { "Failed to save a new wallet: ${e.message}" }
            false
        }
    }

    private fun MutableMap<String, Any>.putWallet(metadata: WalletMetadata) {
        this["$PREFIX_WALLET_META${metadata.id}"] = metadata.toJson()
        this[KEY_WALLET_IDS] = idsIn(this, KEY_WALLET_IDS) + metadata.id
    }

    /** The list of ids stored in [entries] as [name]. */
    private fun idsIn(entries: Map<String, Any>, name: String): Set<String> =
        (entries[name] as? Set<*>)?.filterIsInstance<String>()?.toSet().orEmpty()

    /**
     * Loads wallet metadata by ID.
     * Automatically migrates old format to new format and persists the change.
     */
    fun loadWalletMetadata(walletId: String, isDecoy: Boolean): WalletMetadata? {
        return try {
            val json = openVault(isDecoy)["$PREFIX_WALLET_META$walletId"] as? String ?: return null
            val metadata = WalletMetadata.fromJson(json)

            // Auto-migrate: if old format (has savePassphraseLocally), re-save in new format
            if (json.contains("\"savePassphraseLocally\"")) {
                saveWalletMetadata(metadata, isDecoy)
                AppLog.d(TAG) { "Migrated a wallet record to new metadata format" }
            }

            metadata
        } catch (e: Exception) {
            AppLog.e(TAG, e) { "Failed to load metadata: ${e.message}" }
            null
        }
    }

    /**
     * Loads all wallet metadata, respecting saved order.
     *
     * @throws IllegalStateException when the vault can't be read ([openVault])
     */
    fun loadAllWalletMetadata(isDecoy: Boolean): List<WalletMetadata> {
        val entries = openVault(isDecoy)
        val metadataMap = walletsIn(entries).associateBy { it.id }

        // Respect saved order
        val savedOrder = orderIn(entries)
        return if (savedOrder != null) {
            val ordered = savedOrder.mapNotNull { metadataMap[it] }.toMutableList()
            // Add any not in order
            metadataMap.values.filter { it !in ordered }.forEach { ordered.add(it) }
            ordered
        } else {
            metadataMap.values.sortedBy { it.createdAt }
        }
    }

    /** The wallets listed in [entries], without any that can't be read. */
    private fun walletsIn(entries: Map<String, Any>): List<WalletMetadata> =
        idsIn(entries, KEY_WALLET_IDS).mapNotNull { id ->
            try {
                (entries["$PREFIX_WALLET_META$id"] as? String)?.let { WalletMetadata.fromJson(it) }
            } catch (e: Exception) {
                AppLog.e(TAG) { "Failed to load metadata: ${e.message}" }
                null
            }
        }

    /**
     * Updates wallet metadata (for rename operations).
     */
    fun updateWalletMetadata(metadata: WalletMetadata, isDecoy: Boolean): Boolean {
        return saveWalletMetadata(metadata, isDecoy)
    }

    // ============================================================================
    // WALLET SECRETS (DEPRECATED - Only for migration from old versions)
    // All new code should use WalletKeys instead.
    // These methods are kept only for the one-time migration (migrateWalletSecretsToKeys).
    // ============================================================================

    /**
     * @deprecated Use WalletKeys instead. This is only for migration support.
     */
    @Suppress("DEPRECATION")
    @Deprecated("Use WalletKeys instead - kept for migration only")
    fun saveWalletSecrets(walletId: String, secrets: WalletSecrets, isDecoy: Boolean): Boolean {
        var plaintext: ByteArray? = null
        return try {
            plaintext = secrets.toJson().toByteArray()
            val saved = changeWithVault(Vault.of(isDecoy)) { entries, key ->
                entries["$PREFIX_WALLET_SECRETS$walletId"] = encodeBase64(KeyDerivation.encryptAesGcm(plaintext, key))
            }
            if (saved) AppLog.d(TAG) { "Saved wallet secrets" }
            saved
        } catch (e: Exception) {
            AppLog.e(TAG, e) { "Failed to save secrets: ${e.message}" }
            false
        } finally {
            plaintext?.fill(0)  // Wipe sensitive plaintext from memory
        }
    }

    /**
     * Loads wallet secrets, decrypting with the session key.
     * Automatically migrates old format (passphrase) to new format (bip39Seed) and persists.
     * [expectedFingerprint], the wallet's, picks the passphrase rule the old format needs.
     *
     * @deprecated Use WalletKeys instead. This is only for migration support.
     */
    @Suppress("DEPRECATION")
    @Deprecated("Use WalletKeys instead - kept for migration only")
    fun loadWalletSecrets(walletId: String, isDecoy: Boolean, expectedFingerprint: String? = null): WalletSecrets? {
        return try {
            val decrypted = readVault(isDecoy) { entries, vaultKey ->
                (entries["$PREFIX_WALLET_SECRETS$walletId"] as? String)
                    ?.let { KeyDerivation.decryptAesGcm(decodeBase64(it), vaultKey) }
            } ?: return null
            val json = String(decrypted)
            val secrets = WalletSecrets.fromJson(json, expectedFingerprint)

            // Auto-migrate: if old format (has passphrase, no bip39Seed), re-save in new format
            val isOldFormat = json.contains("\"passphrase\"") && !json.contains("\"bip39Seed\"")
            if (isOldFormat) {
                saveWalletSecrets(walletId, secrets, isDecoy)
                AppLog.d(TAG) { "Migrated a wallet record to new secrets format" }
            }

            secrets
        } catch (e: Exception) {
            AppLog.e(TAG, e) { "Failed to load secrets: ${e.message}" }
            null
        }
    }

    /**
     * Deletes wallet secrets from storage.
     * Called after successful migration to WalletKeys to remove redundant data.
     */
    private fun deleteWalletSecrets(walletId: String, isDecoy: Boolean) {
        if (changeVault(isDecoy) { it.remove("$PREFIX_WALLET_SECRETS$walletId") }) {
            AppLog.d(TAG) { "Deleted old wallet secrets" }
        }
    }

    // ============================================================================
    // WALLET KEYS (Centralized Key Store - Encrypted with Session Key)
    // ============================================================================

    /**
     * Saves a wallet key to the key store. Returns false when that failed, also because the
     * session has ended: a lock can come at any time.
     */
    fun saveWalletKey(key: WalletKeys, isDecoy: Boolean): Boolean {
        return try {
            val saved = changeWithVault(Vault.of(isDecoy)) { entries, vaultKey -> entries.putKey(key, vaultKey) }
            if (saved) AppLog.d(TAG) { "Saved wallet key" }
            saved
        } catch (e: Exception) {
            AppLog.e(TAG, e) { "Failed to save wallet key: ${e.message}" }
            false
        }
    }

    private fun MutableMap<String, Any>.putKey(key: WalletKeys, vaultKey: ByteArray) {
        val plaintext = key.toJson().toByteArray()
        try {
            this["$PREFIX_WALLET_KEY${key.keyId}"] = encodeBase64(KeyDerivation.encryptAesGcm(plaintext, vaultKey))
        } finally {
            plaintext.fill(0)  // Wipe sensitive plaintext from memory
        }
        this[KEY_KEY_IDS] = idsIn(this, KEY_KEY_IDS) + key.keyId
    }

    /**
     * Loads a wallet key by ID.
     *
     * @throws IllegalStateException when the vault can't be read ([openVault])
     */
    fun loadWalletKey(keyId: String, isDecoy: Boolean): WalletKeys? =
        readVault(isDecoy) { entries, vaultKey -> keyIn(entries, keyId, vaultKey) }

    private fun keyIn(entries: Map<String, Any>, keyId: String, vaultKey: ByteArray): WalletKeys? {
        return try {
            val encoded = entries["$PREFIX_WALLET_KEY$keyId"] as? String ?: return null
            val decrypted = KeyDerivation.decryptAesGcm(decodeBase64(encoded), vaultKey)
            val json = String(decrypted)
            decrypted.fill(0)
            WalletKeys.fromJson(json)
        } catch (e: Exception) {
            AppLog.e(TAG, e) { "Failed to load wallet key: ${e.message}" }
            null
        }
    }

    /**
     * Loads all wallet keys.
     *
     * @throws IllegalStateException when the vault can't be read ([openVault])
     */
    fun loadAllWalletKeys(isDecoy: Boolean): List<WalletKeys> = readVault(isDecoy) { entries, vaultKey ->
        idsIn(entries, KEY_KEY_IDS).mapNotNull { keyIn(entries, it, vaultKey) }
    }

    /**
     * Deletes a wallet key (only if no wallets reference it).
     * @return true if deleted, false if still referenced or error
     */
    fun deleteWalletKey(keyId: String, isDecoy: Boolean): Boolean = deleteWalletKey(keyId, emptySet(), emptyList(), isDecoy)

    /**
     * Deletes a wallet key along with what depends on it, in one write: the wallets listed in
     * [deletedWallets] go too, and the [changedWallets], which no longer use it, are saved.
     * @return true if deleted, false if another wallet still references it or on error
     */
    fun deleteWalletKey(
        keyId: String,
        deletedWallets: Set<String>,
        changedWallets: List<WalletMetadata>,
        isDecoy: Boolean
    ): Boolean {
        return try {
            val deleted = changeVault(isDecoy) { entries ->
                deletedWallets.forEach { entries.removeWallet(it) }
                changedWallets.forEach { entries.putWallet(it) }
                val references = walletsIn(entries).count { keyId in it.keyIds }
                check(references == 0) { "Cannot delete key: still referenced by $references wallet(s)" }
                entries.removeKey(keyId)
            }
            if (deleted) AppLog.d(TAG) { "Deleted wallet key" }
            deleted
        } catch (e: Exception) {
            AppLog.e(TAG, e) { "Failed to delete wallet key: ${e.message}" }
            false
        }
    }

    private fun MutableMap<String, Any>.removeKey(keyId: String) {
        remove("$PREFIX_WALLET_KEY$keyId")
        this[KEY_KEY_IDS] = idsIn(this, KEY_KEY_IDS) - keyId
    }

    /**
     * Generates the next key label ("Key 1", "Key 2", etc.)
     */
    fun getNextKeyLabel(isDecoy: Boolean): String {
        val existingKeys = loadAllWalletKeys(isDecoy)
        val existingNumbers = existingKeys.mapNotNull { key ->
            val match = Regex("^Key (\\d+)$").find(key.label)
            match?.groupValues?.get(1)?.toIntOrNull()
        }.toSet()

        var nextNumber = 1
        while (nextNumber in existingNumbers) {
            nextNumber++
        }
        return "Key $nextNumber"
    }

    /**
     * Refreshes key bindings for all multisig wallets based on current local keys.
     *
     * Call this after importing a new wallet/key to ensure multisig wallets
     * discover any newly available signing keys.
     *
     * For each multisig wallet:
     * 1. Scans all local keys for fingerprint matches with cosigners: a cosigner keeps the key it
     *    is bound to, and takes another only if [proves] says the key is that cosigner
     * 2. Updates keyIds list with matching key IDs
     * 3. Updates cosigner.isLocal and cosigner.keyId flags
     * 4. Persists changes only if bindings actually changed
     *
     * @param isDecoy Whether to refresh in decoy mode
     * @param allKeys The vault's saved keys
     * @param proves Whether a key with a cosigner's fingerprint gives the xpub the setup lists for it
     * @return Number of multisig wallets that were updated
     */
    fun refreshMultisigKeyBindings(
        isDecoy: Boolean,
        allKeys: List<WalletKeys>,
        proves: (WalletKeys, CosignerInfo) -> Boolean
    ): Int {
        val allMetadata = loadAllWalletMetadata(isDecoy)
        var updatedCount = 0

        for (metadata in allMetadata) {
            if (!metadata.isMultisig || metadata.multisigConfig == null) continue

            val config = metadata.multisigConfig
            val newKeyIds = mutableListOf<String>()

            // Map each cosigner to check for local key matches
            val updatedCosigners = config.cosigners.map { cosigner ->
                val sameFingerprint = allKeys.filter {
                    it.fingerprint.equals(cosigner.fingerprint, ignoreCase = true)
                }
                val matchingKey = sameFingerprint.find { it.keyId == cosigner.keyId }
                    ?: sameFingerprint.find { proves(it, cosigner) }
                if (matchingKey != null) {
                    newKeyIds.add(matchingKey.keyId)
                    cosigner.copy(isLocal = true, keyId = matchingKey.keyId)
                } else {
                    cosigner.copy(isLocal = false, keyId = null)
                }
            }

            // Only update if bindings changed
            if (newKeyIds.toSet() != metadata.keyIds.toSet()) {
                val updatedConfig = config.copy(
                    cosigners = updatedCosigners,
                    localKeyFingerprints = allKeys
                        .filter { key -> newKeyIds.contains(key.keyId) }
                        .map { it.fingerprint.lowercase() }
                )
                val updatedMetadata = metadata.copy(
                    keyIds = newKeyIds,
                    multisigConfig = updatedConfig
                )
                saveWalletMetadata(updatedMetadata, isDecoy)
                updatedCount++
                AppLog.d(TAG) { "Refreshed multisig wallet: ${metadata.keyIds.size} -> ${newKeyIds.size} local key(s)" }
            }
        }

        if (updatedCount > 0) {
            AppLog.d(TAG) { "Refreshed $updatedCount multisig wallet(s) with updated key bindings" }
        }
        return updatedCount
    }

    // ============================================================================
    // WALLET INDEX & ORDER
    // ============================================================================

    /** @throws IllegalStateException when the vault can't be read ([openVault]) */
    fun getWalletIds(isDecoy: Boolean): Set<String> = idsIn(openVault(isDecoy), KEY_WALLET_IDS)

    fun saveWalletOrder(orderedIds: List<String>, isDecoy: Boolean): Boolean {
        return try {
            changeVault(isDecoy) { it[KEY_WALLET_ORDER] = JSONArray(orderedIds).toString() }
        } catch (e: Exception) {
            AppLog.e(TAG, e) { "Failed to save wallet order: ${e.message}" }
            false
        }
    }

    /** @throws IllegalStateException when the vault can't be read ([openVault]) */
    fun loadWalletOrder(isDecoy: Boolean): List<String>? = orderIn(openVault(isDecoy))

    private fun orderIn(entries: Map<String, Any>): List<String>? {
        return try {
            val json = entries[KEY_WALLET_ORDER] as? String ?: return null
            val array = JSONArray(json)
            (0 until array.length()).map { array.getString(it) }
        } catch (e: Exception) {
            AppLog.e(TAG, e) { "Failed to load wallet order: ${e.message}" }
            null
        }
    }

    // ============================================================================
    // WALLET DELETION
    // ============================================================================

    /**
     * Deletes a wallet, and the keys that no other wallet uses. One write, so that a lock
     * can't come in between and leave the seed of a deleted wallet behind.
     */
    fun deleteWallet(walletId: String, isDecoy: Boolean): Boolean {
        return try {
            val deleted = changeVault(isDecoy) { entries ->
                val keyIds = walletsIn(entries).find { it.id == walletId }?.keyIds.orEmpty()
                entries.removeWallet(walletId)
                val remaining = walletsIn(entries)
                // One that can't be read might use a key too. Then all of them stay
                val allReadable = remaining.size == idsIn(entries, KEY_WALLET_IDS).size
                keyIds.filter { keyId -> allReadable && remaining.none { keyId in it.keyIds } }
                    .forEach { entries.removeKey(it) }
            }
            if (deleted) AppLog.d(TAG) { "Deleted wallet" }
            deleted
        } catch (e: Exception) {
            AppLog.e(TAG, e) { "Failed to delete wallet: ${e.message}" }
            false
        }
    }

    /** Removes a wallet (metadata, secrets, and its place in the index and the order). */
    private fun MutableMap<String, Any>.removeWallet(walletId: String) {
        remove("$PREFIX_WALLET_META$walletId")
        remove("$PREFIX_WALLET_SECRETS$walletId")
        this[KEY_WALLET_IDS] = idsIn(this, KEY_WALLET_IDS) - walletId
        orderIn(this)?.let { this[KEY_WALLET_ORDER] = JSONArray(it - walletId).toString() }
    }

    // ============================================================================
    // MIGRATION (One-time, silent, after login)
    // ============================================================================

    /**
     * Runs migration if needed. Call after login to ensure data is in new format.
     * Migration is idempotent - safe to call multiple times.
     *
     * Releases up to 4.1.0 marked the vault migrated even when a wallet had been
     * skipped, which left that wallet without a key and never tried again. So a
     * wallet still holding old secrets is migrated whatever the version says, and
     * the vault is marked only once none is left.
     *
     * @return true when no wallet is left to migrate
     */
    fun runMigrationIfNeeded(isDecoy: Boolean): Boolean {
        return try {
            val entries = openVault(isDecoy)
            val currentVersion = entries[KEY_MIGRATION_VERSION] as? Int ?: 1
            if (currentVersion >= CURRENT_MIGRATION_VERSION && !hasUnmigratedSecrets(entries)) {
                return true  // Already migrated
            }

            // v1 -> v2: WalletSecrets to WalletKeys migration
            AppLog.d(TAG) { "Starting migration from v$currentVersion to v$CURRENT_MIGRATION_VERSION" }
            migrateWalletSecretsToKeys(isDecoy)

            if (hasUnmigratedSecrets(openVault(isDecoy))) {
                AppLog.w(TAG) { "Some wallets were not migrated - trying again at the next login" }
                return false
            }

            // Update version
            val marked = currentVersion >= CURRENT_MIGRATION_VERSION ||
                changeVault(isDecoy) { it[KEY_MIGRATION_VERSION] = CURRENT_MIGRATION_VERSION }
            if (marked) AppLog.d(TAG) { "Migration complete to v$CURRENT_MIGRATION_VERSION" }
            marked
        } catch (e: Exception) {
            // A lock can come at any moment too
            AppLog.e(TAG, e) { "Migration failed: ${e.message}" }
            false
        }
    }

    /** Whether a listed wallet still holds its seed in the format of releases before 3.5.0. */
    private fun hasUnmigratedSecrets(entries: Map<String, Any>): Boolean =
        idsIn(entries, KEY_WALLET_IDS).any { "$PREFIX_WALLET_SECRETS$it" in entries }

    /**
     * Migrates WalletSecrets to WalletKeys format.
     *
     * SAFETY GUARANTEES:
     * - WalletSecrets is NEVER deleted until WalletKeys is verified readable
     * - Each step is verified before proceeding
     * - Partial migrations are cleaned up on subsequent runs
     * - Idempotent: safe to run multiple times
     *
     * For each wallet with WalletSecrets:
     * 1. Check if a WalletKey with same fingerprint already exists (deduplication)
     * 2. If not, create a new WalletKey with auto-generated label
     * 3. VERIFY WalletKeys can be loaded back (critical safety check)
     * 4. Update WalletMetadata with keyIds reference
     * 5. VERIFY metadata has keyIds
     * 6. Only then delete old WalletSecrets
     */
    @Suppress("DEPRECATION")
    private fun migrateWalletSecretsToKeys(isDecoy: Boolean) {
        val walletIds = getWalletIds(isDecoy)
        val fingerprintToKeyId = mutableMapOf<String, String>()
        var migratedCount = 0
        var cleanedUpCount = 0

        AppLog.d(TAG) { "Migrating ${walletIds.size} wallets from WalletSecrets to WalletKeys" }

        for (walletId in walletIds) {
            try {
                val metadata = loadWalletMetadata(walletId, isDecoy) ?: continue

                // Skip multisig wallets (they don't have WalletSecrets)
                if (metadata.isMultisig) {
                    AppLog.d(TAG) { "Wallet is multisig, skipping secrets migration" }
                    continue
                }

                // Check if already migrated (has keyIds)
                if (metadata.keyIds.isNotEmpty()) {
                    // Already migrated - but check if old secrets still exist (from crashed migration)
                    if ("$PREFIX_WALLET_SECRETS$walletId" in openVault(isDecoy)) {
                        // Verify the WalletKey exists and is readable before deleting secrets
                        val keyId = metadata.keyIds.first()
                        val verifyKey = loadWalletKey(keyId, isDecoy)
                        if (verifyKey != null) {
                            deleteWalletSecrets(walletId, isDecoy)
                            cleanedUpCount++
                            AppLog.d(TAG) { "Cleaned up leftover secrets for already-migrated wallet" }
                        } else {
                            AppLog.w(TAG) { "Wallet has keyIds but key not found - keeping secrets as backup" }
                        }
                    }
                    continue
                }

                // Load old WalletSecrets. A passphrase stored in the oldest format is hashed under
                // the rule that gives this wallet's fingerprint (#111)
                val secrets = loadWalletSecrets(walletId, isDecoy, metadata.masterFingerprint)
                if (secrets == null) {
                    AppLog.w(TAG) { "No secrets found, skipping" }
                    continue
                }

                // Use metadata fingerprint
                val fingerprint = metadata.masterFingerprint.lowercase()

                // Check if we already have a key with this fingerprint (deduplication): one made
                // in this run, or one the vault already holds for exactly this seed, as when a
                // wallet skipped by an earlier run is tried again
                val existingKeyId = fingerprintToKeyId[fingerprint]
                    ?: loadAllWalletKeys(isDecoy).find {
                        it.fingerprint.equals(fingerprint, ignoreCase = true) &&
                            it.mnemonic == secrets.mnemonic && it.bip39Seed == secrets.bip39Seed
                    }?.keyId
                val keyId: String

                if (existingKeyId != null) {
                    // Reuse existing key - but verify it exists
                    val verifyKey = loadWalletKey(existingKeyId, isDecoy)
                    if (verifyKey == null) {
                        AppLog.e(TAG) { "Cached keyId not found, skipping wallet" }
                        continue
                    }
                    // This wallet opens straight from the stored seed. If the key holds another
                    // seed for the same mnemonic (the base seed of a wallet that asks for its
                    // passphrase), it takes this wallet's full one; that wallet still asks
                    if (!metadata.hasPassphrase && verifyKey.mnemonic == secrets.mnemonic &&
                        verifyKey.bip39Seed != secrets.bip39Seed
                    ) {
                        val upgraded = saveWalletKey(verifyKey.copy(bip39Seed = secrets.bip39Seed), isDecoy) &&
                            loadWalletKey(existingKeyId, isDecoy)?.bip39Seed == secrets.bip39Seed
                        if (!upgraded) {
                            AppLog.e(TAG) { "Failed to store the full seed in the shared key - secrets preserved" }
                            continue
                        }
                    }
                    keyId = existingKeyId
                    AppLog.d(TAG) { "Reusing existing key" }
                } else {
                    // Create new WalletKey
                    keyId = UUID.randomUUID().toString()
                    val walletKeys = WalletKeys(
                        keyId = keyId,
                        mnemonic = secrets.mnemonic,
                        bip39Seed = secrets.bip39Seed,
                        fingerprint = fingerprint,
                        label = getNextKeyLabel(isDecoy)
                    )

                    // Step 1: Save the new WalletKey
                    if (!saveWalletKey(walletKeys, isDecoy)) {
                        AppLog.e(TAG) { "Failed to save wallet key - secrets preserved" }
                        continue
                    }

                    // Step 2: CRITICAL - Verify we can read it back before proceeding
                    val verifyKey = loadWalletKey(keyId, isDecoy)
                    if (verifyKey == null) {
                        AppLog.e(TAG) { "CRITICAL: Saved key but cannot load it back - secrets preserved" }
                        continue
                    }
                    if (verifyKey.mnemonic != secrets.mnemonic || verifyKey.bip39Seed != secrets.bip39Seed) {
                        AppLog.e(TAG) { "CRITICAL: Key data mismatch after save - secrets preserved" }
                        continue
                    }

                    fingerprintToKeyId[fingerprint] = keyId
                    AppLog.d(TAG) { "Created and verified new key" }
                }

                // Step 3: Update metadata with keyIds
                val updatedMetadata = metadata.copy(keyIds = listOf(keyId))
                if (!saveWalletMetadata(updatedMetadata, isDecoy)) {
                    AppLog.e(TAG) { "Failed to update metadata - secrets preserved" }
                    continue
                }

                // Step 4: Verify metadata was updated correctly
                val verifyMetadata = loadWalletMetadata(walletId, isDecoy)
                if (verifyMetadata?.keyIds?.firstOrNull() != keyId) {
                    AppLog.e(TAG) { "Metadata verification failed - secrets preserved" }
                    continue
                }

                // Step 5: ALL VERIFIED - Safe to delete old WalletSecrets
                deleteWalletSecrets(walletId, isDecoy)
                migratedCount++
                AppLog.d(TAG) { "Successfully migrated wallet" }

            } catch (e: Exception) {
                // Any exception = keep secrets, skip this wallet
                AppLog.e(TAG, e) { "Error migrating wallet (secrets preserved): ${e.message}" }
            }
        }

        AppLog.d(TAG) { "Migration complete: $migratedCount wallets migrated, ${fingerprintToKeyId.size} unique keys, $cleanedUpCount leftover secrets cleaned" }
    }

    /**
     * Clears the session key cache. Call on logout.
     *
     * Also ends any duress session, dropping its RAM-only stores, before the
     * session flag flips: observers reacting to the lock then see an
     * unprovisioned app and route to setup rather than unlock.
     */
    fun clearSession() {
        DuressSession.end()
        sessionKeyManager.clearSession()
    }

    // ============================================================================
    // DURESS SESSION
    // ============================================================================

    /**
     * Destroys all persistent data and opens the fake session shown after a
     * duress unlock. See [DuressSession] for what the session holds.
     *
     * The duress password's verifier (when one exists) is carried into the
     * RAM "decoy" record before the wipe so in-session prompts keep accepting
     * the password the attacker just watched being typed. The session key is
     * random: nothing on disk was ever encrypted under it and it dies with
     * the session. The caller opens the session in decoy mode and creates the
     * throwaway wallet.
     *
     * @param fingerprintSecret what the duress fingerprint gave, or null when
     *   the duress password was typed
     */
    fun enterDuressSession(fingerprintSecret: String? = null) {
        val duressRecord = storage.main.getString(KEY_DURESS_PASSWORD_HASH, null)
            ?.takeIf { fingerprintSecret == null || isDuressPasswordSet(fingerprintSecret) }

        wipeAllData()
        // Read after the wipe, which clears the session itself. So a lock
        // while the duress password was checked does not stop the fake
        // session: it holds nothing of the destroyed vault.
        val generation = sessionKeyManager.currentGeneration()

        DuressSession.start(acceptAnyPassword = duressRecord == null)
        if (duressRecord != null) {
            DuressSession.decoyPrefs.edit { putString(KEY_DECOY_PASSWORD_HASH, duressRecord) }
        }

        val sessionKey = ByteArray(32)
        SecureRandom().nextBytes(sessionKey)
        try {
            sessionKeyManager.initializeSessionWithMasterKey(sessionKey, generation)
        } finally {
            sessionKey.fill(0)
        }
        AppLog.w(TAG) { "Duress session started" }
    }

    /**
     * Whether the duress record belongs to a password, as far as the duress fingerprint can tell:
     * the record is always there, and which ones are real is in the main vault, which nothing can
     * open at that point. If the slot can't tell, the answer is no, and the fake session then
     * takes any password.
     */
    private fun isDuressPasswordSet(fingerprintSecret: String): Boolean {
        // Only the sealing of the main vault fills up unused records
        if (!storage.main.contains(KEY_VAULT)) return true
        val slot = FingerprintSettings.read(storage.settings.all) ?: return false
        return slot.tag == duressTag(fingerprintSecret, slot.ciphertext, hasPassword = true)
    }

    /**
     * Safety net, run at startup and whenever a session ends. With no main
     * password stored nothing else can be legitimate: decoy and duress
     * passwords are only ever set from a provisioned main vault. Anything
     * found is residue, either of a wipe cut short by a process kill or of a
     * duress session's disk writes (settings toggles, biometric material), and
     * is destroyed before setup can run. A genuinely fresh install has no
     * residue and is left untouched.
     *
     * @return true if a wipe ran
     * @throws StorageUnavailableException when the storage can't be opened. That
     *   is not the same as no password, and wipes nothing.
     */
    fun wipeResidueIfUnprovisioned(): Boolean {
        storage.open()
        if (!storage.wipeInterrupted) {
            if (hasMainPassword()) return false
            val hasResidue = storage.hasData() || PLAIN_FILES.any { name ->
                context.getSharedPreferences(name, Context.MODE_PRIVATE).all.isNotEmpty()
            }
            if (!hasResidue) return false
        }

        AppLog.w(TAG) { "No main password but residual data found - wiping" }
        wipeAllData()
        return true
    }

    /**
     * Gets the current number of failed login attempts.
     */
    fun getFailedAttemptCount(): Int {
        return loginAttemptManager.getFailedAttemptCount()
    }

    /**
     * Completely wipes all app data - both main and decoy wallets, passwords,
     * preferences and lockout state - and deletes the backing files so the
     * app's data directory looks like a fresh install on the next launch.
     * Triggered by the "wipe on failed login" feature and by the duress password.
     *
     * WARNING: This is irreversible! All wallet data will be permanently deleted.
     *
     * [AppStorage.wipe] destroys the vaults and settings, with the Keystore
     * keys they need, and then this clears the rest: the fingerprint setup and
     * its Keystore keys, the login attempts, and every file in the app's data
     * directories. A wipe cut short, or with a part that failed, is finished
     * at the next launch ([wipeResidueIfUnprovisioned]).
     */
    fun wipeAllData() {
        AppLog.w(TAG) { "SECURITY WIPE: Wiping all application data" }
        // Any fake session is over too; its RAM stores go with it
        DuressSession.end()
        try {
            storage.wipe(::wipeOtherData)
            AppLog.w(TAG) { "SECURITY WIPE: Complete - all data has been permanently deleted" }
        } catch (e: Exception) {
            AppLog.e(TAG, e) { "Security wipe incomplete: ${e.message}" }
        } finally {
            sessionKeyManager.clearSession()
        }
    }

    /** Clears what is kept outside [AppStorage]. Does all of it, then reports the first failure. */
    private fun wipeOtherData() {
        val parts = listOf(
            // Through the live instances, so that memory and disk agree
            { check(clearOldFingerprintFile()) },
            { loginAttemptManager.resetAttempts() },
            // The encrypted password is gone, so its key must not linger
            { check(BiometricPasswordManager(context).deleteAllKeys()) },
            { check(deleteDataFiles()) }
        )
        val failures = parts.mapNotNull { part -> runCatching(part).exceptionOrNull() }
        failures.firstOrNull()?.let { throw it }
    }

    @SuppressLint("UseKtx") // the KTX edit {} drops commit()'s result
    private fun clearOldFingerprintFile(): Boolean =
        context.getSharedPreferences(BiometricPasswordManager.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()

    /**
     * Deletes everything inside the app's private data directories: every
     * shared-preferences file (including SharedPreferences' `.bak` backups)
     * plus the files, cache and no-backup directories, all but the marker of
     * the wipe under way. The directories themselves are kept; Android
     * recreates their contents on demand.
     *
     * The preference files are deleted directly rather than via
     * Context.deleteSharedPreferences, because that call evicts Android's
     * process-wide cached instance: a manager created afterwards would get a
     * second, independent in-memory copy of the same file, and the two copies'
     * writes would silently clobber each other.
     *
     * @return whether all of it is gone
     */
    private fun deleteDataFiles(): Boolean {
        val directories = listOf(
            File(context.dataDir, "shared_prefs"),
            context.filesDir,
            context.cacheDir,
            context.noBackupFilesDir
        )
        var allGone = true
        for (dir in directories) {
            val entries = dir.listFiles().orEmpty().filter { it.name != StorageFile.WIPE_MARKER }
            val deleted = entries.count { it.deleteRecursively() }
            AppLog.d(TAG) { "Deleted $deleted/${entries.size} entries under ${dir.name}" }
            if (deleted < entries.size) allGone = false
        }
        return allGone
    }
}
