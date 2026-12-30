package com.gorunjinian.metrovault.core.storage

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.gorunjinian.metrovault.core.logging.AppLog
import java.security.GeneralSecurityException
import java.security.InvalidKeyException
import java.security.KeyStore
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** A Keystore key that can open the app's storage. The codes are written to disk. */
internal enum class StorageKey(val code: Int, val alias: String) {
    /** The app's own key. */
    OWN(1, "metrovault_storage_key"),

    /**
     * The key androidx.security-crypto made for the files of releases up to 4.1.0. Those files
     * need it to be read, and the imported storage stays openable with it until a later launch
     * has shown that [OWN] works (see [AppStorage]). Then it is deleted.
     */
    LEGACY(2, "_androidx_security_master_key_")
}

/** AES-256-GCM under keys that never leave the Android Keystore. Tests use keys in memory. */
internal interface StorageKeys {

    /** Encrypts as IV, ciphertext, tag. Creates [StorageKey.OWN] if it doesn't exist yet. */
    @Throws(GeneralSecurityException::class)
    fun encrypt(key: StorageKey, plaintext: ByteArray, associatedData: ByteArray): ByteArray

    /** Reverses [encrypt]. Never creates a key. */
    @Throws(GeneralSecurityException::class)
    fun decrypt(key: StorageKey, encrypted: ByteArray, associatedData: ByteArray): ByteArray

    /** Deletes [key] if it exists. */
    @Throws(GeneralSecurityException::class)
    fun delete(key: StorageKey)
}

/**
 * [StorageKeys] in the Android Keystore.
 *
 * [StorageKey.OWN] asks for nothing that could make it unusable later: no fingerprint or screen
 * lock, which would tie it to settings the user may change, and no StrongBox, which Google
 * recommends against for most apps because it is slow and serves few operations at a time.
 */
internal object AndroidStorageKeys : StorageKeys {

    private const val TAG = "StorageKeys"
    private const val PROVIDER = "AndroidKeyStore"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_SIZE = 12
    private const val TAG_BITS = 128

    private const val ATTEMPTS = 3
    private const val RETRY_DELAY_MS = 100L

    override fun encrypt(key: StorageKey, plaintext: ByteArray, associatedData: ByteArray): ByteArray = retrying {
        val secretKey = find(key) ?: if (key == StorageKey.OWN) create(key) else throw missing(key)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey)
        cipher.updateAAD(associatedData)
        val ciphertext = cipher.doFinal(plaintext)
        cipher.iv + ciphertext
    }

    override fun decrypt(key: StorageKey, encrypted: ByteArray, associatedData: ByteArray): ByteArray = retrying {
        if (encrypted.size < IV_SIZE + TAG_BITS / 8) throw AEADBadTagException("Too short")
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, find(key) ?: throw missing(key), GCMParameterSpec(TAG_BITS, encrypted, 0, IV_SIZE))
        cipher.updateAAD(associatedData)
        cipher.doFinal(encrypted, IV_SIZE, encrypted.size - IV_SIZE)
    }

    override fun delete(key: StorageKey) = retrying {
        val keyStore = keyStore()
        if (keyStore.containsAlias(key.alias)) keyStore.deleteEntry(key.alias)
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }

    private fun find(key: StorageKey): SecretKey? = keyStore().getKey(key.alias, null) as SecretKey?

    private fun missing(key: StorageKey) = InvalidKeyException("No $key key in the Keystore")

    private fun create(key: StorageKey): SecretKey {
        val spec = KeyGenParameterSpec.Builder(
            key.alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).run {
            init(spec)
            generateKey()
        }
    }

    /**
     * Runs [operation] again after a Keystore failure, which is often temporary (the service can
     * be busy or still starting). A wrong key or altered data fails the same way every time and
     * is reported at once.
     *
     * The Keystore of some phones also throws exceptions its documentation doesn't mention. They
     * are failures like any other, and leave here as the one kind callers know.
     */
    private fun <T> retrying(operation: () -> T): T {
        var attempt = 1
        while (true) {
            try {
                return operation()
            } catch (e: AEADBadTagException) {
                throw e
            } catch (e: Exception) {
                AppLog.w(TAG) { "Keystore operation failed (attempt $attempt): ${e.message}" }
                if (attempt == ATTEMPTS) {
                    throw e as? GeneralSecurityException ?: GeneralSecurityException("Keystore failure", e)
                }
                Thread.sleep(RETRY_DELAY_MS * attempt)
                attempt++
            }
        }
    }
}
