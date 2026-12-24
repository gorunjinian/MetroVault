package com.gorunjinian.metrovault.domain.service.multisig

import com.gorunjinian.metrovault.core.logging.AppLog
import com.gorunjinian.metrovault.data.model.MultisigConfig
import com.gorunjinian.metrovault.domain.service.bitcoin.addressUnder
import com.gorunjinian.metrovault.domain.service.bitcoin.isOnNetwork
import com.gorunjinian.metrovault.domain.service.psbt.AddressIndexBound
import com.gorunjinian.metrovault.domain.service.psbt.DeclaredKeys
import com.gorunjinian.metrovault.domain.service.psbt.InputKey
import com.gorunjinian.metrovault.domain.service.psbt.PsbtUtils
import com.gorunjinian.metrovault.domain.service.psbt.isFinalized
import com.gorunjinian.metrovault.domain.service.psbt.hasSilentPaymentTweak
import com.gorunjinian.vaultovich.Descriptor
import com.gorunjinian.vaultovich.Input
import com.gorunjinian.vaultovich.KeyPath
import com.gorunjinian.vaultovich.MultisigAccount
import com.gorunjinian.vaultovich.OutputOwnership
import com.gorunjinian.vaultovich.Psbt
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
 *
 * Last, the PSBT's global xpubs ([Result.GlobalXpubMismatch]). Nothing here is decided by them, so
 * one that contradicts the setup can't mislead this phone, but no honest coordinator writes it, and
 * another signer might rely on it. This is a sign of tampering and not a boundary: whoever altered
 * the PSBT could have left the entry out, or malformed so that it is dropped on reading
 * ([PsbtUtils.readPsbt]).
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
         * does. Only a silent-payment wallet signs those, with its own spend key. The signer skips
         * such an input, so without this the rest of the PSBT would be signed with no reason given.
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
        /**
         * The PSBT is for the network the registered wallet isn't on ([otherNetworkKeys]), testnet
         * when [isTestnet]. Reported ahead of the others, which would blame its change or inputs.
         */
        data class OtherNetwork(val isTestnet: Boolean) : Result
        /**
         * A global xpub names the cosigner with master [fingerprint] (lowercase hex) at its
         * registered account path, but is not the key the registered descriptor lists for it.
         */
        data class GlobalXpubMismatch(val fingerprint: String) : Result
    }

    /** Whether [psbt] may be signed with the wallet registered as [config], or the first reason it may not. */
    fun validate(psbt: Psbt, config: MultisigConfig): Result {
        if (otherNetworkKeys(psbt, config).isNotEmpty()) {
            AppLog.e(TAG) { "The PSBT is for the network this wallet isn't on" }
            return Result.OtherNetwork(isTestnet = !config.isTestnet())
        }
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
        psbt.inputs.indexOfFirst { it.hasSilentPaymentTweak }.takeIf { it >= 0 }?.let { index ->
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
        networkMismatch(psbt, config, account)?.let { return it }
        account?.let { contradictingGlobalXpub(psbt, it) }?.let { fingerprint ->
            AppLog.e(TAG) { "A global xpub contradicts the registered key of cosigner $fingerprint" }
            return Result.GlobalXpubMismatch(fingerprint)
        }
        return Result.Valid
    }

    /**
     * The fingerprint of the first global xpub that names a registered cosigner's fingerprint and
     * account path with another key, or null. Only the public key and chain code are compared:
     * coordinators write their own version, depth and parent bytes. An entry at another path is
     * left alone, since the same master key can appear with another of its accounts.
     */
    private fun contradictingGlobalXpub(psbt: Psbt, account: MultisigAccount): String? =
        psbt.global.extendedPublicKeys.firstOrNull { entry ->
            val key = entry.extendedPublicKey
            val claimed = account.cosigners.filter {
                it.masterFingerprint == entry.masterKeyFingerprint && it.accountPath == key.path
            }
            claimed.isNotEmpty() && claimed.none {
                it.accountKey.publickeybytes == key.publickeybytes && it.accountKey.chaincode == key.chaincode
            }
        }?.let { Descriptor.formatFingerprint(it.masterKeyFingerprint) }

    /**
     * The first input that names a key this phone signs with whose cosigner path is on the other
     * network from [MultisigConfig.isTestnet], the network the review shows. A path without a coin
     * type, such as BIP-45's m/45', signs the same on either network and is not compared. Only
     * inputs that name a key are signed with it here: one that names none is caught by
     * [signedForeignInput].
     */
    private fun networkMismatch(psbt: Psbt, config: MultisigConfig, account: MultisigAccount?): Result.NetworkMismatch? {
        // Without an account, an input that names one of our keys was refused already
        if (account == null) return null
        val shownTestnet = config.isTestnet()
        val offNetwork = config.cosigners.zip(account.cosigners)
            .filter { (cosigner, key) -> (cosigner.isLocal || cosigner.isExternal) && key.accountPath.isOnNetwork(!shownTestnet) }
            .associate { (cosigner, key) -> key.masterFingerprint to cosigner.derivationPath }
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

    /**
     * The keys of the registered cosigners that [psbt] names at paths with the other network's coin
     * type, when no input spends from the wallet; empty otherwise. The wallet signs no such PSBT
     * anyway, so this only decides which reason is given. The phone may hold none of the keys, so
     * unlike `PsbtNetworkCheck` it can't prove them from a seed. Instead it skips a path with only
     * its coin type wrong: the wallet's own coin, which [Result.ForeignInput] refuses.
     */
    internal fun otherNetworkKeys(psbt: Psbt, config: MultisigConfig): List<InputKey> {
        val account = multisigAddressService.toMultisigAccount(config) ?: return emptyList()
        val isTestnet = config.isTestnet()
        val cosigners = account.cosigners.map { it.masterFingerprint }.toSet()
        val keys = mutableListOf<InputKey>()
        psbt.inputs.forEachIndexed { index, input ->
            if (input.isFinalized) return@forEachIndexed
            if (spendsFromWallet(input, config, account)) return emptyList()
            val claims = cosigners.flatMap { fingerprint ->
                DeclaredKeys.declared(input, fingerprint).map { InputKey(index, fingerprint, it.path) }
            }
            if (claims.any { !it.keyPath.isOnNetwork(!isTestnet) }) return@forEachIndexed
            // Every cosigner of an input sits at the same branch/index
            val child = claims.map { it.keyPath.path.takeLast(2) }.distinct().singleOrNull() ?: return@forEachIndexed
            if (KeyPath(child).addressUnder(KeyPath.empty)?.let { paysWalletAt(it, input, config) } != true) keys += claims
        }
        return keys
    }

    /** Whether the wallet's own script at [address], a `branch/index`, is the one [input] spends. */
    private fun paysWalletAt(address: Pair<Long, Long>, input: Input, config: MultisigConfig): Boolean {
        val (branch, index) = address
        val script = PsbtUtils.getInputScriptPubKey(input) ?: return false
        return multisigAddressService.generateMultisigScriptPubKey(config, index.toInt(), isChange = branch == 1L)
            .contentEquals(script.toByteArray())
    }

    /** Whether [input] spends from the wallet set up as [config]. */
    internal fun spendsFrom(input: Input, config: MultisigConfig): Boolean =
        spendsFromWallet(input, config, multisigAddressService.toMultisigAccount(config))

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
        val children = HashSet<Pair<Long, Long>>()
        for (cosigner in account.cosigners) {
            val claims = input.derivationPaths.values.filter { it.masterKeyFingerprint == cosigner.masterFingerprint }
            if (claims.isEmpty()) continue
            val valid = claims.mapNotNull { it.keyPath.addressUnder(cosigner.accountPath) }
            if (valid.isEmpty()) return false
            children += valid
        }
        return children.singleOrNull()?.let { paysWalletAt(it, input, config) } == true
    }

    companion object {
        private const val TAG = "MultisigChangeValidator"
    }
}
