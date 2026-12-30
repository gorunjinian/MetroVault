package com.gorunjinian.metrovault.core.crypto

import android.content.Context
import android.content.SharedPreferences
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
import com.gorunjinian.metrovault.core.crypto.BiometricSlotStore.Slot
import com.gorunjinian.metrovault.core.logging.AppLog

/**
 * Stores the password of the biometric target, encrypted under a
 * biometric-bound Android Keystore key, so a fingerprint can stand in for
 * typing it.
 *
 * Targets are [TARGET_MAIN], [TARGET_DECOY] and [TARGET_DURESS]. Only one is
 * active at a time (the user's biometric target preference), so there is one
 * slot under neutral names (see [BiometricSlotStore]). The duress target
 * stores a random token rather than a password: the unlock screen treats a
 * successful biometric decrypt of that slot as the trigger for the duress
 * wipe, so the on-screen flow is indistinguishable from a real unlock.
 *
 * Methods taking a `target` expect the one in the settings: it picks the
 * per-target key of a slot carried over from an older release, and
 * [decryptPassword] checks the slot against it. [TARGET_NONE] (and any
 * unknown value) has no slot, so queries answer false or null.
 */
class BiometricPasswordManager(context: Context) {

    companion object {
        private const val TAG = "BiometricPasswordManager"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION =
            "${KeyProperties.KEY_ALGORITHM_AES}/${KeyProperties.BLOCK_MODE_GCM}/${KeyProperties.ENCRYPTION_PADDING_NONE}"

        /** Plain SharedPreferences file holding the biometric-wrapped password. */
        internal const val PREFS_NAME = "biometric_prefs"

        // Canonical biometric target values. The settings persist them as
        // codes (see BiometricTargetPreference).
        const val TARGET_MAIN = "main"
        const val TARGET_DECOY = "decoy"
        const val TARGET_DURESS = "duress"
        const val TARGET_NONE = "none"

        val ALL_TARGETS = listOf(TARGET_MAIN, TARGET_DECOY, TARGET_DURESS)

        /** Every alias a biometric key has ever been stored under. */
        private val ALL_KEY_ALIASES: List<String> =
            listOf(BiometricSlotStore.SHARED_KEY_ALIAS) +
                BiometricSlotStore.LEGACY_NAMES.values.map { it.keyAlias }
    }

    /** What a fingerprint-authenticated decrypt produced. */
    sealed interface DecryptResult {
        /** The slot opened. [secret] is the vault password, or the duress token. */
        class Opened(val target: String, val secret: String) : DecryptResult

        /**
         * The slot opened, but it was set up for a different target than the
         * settings name. Only an enrollment cut short between its two writes
         * leaves this. Act on neither: wiping, or opening a vault, could both be
         * what the user didn't choose.
         */
        data object TargetMismatch : DecryptResult

        data object Failed : DecryptResult
    }

    private val prefs: SharedPreferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun hasEncodedPassword(target: String): Boolean = BiometricSlotStore.read(prefs, target) != null

    /**
     * Checks that the key sealing the stored slot is still valid (not
     * invalidated by new biometric enrollment). False when there is no slot,
     * when the key doesn't exist, or when it has been permanently invalidated.
     */
    fun isKeyValid(target: String): Boolean {
        val slot = BiometricSlotStore.read(prefs, target) ?: return false
        return try {
            val keyStore = loadKeyStore()
            if (!keyStore.containsAlias(slot.keyAlias)) return false

            val secretKey = keyStore.getKey(slot.keyAlias, null) as? SecretKey ?: return false
            val cipher = Cipher.getInstance(TRANSFORMATION)

            // This will throw KeyPermanentlyInvalidatedException if the key was invalidated
            cipher.init(Cipher.ENCRYPT_MODE, secretKey)
            true
        } catch (_: KeyPermanentlyInvalidatedException) {
            // Key was invalidated due to new biometric enrollment
            false
        } catch (e: Exception) {
            AppLog.e(TAG, e) { "Failed to validate biometric key: ${e.message}" }
            false
        }
    }

    fun getDecryptCipher(target: String): Cipher? {
        val slot = BiometricSlotStore.read(prefs, target) ?: return null
        return try {
            val keyStore = loadKeyStore()
            if (!keyStore.containsAlias(slot.keyAlias)) return null

            val secretKey = keyStore.getKey(slot.keyAlias, null) as? SecretKey ?: return null
            val cipher = Cipher.getInstance(TRANSFORMATION)
            val iv = Base64.decode(slot.iv, Base64.DEFAULT)

            cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(128, iv))
            cipher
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
     * authenticated. A slot from an older release names no target, so it is
     * taken to be [target], as older releases did.
     */
    fun decryptPassword(target: String, cipher: Cipher): DecryptResult {
        val slot = BiometricSlotStore.read(prefs, target) ?: return DecryptResult.Failed
        val plaintext = try {
            cipher.doFinal(Base64.decode(slot.ciphertext, Base64.DEFAULT))
        } catch (e: Exception) {
            AppLog.e(TAG, e) { "Failed to decrypt biometric password: ${e.message}" }
            return DecryptResult.Failed
        }
        try {
            return when (slot) {
                is Slot.Legacy -> DecryptResult.Opened(slot.target, String(plaintext, Charsets.UTF_8))
                is Slot.Current -> {
                    val opened = BiometricSlotPayload.decode(plaintext) ?: return DecryptResult.Failed
                    try {
                        if (opened.target != target) {
                            AppLog.w(TAG) { "Biometric slot doesn't match the target in the settings" }
                            DecryptResult.TargetMismatch
                        } else {
                            DecryptResult.Opened(opened.target, String(opened.secret, Charsets.UTF_8))
                        }
                    } finally {
                        opened.secret.fill(0)
                    }
                }
            }
        } finally {
            plaintext.fill(0)
        }
    }

    /**
     * Removes the stored slot and every biometric key. Callers pass nothing:
     * there is only one slot, so they check the target in the settings first
     * when only one target's setup should go.
     */
    fun removeBiometricData() {
        BiometricSlotStore.clear(prefs)
        deleteAllKeys()
    }

    /**
     * Deletes every biometric key, including the per-target keys of older releases. Returns
     * whether all are gone.
     */
    fun deleteAllKeys(): Boolean = deleteKeys(ALL_KEY_ALIASES)

    /**
     * Moves the slot an older release left to the neutral names (see
     * [BiometricSlotStore.migrateLegacy]), and deletes the per-target keys no
     * slot can reach any more. [currentTarget] is the target in the settings.
     * Run once at startup, before any screen reads the slot. Safe to repeat.
     */
    fun migrateLegacySlot(currentTarget: String) {
        if (BiometricSlotStore.migrateLegacy(prefs, currentTarget)) {
            AppLog.d(TAG) { "Biometric slot moved to neutral names" }
        }
        val stillNeeded = (BiometricSlotStore.read(prefs, currentTarget) as? Slot.Legacy)?.keyAlias
        deleteKeys(BiometricSlotStore.LEGACY_NAMES.values.map { it.keyAlias } - setOfNotNull(stillNeeded))
    }

    /**
     * Gets or creates a cipher for encrypting the password with biometric protection.
     * If the existing key is permanently invalidated (e.g., new fingerprint enrolled),
     * it deletes the old key and creates a new one.
     *
     * @throws IllegalArgumentException for a target without a slot
     */
    fun getEncryptCipher(target: String): Cipher {
        require(target in ALL_TARGETS) { "No biometric slot for target '$target'" }
        val alias = BiometricSlotStore.SHARED_KEY_ALIAS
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
                BiometricSlotStore.removeIfCurrent(prefs)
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
     * Seals [password] for [target] with a cipher from [getEncryptCipher] that
     * the fingerprint prompt has authenticated, replacing whatever slot was
     * stored. Once that is on disk, the per-target keys of older releases are
     * deleted, since only one target is ever active.
     */
    fun storeEncryptedPassword(password: String, target: String, cipher: Cipher): Boolean {
        val secret = password.toByteArray(Charsets.UTF_8)
        val payload = BiometricSlotPayload.encode(target, secret)
        secret.fill(0)
        if (payload == null) return false

        return try {
            val encryptedBytes = cipher.doFinal(payload)
            val stored = BiometricSlotStore.write(
                prefs,
                ciphertext = Base64.encodeToString(encryptedBytes, Base64.NO_WRAP),
                iv = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
            )
            if (stored) deleteKeys(BiometricSlotStore.LEGACY_NAMES.values.map { it.keyAlias })
            stored
        } catch (e: Exception) {
            AppLog.e(TAG, e) { "Failed to store encrypted password: ${e.message}" }
            false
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
