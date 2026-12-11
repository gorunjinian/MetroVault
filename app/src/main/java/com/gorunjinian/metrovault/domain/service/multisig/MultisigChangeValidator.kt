package com.gorunjinian.metrovault.domain.service.multisig

import com.gorunjinian.metrovault.core.logging.AppLog
import com.gorunjinian.metrovault.data.model.DerivationPaths
import com.gorunjinian.metrovault.data.model.MultisigConfig
import com.gorunjinian.metrovault.domain.service.psbt.AddressIndexBound
import com.gorunjinian.metrovault.domain.service.psbt.PsbtUtils
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.Input
import com.gorunjinian.vaultovich.KeyPath
import com.gorunjinian.vaultovich.MultisigAccount
import com.gorunjinian.vaultovich.OutputOwnership
import com.gorunjinian.vaultovich.Psbt
import com.gorunjinian.vaultovich.silentpayments.Bip374Fields
import com.gorunjinian.vaultovich.verifyOutput
import com.gorunjinian.vaultovich.silentpayments.isSilentPaymentOutput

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
 * refused. The PSBT-declared index is used directly (no gap-limit scan), so an output that does
 * derive from the descriptor, but at an index at or past [AddressIndexBound.ADDRESS_INDEX_LIMIT]
 * where the coordinator would never find it, is refused as well, as [Result.UntrackedIndex].
 *
 * Outputs with no our-fingerprint hints are intentionally left alone: they correctly appear as
 * external recipients (money visibly leaving) and are not the concern here.
 *
 * An output that pays a silent-payment address is refused outright ([Result.SilentPaymentOutput]).
 * Its script comes from ECDH shares of the transaction's eligible inputs, and BIP-352 never counts a
 * CHECKMULTISIG input as eligible, so a multisig wallet has no share of its own to contribute.
 * BIP-375 lets a signer check the shares other signers added, through their DLEQ proofs, but the
 * app doesn't implement that. The review would otherwise show the `sp1q…` address the user expects
 * beside a script nothing on this device has checked.
 *
 * Inputs are checked too ([Result.ForeignInput]). The signer derives whatever path an input
 * declares under a key's fingerprint, so a seed shared with other wallets would also sign their
 * inputs: a single-sig input slipped into a multisig PSBT needs no other cosigner, while the user
 * reads their signature as one of `m`. BIP-174 leaves the choice of what is "mine" to the signer;
 * this follows BIP-388, where a registered wallet policy is what the device signs for. Any input
 * that names a key this phone signs with must therefore spend from the registered wallet, checked
 * as outputs are. [signedForeignInput] repeats the check on what signing produced, since the
 * signer also finds keys for inputs that name none.
 */
class MultisigChangeValidator(
    private val multisigAddressService: MultisigAddressService
) {
    sealed interface Result {
        /** No deceptive output found. */
        object Valid : Result
        /**
         * Output at [outputIndex] pays a silent-payment address. The app doesn't verify those outputs
         * for multisig wallets (that takes checking other signers' ECDH shares and DLEQ proofs, as
         * BIP-375 describes), so it can't vouch for the script the coordinator put there.
         */
        data class SilentPaymentOutput(val outputIndex: Int) : Result
        /** Output at [outputIndex] claims to be ours but does not derive from the registered descriptor. */
        data class Mismatch(val outputIndex: Int) : Result
        /**
         * Output at [outputIndex] derives from the registered descriptor, but at an address index at
         * or past [AddressIndexBound.ADDRESS_INDEX_LIMIT], where no wallet would find the coins.
         */
        data class UntrackedIndex(val outputIndex: Int) : Result
        /**
         * Input at [inputIndex] carries `PSBT_IN_SP_TWEAK`, as a spend of a received silent payment
         * does. Only a silent-payment wallet signs those, with its own spend key; vaultovich would
         * sign it with whatever key matched plus the coordinator's tweak.
         */
        data class SilentPaymentTweak(val inputIndex: Int) : Result
        /**
         * Input at [inputIndex] names a key this phone signs with (a saved key or a cosigner seed
         * scanned to sign) but does not spend from the registered wallet, such as another wallet
         * of the same seed, which this wallet's signing would otherwise sign as well.
         */
        data class ForeignInput(val inputIndex: Int) : Result
        /**
         * Input at [inputIndex] would be signed with this phone's key whose cosigner path in the
         * setup, [keyPath], has the coin type of the other network from the one the wallet is
         * shown on ([MultisigConfig.isTestnet], true when [walletIsTestnet]). The signer takes a
         * key's network from that coin type, so the review would show one network and the
         * signature be made for the other. Neither is picked.
         */
        data class NetworkMismatch(val inputIndex: Int, val walletIsTestnet: Boolean, val keyPath: String) : Result
    }

    /**
     * @param psbtBase64 the base64-encoded PSBT to validate
     * @param config the registered multisig descriptor
     */
    fun validate(psbtBase64: String, config: MultisigConfig): Result {
        // If we can't parse, don't block here — the signing step uses the same parser and will fail
        // for real reasons. No signature is produced from an unparseable PSBT.
        val psbt = PsbtUtils.parsePsbt(psbtBase64) ?: return Result.Valid
        return validate(psbt, config)
    }

    fun validate(psbt: Psbt, config: MultisigConfig): Result {
        // Read without parsing the field, so a malformed one is refused too
        psbt.outputs.indexOfFirst { it.isSilentPaymentOutput }.takeIf { it >= 0 }?.let { index ->
            AppLog.e(TAG) { "Output $index pays a silent-payment address, which the app doesn't verify for a multisig wallet" }
            return Result.SilentPaymentOutput(index)
        }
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

            val ownership = psbt.verifyOutput(i, account)
            if (AddressIndexBound.isPastLimit(ownership)) {
                AppLog.e(TAG) { "Change validation failed at output $i: address index at or past the limit" }
                return Result.UntrackedIndex(i)
            }
            if (ownership is OutputOwnership.Mismatch) {
                AppLog.e(TAG) { "Change validation failed at output $i: ${ownership.reason}" }
                return Result.Mismatch(i)
            }
        }
        // Read without parsing the field, so a malformed one is refused too
        psbt.inputs.indexOfFirst { input ->
            input.unknown.any { it.key.size() == 1 && it.key[0] == Bip374Fields.PSBT_IN_SP_TWEAK }
        }.takeIf { it >= 0 }?.let { index ->
            AppLog.e(TAG) { "Input $index carries a silent-payment tweak, which a multisig wallet never signs" }
            return Result.SilentPaymentTweak(index)
        }
        val signing = signingFingerprints(config)
        psbt.inputs.indexOfFirst { input ->
            val namesOurKey = input.derivationPaths.values.any { it.masterKeyFingerprint in signing } ||
                input.taprootDerivationPaths.values.any { it.masterKeyFingerprint in signing }
            namesOurKey && !spendsFromWallet(input, config, account)
        }.takeIf { it >= 0 }?.let { index ->
            AppLog.e(TAG) { "Input $index names a key this wallet signs with but doesn't spend from it" }
            return Result.ForeignInput(index)
        }
        networkMismatch(psbt, config)?.let { return it }
        return Result.Valid
    }

    /**
     * The first input that names a key this phone signs with whose cosigner path is on the other
     * network from [MultisigConfig.isTestnet], the network the review shows. A path without a coin
     * type, such as BIP-45's m/45', signs the same on either network and is not compared. Only
     * inputs that name a key are signed with it here: one that names none is caught by
     * [signedForeignInput].
     */
    private fun networkMismatch(psbt: Psbt, config: MultisigConfig): Result.NetworkMismatch? {
        val shownTestnet = config.isTestnet()
        val offNetwork = config.cosigners
            .filter { (it.isLocal || it.isExternal) && hasCoinType(it.derivationPath) }
            .filter { DerivationPaths.isTestnet(it.derivationPath.trim()) != shownTestnet }
            .mapNotNull { cosigner -> cosigner.fingerprint.toLongOrNull(16)?.let { it to cosigner.derivationPath } }
            .toMap()
        if (offNetwork.isEmpty()) return null
        psbt.inputs.forEachIndexed { index, input ->
            input.derivationPaths.values.firstOrNull { it.masterKeyFingerprint in offNetwork }?.let { claim ->
                AppLog.e(TAG) { "Input $index would be signed with a key whose path is not on the wallet's network" }
                val path = offNetwork.getValue(claim.masterKeyFingerprint).trim().removePrefix("m/")
                return Result.NetworkMismatch(index, shownTestnet, "m/$path")
            }
        }
        return null
    }

    /** Whether [path]'s second element is a coin type, 0' or 1', which the signer takes its network from. */
    private fun hasCoinType(path: String): Boolean =
        path.trim().removePrefix("m/").split("/").getOrNull(1) in COIN_TYPES

    /**
     * The first input that [signed] holds a signature on that [unsigned] did not, and that does not
     * spend from the registered wallet; null when every new signature is on the wallet's own inputs.
     *
     * The signing-time half of [Result.ForeignInput]. [validate] sees only inputs that name one of
     * our keys, but the signer also finds keys by address lookup, for inputs that name no key at
     * all. Each key looks up the single-key addresses at its own cosigner path, which no input of
     * this wallet pays to but a single-sig input of the same seed can.
     */
    fun signedForeignInput(unsigned: Psbt, signed: Psbt, config: MultisigConfig): Int? {
        val account = multisigAddressService.toMultisigAccount(config)
        return signed.inputs.indices.firstOrNull { i ->
            val after = signed.inputs[i]
            val before = unsigned.inputs.getOrNull(i)
            val newSignature = after.partialSigs.any { (key, sig) -> before?.partialSigs?.get(key) != sig } ||
                (after.taprootKeySignature != null && after.taprootKeySignature != before?.taprootKeySignature)
            newSignature && !spendsFromWallet(after, config, account)
        }?.also { AppLog.e(TAG) { "Signing produced a signature on input $it, which doesn't spend from this wallet" } }
    }

    /** Fingerprints of the cosigners this phone signs for: saved keys and seeds scanned to sign. */
    private fun signingFingerprints(config: MultisigConfig): Set<Long> =
        config.cosigners.filter { it.isLocal || it.isExternal }.mapNotNull { it.fingerprint.toLongOrNull(16) }.toSet()

    /**
     * Whether [input] spends from the registered wallet, decided as `Psbt.verifyOutput` decides an
     * output: each cosigner's derivation entries must include one at `account/branch/index` with a
     * receive or change branch, all at the same `branch/index`, and the script the wallet has there
     * must be the input's. Taproot inputs never pass, as no multisig here is taproot.
     *
     * @param account the registered wallet, or null when it can't be read, which fails closed
     */
    private fun spendsFromWallet(input: Input, config: MultisigConfig, account: MultisigAccount?): Boolean {
        if (account == null) return false
        val script = PsbtUtils.getInputScriptPubKey(input) ?: return false
        val children = HashSet<Pair<Long, Long>>()
        for (cosigner in account.cosigners) {
            val claims = input.derivationPaths.values.filter { it.masterKeyFingerprint == cosigner.masterFingerprint }
            if (claims.isEmpty()) continue
            val valid = claims.mapNotNull { childUnder(it.keyPath, cosigner.accountPath, account.branches) }
            if (valid.isEmpty()) return false
            children += valid
        }
        val (branch, index) = children.singleOrNull() ?: return false
        val expected = multisigAddressService.generateMultisigScriptPubKey(config, index.toInt(), isChange = branch == 1L)
            ?: return false
        return expected.contentEquals(script.toByteArray())
    }

    /** The `branch/index` of [path] under [accountPath], or null when it isn't one of [branches]' addresses. */
    private fun childUnder(path: KeyPath, accountPath: KeyPath, branches: Set<Long>): Pair<Long, Long>? {
        val prefix = accountPath.path
        if (path.path.size != prefix.size + 2 || path.path.take(prefix.size) != prefix) return null
        val branch = path.path[prefix.size]
        val index = path.path[prefix.size + 1]
        if (branch !in branches || DeterministicWallet.isHardened(index)) return null
        return branch to index
    }

    companion object {
        private const val TAG = "MultisigChangeValidator"
        private val COIN_TYPES = setOf("0'", "0h", "0H", "1'", "1h", "1H")
    }
}
