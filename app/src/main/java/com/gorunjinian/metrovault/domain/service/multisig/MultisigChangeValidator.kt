package com.gorunjinian.metrovault.domain.service.multisig

import com.gorunjinian.metrovault.core.logging.AppLog
import com.gorunjinian.metrovault.data.model.MultisigConfig
import com.gorunjinian.metrovault.domain.service.psbt.AddressIndexBound
import com.gorunjinian.metrovault.domain.service.psbt.PsbtUtils
import com.gorunjinian.vaultovich.ByteVector
import com.gorunjinian.vaultovich.ByteVector32
import com.gorunjinian.vaultovich.Descriptor
import com.gorunjinian.vaultovich.KeyPath
import com.gorunjinian.vaultovich.MultisigAccount
import com.gorunjinian.vaultovich.OutputOwnership
import com.gorunjinian.vaultovich.Psbt
import com.gorunjinian.vaultovich.verifyOutput

/**
 * Validates that a multisig PSBT contains no deceptive "change" outputs before signing.
 *
 * The attack: a malicious coordinator sends a PSBT whose output carries BIP-32 derivation hints
 * referencing one of *our* cosigner fingerprints — claiming "this output returns to you, it's your
 * change/receive" — while the actual scriptPubKey is an address the attacker controls. A signer
 * that trusts the hint would hide the output from the amount-sent total and the user approves a
 * silent theft.
 *
 * Defense: vaultovich's `Psbt.verifyOutput` checks every output against the registered wallet. Each
 * claimed path must sit under that cosigner's account path, every cosigner must be derived at the
 * same `branch/index`, and the full `k-of-n` script rebuilt from the xpubs we hold must equal the
 * output's real scriptPubKey. Any [OutputOwnership.Mismatch] is treated as tampering and signing is
 * refused. The PSBT-declared index is used directly (no gap-limit scan), so an index at or past
 * [AddressIndexBound.ADDRESS_INDEX_LIMIT], where the coordinator would never find the change, is
 * refused as well.
 *
 * Outputs with no our-fingerprint hints are intentionally left alone: they correctly appear as
 * external recipients (money visibly leaving) and are not the concern here.
 *
 * The PSBT's PSBT_GLOBAL_XPUB entries are checked too. One that names a registered cosigner's
 * fingerprint and account path but holds another key contradicts the registered descriptor. Change
 * and signatures go by the descriptor, so on its own it changes nothing, but no honest coordinator
 * writes one: the PSBT was built for another setup, or altered. Signing is refused, as hardware
 * signers that register multisig wallets do. The entries are read as written ([globalXpubsAsWritten]),
 * so one that vaultovich rejects is compared too.
 */
class MultisigChangeValidator(
    private val multisigAddressService: MultisigAddressService
) {
    sealed interface Result {
        /** No deceptive output found. */
        object Valid : Result
        /** Output at [outputIndex] claims to be ours but does not derive from the registered descriptor. */
        data class Mismatch(val outputIndex: Int) : Result
        /**
         * A global xpub names the cosigner with master [fingerprint] (lowercase hex) at its
         * registered account path, but is not the key the registered descriptor lists for it.
         */
        data class GlobalXpubMismatch(val fingerprint: String) : Result
    }

    /**
     * @param psbtBase64 the base64-encoded PSBT to validate
     * @param config the registered multisig descriptor
     */
    fun validate(psbtBase64: String, config: MultisigConfig): Result {
        // If we can't parse, don't block here — the signing step uses the same parser and will fail
        // for real reasons. No signature is produced from an unparseable PSBT.
        val psbt = PsbtUtils.parsePsbt(psbtBase64) ?: return Result.Valid
        val bytes = runCatching { android.util.Base64.decode(psbtBase64, android.util.Base64.NO_WRAP) }.getOrNull()
        return validate(psbt, config, bytes?.let { globalXpubsAsWritten(it) })
    }

    /**
     * @param globalXpubs the PSBT's global xpubs as written, from [globalXpubsAsWritten]; when null,
     *   the ones [psbt] was decoded with
     */
    fun validate(psbt: Psbt, config: MultisigConfig, globalXpubs: List<GlobalXpub>? = null): Result {
        val account = multisigAddressService.toMultisigAccount(config)
        val ourFingerprints = config.cosigners.mapNotNull { it.fingerprint.toLongOrNull(16) }.toSet()

        for (i in psbt.outputs.indices) {
            if (i >= psbt.global.tx.txOut.size) break

            if (account == null) {
                // The registered descriptor can't be read, so nothing can be verified. An output
                // that claims to be ours fails closed; the rest are external payments.
                val claimsOurs = psbt.outputs[i].derivationPaths.values.any { it.masterKeyFingerprint in ourFingerprints }
                if (claimsOurs) return Result.Mismatch(i)
                continue
            }

            val ownership = AddressIndexBound.check(psbt.verifyOutput(i, account))
            if (ownership is OutputOwnership.Mismatch) {
                AppLog.e(TAG) { "Change validation failed at output $i: ${ownership.reason}" }
                return Result.Mismatch(i)
            }
        }
        account?.let { contradictingGlobalXpub(globalXpubs ?: decodedGlobalXpubs(psbt), it) }?.let { fingerprint ->
            AppLog.e(TAG) { "A global xpub contradicts the registered key of cosigner $fingerprint" }
            return Result.GlobalXpubMismatch(fingerprint)
        }
        return Result.Valid
    }

    /**
     * The fingerprint of the first global xpub that names a registered cosigner's fingerprint and
     * account path with another key (public key or chain code), or null. An entry at another path
     * is not compared: the same master key can legitimately appear with another of its accounts.
     */
    private fun contradictingGlobalXpub(globalXpubs: List<GlobalXpub>, account: MultisigAccount): String? =
        globalXpubs.firstOrNull { entry ->
            val claimed = account.cosigners.filter {
                it.masterFingerprint == entry.masterKeyFingerprint && it.accountPath == entry.path
            }
            claimed.isNotEmpty() && claimed.none {
                it.accountKey.publickeybytes == entry.publicKey && it.accountKey.chaincode == entry.chaincode
            }
        }?.let { Descriptor.formatFingerprint(it.masterKeyFingerprint) }

    private fun decodedGlobalXpubs(psbt: Psbt): List<GlobalXpub> = psbt.global.extendedPublicKeys.map {
        GlobalXpub(it.masterKeyFingerprint, it.extendedPublicKey.path, it.extendedPublicKey.publickeybytes, it.extendedPublicKey.chaincode)
    }

    /** A PSBT_GLOBAL_XPUB entry: the master fingerprint and path it names, and the key it holds. */
    data class GlobalXpub(val masterKeyFingerprint: Long, val path: KeyPath, val publicKey: ByteVector, val chaincode: ByteVector32)

    companion object {
        private const val TAG = "MultisigChangeValidator"

        /**
         * The PSBT_GLOBAL_XPUB entries of [psbtBytes] as written, or null if its global map can't be
         * read. vaultovich rejects an entry whose path length or last child number disagrees with
         * the key's depth or child number, and [PsbtUtils.parsePsbt] then drops every entry to read
         * the rest, as honest coordinators need: Electrum announces a key of unknown origin at path
         * m. Read here, such an entry is still compared, and spoiling one no longer hides the rest.
         */
        internal fun globalXpubsAsWritten(psbtBytes: ByteArray): List<GlobalXpub>? {
            if (psbtBytes.size < 5 || !psbtBytes.copyOfRange(0, 5).contentEquals(PSBT_MAGIC)) return null
            val entries = mutableListOf<GlobalXpub>()
            var pos = 5
            while (pos < psbtBytes.size) {
                val (keyLen, keyLenBytes) = PsbtUtils.readVarint(psbtBytes, pos)
                pos += keyLenBytes
                if (keyLen == 0L) return entries
                if (keyLen < 0 || keyLen > psbtBytes.size - pos) return null
                val key = psbtBytes.copyOfRange(pos, pos + keyLen.toInt())
                pos += keyLen.toInt()
                val (valueLen, valueLenBytes) = PsbtUtils.readVarint(psbtBytes, pos)
                pos += valueLenBytes
                if (valueLen < 0 || valueLen > psbtBytes.size - pos) return null
                val value = psbtBytes.copyOfRange(pos, pos + valueLen.toInt())
                pos += valueLen.toInt()
                // Key type 0x01 then version, depth, parent fingerprint, child number, chain code and
                // public key (78 bytes); the value is the master fingerprint and 4-byte path elements
                if (key[0] != 0x01.toByte() || key.size != 79 || value.size < 4 || value.size % 4 != 0) continue
                entries += GlobalXpub(
                    masterKeyFingerprint = uint32(value, 0, bigEndian = true),
                    path = KeyPath((4 until value.size step 4).map { uint32(value, it, bigEndian = false) }),
                    publicKey = ByteVector(key.copyOfRange(46, 79)),
                    chaincode = ByteVector32(key.copyOfRange(14, 46))
                )
            }
            return null
        }

        private fun uint32(bytes: ByteArray, at: Int, bigEndian: Boolean): Long =
            (0 until 4).fold(0L) { acc, i ->
                val byte = bytes[at + if (bigEndian) i else 3 - i].toLong() and 0xff
                (acc shl 8) or byte
            }

        private val PSBT_MAGIC = byteArrayOf(0x70, 0x73, 0x62, 0x74, 0xff.toByte())
    }
}
