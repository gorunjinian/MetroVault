package com.gorunjinian.metrovault.domain.service.silentpayments

import com.gorunjinian.metrovault.core.logging.AppLog
import com.gorunjinian.metrovault.data.model.InputSigningRefusal
import com.gorunjinian.metrovault.data.model.SpSpendingError
import com.gorunjinian.metrovault.domain.service.psbt.PsbtUtils
import com.gorunjinian.metrovault.domain.service.psbt.hasSilentPaymentTweak
import com.gorunjinian.metrovault.domain.service.psbt.isFinalized
import com.gorunjinian.vaultovich.Input
import com.gorunjinian.vaultovich.PrivateKey
import com.gorunjinian.vaultovich.Psbt
import com.gorunjinian.vaultovich.Script
import com.gorunjinian.vaultovich.UpdateFailure
import com.gorunjinian.vaultovich.utils.Either

/**
 * Story B receive-side signer: signs PSBT inputs that spend a silent-payment output we received.
 *
 * Each such input carries `PSBT_IN_SP_TWEAK` (`t_k`, or `t_k + label` mod n) and is signed with
 * `d = (b_spend + tweak) mod n`. vaultovich does it (`Psbt.signSilentPaymentInput`, BIP-376): it signs
 * only when `d·G` is the output's own key, only as SIGHASH_DEFAULT or SIGHASH_ALL, and only when the
 * spend key the PSBT declares, if any, is the one given. It leaves two things to the caller, both met
 * here: the key is the wallet's own spend key, never one picked because the PSBT names it, and every
 * input's output is known, since a taproot signature commits to them all.
 */
object SilentPaymentReceiveSigner {
    private const val TAG = "SilentPaymentReceiveSigner"

    /**
     * Whether any input of [psbt] still to be signed spends a received silent payment. A finalized one
     * needs nothing from us; BIP-376 has the finalizer remove its tweak, but one may have kept it.
     */
    fun hasSilentPaymentTweaks(psbt: Psbt): Boolean = psbt.inputs.any(::isToSign)

    private fun isToSign(input: Input): Boolean = !input.isFinalized && input.hasSilentPaymentTweak

    /**
     * Signs every input that spends a received silent payment using the wallet's spend private key.
     * Returns the PSBT with those inputs signed, or a typed error (the first one encountered).
     */
    fun signTweakedInputs(psbt: Psbt, spendPrivateKey: PrivateKey): Either<SpSpendingError, Psbt> {
        if (!hasSilentPaymentTweaks(psbt)) return Either.Left(SpSpendingError.NoTweakInputs)
        psbt.inputs.indexOfFirst { PsbtUtils.spentOutput(it) == null }.takeIf { it >= 0 }?.let {
            return Either.Left(SpSpendingError.MissingUtxo(it))
        }

        var result = psbt
        psbt.inputs.forEachIndexed { index, input ->
            if (!isToSign(input)) return@forEachIndexed
            if (PsbtUtils.getInputScriptPubKey(input)?.let { Script.pay2trOutputKey(it) } == null) {
                return Either.Left(SpSpendingError.InputNotTaproot(index))
            }
            result = when (val signed = result.signSilentPaymentInput(spendPrivateKey, index)) {
                is Either.Right -> signed.value.psbt
                is Either.Left -> return Either.Left(errorFrom(index, signed.value))
            }
            AppLog.d(TAG) { "Signed silent-payment receive input $index" }
        }
        return Either.Right(result)
    }

    /**
     * [failure] as the user reads it. For a taproot input that isn't finalized, vaultovich gives
     * `CannotSignInput` only when the tweak or the declared spend key doesn't go with the wallet's.
     */
    private fun errorFrom(index: Int, failure: UpdateFailure): SpSpendingError {
        AppLog.w(TAG) { "Silent-payment receive input $index not signed: $failure" }
        return if (failure is UpdateFailure.CannotSignInput) SpSpendingError.SpendKeyMismatch(index)
        else SpSpendingError.Refused(InputSigningRefusal.from(index, failure))
    }
}
