package com.gorunjinian.metrovault.domain.service.bitcoin

import com.gorunjinian.vaultovich.Base58Check
import com.gorunjinian.vaultovich.ByteVector
import com.gorunjinian.vaultovich.ByteVector32
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.KeyPath
import com.gorunjinian.vaultovich.byteVector
import com.gorunjinian.vaultovich.byteVector32

/**
 * The fields of a serialized extended public key, as they stand. Derivation reads only the public
 * key and chain code, and coordinator xpubs don't always carry consistent version, depth and parent
 * bytes. vaultovich's own decoder refuses such a key over metadata that cannot change an address.
 *
 * @property prefix The version bytes, whatever they are
 */
internal class SerializedXpub private constructor(
    val prefix: Int,
    val depth: Int,
    val childNumber: Long,
    private val chainCode: ByteVector32,
    private val publicKey: ByteVector,
) {
    /** Whether this holds [key]'s public key and chain code. */
    fun matches(key: DeterministicWallet.ExtendedPublicKey): Boolean =
        publicKey == key.publickeybytes && chainCode == key.chaincode

    /** The key, placed at [path]. Throws when the public key is not a point on the curve. */
    fun toPublicKey(path: KeyPath = KeyPath.empty) =
        DeterministicWallet.ExtendedPublicKey(publicKey, chainCode, depth = path.path.size, path = path, parent = 0L)

    companion object {
        /** After the version: depth (1), parent (4), child number (4), chain code (32), public key (33). */
        private const val PAYLOAD_SIZE = 74

        /** The fields of [xpub]; null when its checksum or its length is wrong. */
        fun read(xpub: String): SerializedXpub? {
            val (prefix, data) = runCatching { Base58Check.decodeWithIntPrefix(xpub) }.getOrNull() ?: return null
            if (data.size != PAYLOAD_SIZE) return null
            return SerializedXpub(
                prefix = prefix,
                depth = data[0].toInt() and 0xFF,
                childNumber = (5..8).fold(0L) { acc, i -> (acc shl 8) or (data[i].toLong() and 0xFF) },
                chainCode = data.copyOfRange(9, 41).byteVector32(),
                publicKey = data.copyOfRange(41, 74).byteVector(),
            )
        }
    }
}
