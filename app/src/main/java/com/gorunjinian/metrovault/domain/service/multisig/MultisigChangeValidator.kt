package com.gorunjinian.metrovault.domain.service.multisig

import com.gorunjinian.metrovault.core.logging.AppLog
import com.gorunjinian.metrovault.data.model.MultisigConfig
import com.gorunjinian.metrovault.domain.service.psbt.AddressIndexBound
import com.gorunjinian.metrovault.domain.service.psbt.PsbtUtils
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
        return Result.Valid
    }

    companion object {
        private const val TAG = "MultisigChangeValidator"
    }
}
