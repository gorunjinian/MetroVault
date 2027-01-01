package com.gorunjinian.metrovault.core.storage

import com.gorunjinian.metrovault.core.crypto.KeyDerivation
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.Base64

/**
 * A vault can't be read now: the app is locked, or its session is another vault's. That is never
 * the same as an empty vault.
 */
internal class VaultUnavailableException(message: String, cause: Throwable? = null) :
    IllegalStateException(message, cause)

/**
 * A vault as it is stored: all of its entries (wallets, their order, keys) in one block,
 * encrypted under the vault's password key. Without the password it says nothing, not even whether
 * it is a vault at all: an unused decoy vault is a [filler] of the same size.
 *
 * Inside, seeds are encrypted once more, one by one, so that opening the block to show the wallet
 * list doesn't put them in memory in the clear.
 *
 * ```
 * Base64 of: IV (12 bytes), AES-256-GCM ciphertext and tag of
 *            format (1 byte), the entries (EntryCodec), zeros up to 64 KB, 128 KB, ...
 * ```
 */
internal object SealedVault {

    /** Smallest size before encryption, 64 KB: room for some 40 ordinary wallets. */
    const val MIN_SIZE = 64 * 1024

    private const val FORMAT = 1
    private const val GCM_TAG_SIZE = 16

    /** Encrypts [entries] under [key], and makes sure the result opens again. */
    fun seal(entries: Map<String, Any>, key: ByteArray): String {
        val plaintext = EntryCodec.padded(MIN_SIZE) { out ->
            out.writeByte(FORMAT)
            EntryCodec.write(out, entries)
        }
        val sealed = try {
            Base64.getEncoder().encodeToString(KeyDerivation.encryptAesGcm(plaintext, key))
        } finally {
            plaintext.fill(0)
        }
        check(open(sealed, key) == entries) { "The sealed vault doesn't hold what was put in it" }
        return sealed
    }

    /** @throws VaultUnavailableException when [key] isn't the one [sealed] was made with */
    fun open(sealed: String, key: ByteArray): Map<String, Any> {
        val plaintext = try {
            KeyDerivation.decryptAesGcm(Base64.getDecoder().decode(sealed), key)
        } catch (e: GeneralSecurityException) {
            throw VaultUnavailableException("The key doesn't open this vault", e)
        }
        try {
            val input = DataInputStream(ByteArrayInputStream(plaintext))
            val format = input.readUnsignedByte()
            if (format != FORMAT) throw IOException("Unknown vault format $format")
            return EntryCodec.read(input)
        } catch (e: IOException) {
            throw VaultUnavailableException("The vault can't be read", e)
        } finally {
            plaintext.fill(0)
        }
    }

    /** Random bytes that look like a sealed vault of the smallest size. */
    fun filler(): String {
        val bytes = ByteArray(KeyDerivation.GCM_IV_SIZE + MIN_SIZE + GCM_TAG_SIZE)
        SecureRandom().nextBytes(bytes)
        return Base64.getEncoder().encodeToString(bytes)
    }
}
