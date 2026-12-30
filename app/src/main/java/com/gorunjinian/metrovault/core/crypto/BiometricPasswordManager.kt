package com.gorunjinian.metrovault.core.crypto

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import android.util.Base64
import com.gorunjinian.metrovault.core.logging.AppLog
import com.gorunjinian.metrovault.core.storage.AppStorage

/**
 * Seals and opens the secret a fingerprint stands in for, with a Keystore key
 * that only works right after a fingerprint.
 *
 * Targets are [TARGET_MAIN], [TARGET_DECOY] and [TARGET_DURESS]. There is one
 * slot, so only one is active at a time. The duress target stores a random
 * token rather than a password: the unlock screen treats a successful
 * decrypt of that slot as the trigger for the duress wipe, so the on-screen
 * flow is indistinguishable from a real unlock.
 *
 * The slot itself is part of the settings ([FingerprintSettings]).
 * SecureStorage writes and removes it, since that takes the open vault.
 */
class BiometricPasswordManager(context: Context) {

    companion object {
        private const val TAG = "BiometricPasswordManager"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION =
            "${KeyProperties.KEY_ALGORITHM_AES}/${KeyProperties.BLOCK_MODE_GCM}/${KeyProperties.ENCRYPTION_PADDING_NONE}"

        /** The file that held the slot in releases up to 4.1.0. */
        internal const val PREFS_NAME = "biometric_prefs"

        const val TARGET_MAIN = "main"
        const val TARGET_DECOY = "decoy"
        const val TARGET_DURESS = "duress"
        const val TARGET_NONE = "none"

        val ALL_TARGETS = listOf(TARGET_MAIN, TARGET_DECOY, TARGET_DURESS)

        /** Every alias a biometric key has ever been stored under. */
        private val ALL_KEY_ALIASES: List<String> =
            listOf(FingerprintSettings.SHARED_KEY_ALIAS) +
                FingerprintSettings.LEGACY_NAMES.values.map { it.keyAlias }

        /** What [plaintext], decrypted from [slot], holds. */
        internal fun read(slot: FingerprintSlot, plaintext: ByteArray): DecryptResult {
            if (!slot.isCurrent) {
                // The bare secret. What it opens was only ever in the settings
                val target = slot.plainTarget ?: return DecryptResult.Failed
                return DecryptResult.Opened(target, String(plaintext, Charsets.UTF_8))
            }
            val opened = FingerprintPayload.decode(plaintext) ?: return DecryptResult.Failed
            try {
                if (slot.plainTarget != null && opened.target != slot.plainTarget) {
                    AppLog.w(TAG) { "Biometric slot doesn't match the target in the settings" }
                    return DecryptResult.TargetMismatch
                }
                return DecryptResult.Opened(opened.target, String(opened.secret, Charsets.UTF_8))
            } finally {
                opened.secret.fill(0)
            }
        }
    }

    /** What a fingerprint-authenticated decrypt produced. */
    sealed interface DecryptResult {
        /** The slot opened. [secret] is the vault password, or the duress token. */
        class Opened(val target: String, val secret: String) : DecryptResult

        /**
         * The slot opened, but it was set up for a different target than the
         * settings name in the clear. Only a setup by 4.1.0 or older, cut
         * short between its two writes, leaves this. Act on neither: wiping, or
         * opening a vault, could both be what the user didn't choose.
         */
        data object TargetMismatch : DecryptResult

        data object Failed : DecryptResult
    }

    private val storage by lazy { AppStorage.get(context) }

    private fun slot(): FingerprintSlot? = FingerprintSettings.read(storage.settings.all)

    /** Whether a fingerprint has something to open. */
    fun hasSlot(): Boolean = slot()?.keyAlias != null

    /**
     * Whether the prompt may open by itself now. Read from the storage each time, since the
     * answer must not be older than the slot: for a duress slot it is always no.
     */
    fun mayPromptByItself(): Boolean = FingerprintSettings.mayPromptByItself(storage.settings.all)

    /** The key that opens [slot], or null when there is none. */
    private fun keyOf(slot: FingerprintSlot): SecretKey? {
        val alias = slot.keyAlias ?: return null
        val keyStore = loadKeyStore()
        if (!keyStore.containsAlias(alias)) return null
        return keyStore.getKey(alias, null) as? SecretKey
    }

    /**
     * Checks that the key sealing the stored slot is still valid (not
     * invalidated by new biometric enrollment). False when there is no slot,
     * when the key doesn't exist, or when it has been permanently invalidated.
     */
    fun isKeyValid(): Boolean {
        val slot = slot() ?: return false
        return try {
            val secretKey = keyOf(slot) ?: return false
            // This will throw KeyPermanentlyInvalidatedException if the key was invalidated
            Cipher.getInstance(TRANSFORMATION).init(Cipher.ENCRYPT_MODE, secretKey)
            true
        } catch (_: KeyPermanentlyInvalidatedException) {
            // Key was invalidated due to new biometric enrollment
            false
        } catch (e: Exception) {
            AppLog.e(TAG, e) { "Failed to validate biometric key: ${e.message}" }
            false
        }
    }

    fun getDecryptCipher(): Cipher? {
        val slot = slot() ?: return null
        return try {
            val secretKey = keyOf(slot) ?: return null
            val iv = Base64.decode(slot.iv, Base64.DEFAULT)
            Cipher.getInstance(TRANSFORMATION).apply {
                init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(128, iv))
            }
        } catch (_: KeyPermanentlyInvalidatedException) {
            // Key was invalidated due to new biometric enrollment
            null
        } catch (e: Exception) {
            AppLog.e(TAG, e) { "Failed to create decrypt cipher: ${e.message}" }
            null
        }
    }

    /**
     * Opens the stored slot with [cipher], which the fingerprint prompt has
     * authenticated.
     */
    fun decryptPassword(cipher: Cipher): DecryptResult {
        val slot = slot() ?: return DecryptResult.Failed
        val plaintext = try {
            cipher.doFinal(Base64.decode(slot.ciphertext, Base64.DEFAULT))
        } catch (e: Exception) {
            AppLog.e(TAG, e) { "Failed to decrypt biometric password: ${e.message}" }
            return DecryptResult.Failed
        }
        try {
            return read(slot, plaintext)
        } finally {
            plaintext.fill(0)
        }
    }

    /** Deletes every biometric key that [slot] doesn't need. */
    internal fun deleteUnusedKeys(slot: FingerprintSlot?) {
        deleteKeys(ALL_KEY_ALIASES - setOfNotNull(slot?.keyAlias))
    }

    /**
     * Deletes every biometric key, including the per-target keys of older releases. Returns
     * whether all are gone.
     */
    fun deleteAllKeys(): Boolean = deleteKeys(ALL_KEY_ALIASES)

    /**
     * Gets or creates a cipher for encrypting the password with biometric protection.
     * If the existing key is permanently invalidated (e.g., new fingerprint enrolled),
     * it deletes the old key and creates a new one.
     */
    fun getEncryptCipher(): Cipher {
        val alias = FingerprintSettings.SHARED_KEY_ALIAS
        val keyStore = loadKeyStore()

        // Check if key exists and is still valid
        var needNewKey = !keyStore.containsAlias(alias)

        if (!needNewKey) {
            // Key exists, check if it's still valid
            try {
                val secretKey = keyStore.getKey(alias, null) as SecretKey
                val testCipher = Cipher.getInstance(TRANSFORMATION)
                testCipher.init(Cipher.ENCRYPT_MODE, secretKey)
                // Key is valid, use it
            } catch (_: KeyPermanentlyInvalidatedException) {
                // Key was invalidated due to new biometric enrollment. Delete it
                // and create a new one, and drop the ciphertext it sealed, which
                // can never be opened again.
                keyStore.deleteEntry(alias)
                storage.edit { if (FingerprintSettings.read(settings)?.isCurrent == true) FingerprintSettings.remove(settings) }
                needNewKey = true
            }
        }

        if (needNewKey) {
            val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            val keyGenParameterSpec = KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setUserAuthenticationRequired(true)
                .apply {
                    // Invalidate biometric key if new fingerprint/face is enrolled
                    // Prevents attacker from adding their biometric to access wallet
                    setInvalidatedByBiometricEnrollment(true)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        // Explicitly pin auth-per-use to STRONG biometrics only
                        // (never device credential) instead of relying on the
                        // legacy defaults for setUserAuthenticationRequired
                        setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
                    }
                }
                .build()

            keyGenerator.init(keyGenParameterSpec)
            keyGenerator.generateKey()
        }

        val secretKey = keyStore.getKey(alias, null) as SecretKey
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey)
        return cipher
    }

    /**
     * Seals [secret] for [target] with a cipher from [getEncryptCipher] that
     * the fingerprint prompt has authenticated. Null when that fails.
     */
    internal fun seal(secret: String, target: String, cipher: Cipher): SealedSecret? {
        val bytes = secret.toByteArray(Charsets.UTF_8)
        val payload = FingerprintPayload.encode(target, bytes)
        bytes.fill(0)
        if (payload == null) return null

        return try {
            val encryptedBytes = cipher.doFinal(payload)
            SealedSecret(
                ciphertext = Base64.encodeToString(encryptedBytes, Base64.NO_WRAP),
                iv = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
            )
        } catch (e: Exception) {
            AppLog.e(TAG, e) { "Failed to encrypt the password: ${e.message}" }
            null
        } finally {
            payload.fill(0)
        }
    }

    private fun loadKeyStore(): KeyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    private fun deleteKeys(aliases: Collection<String>): Boolean {
        if (aliases.isEmpty()) return true
        val keyStore = try {
            loadKeyStore()
        } catch (e: Exception) {
            AppLog.e(TAG, e) { "Failed to open the keystore: ${e.message}" }
            return false
        }
        var allGone = true
        // One failure must not keep the other keys alive
        for (alias in aliases) {
            try {
                if (keyStore.containsAlias(alias)) keyStore.deleteEntry(alias)
            } catch (e: Exception) {
                AppLog.e(TAG, e) { "Failed to delete a biometric key: ${e.message}" }
                allGone = false
            }
        }
        return allGone
    }
}
