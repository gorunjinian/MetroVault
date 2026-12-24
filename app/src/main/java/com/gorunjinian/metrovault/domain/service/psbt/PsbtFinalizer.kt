package com.gorunjinian.metrovault.domain.service.psbt

import com.gorunjinian.metrovault.core.logging.AppLog
import com.gorunjinian.vaultovich.ByteVector
import com.gorunjinian.vaultovich.Input
import com.gorunjinian.vaultovich.OP_0
import com.gorunjinian.vaultovich.OP_PUSHDATA
import com.gorunjinian.vaultovich.Psbt
import com.gorunjinian.vaultovich.Script
import com.gorunjinian.vaultovich.ScriptElt
import com.gorunjinian.vaultovich.ScriptWitness
import com.gorunjinian.vaultovich.Transaction
import com.gorunjinian.vaultovich.byteVector
import com.gorunjinian.vaultovich.utils.Either
import com.gorunjinian.vaultovich.utils.flatMap

/** Turns a signed PSBT into the transaction to broadcast. */
internal object PsbtFinalizer {
    private const val TAG = "PsbtFinalizer"

    /**
     * The transaction [signed] makes, or why it makes none, worded for the log.
     *
     * Only signatures that verify are used ([PsbtSignatureVerifier]). A single-key input takes the
     * signature by the key its script pays to: the PSBT may carry others, and the writer sorts them
     * by key, so the first one could be anyone's. A multisig input takes m valid ones by keys of
     * its script, so one bad signature among more than m doesn't spoil the transaction.
     *
     * The extraction runs every input through standard script validation, so a success is a
     * transaction whose signatures verify.
     */
    fun finalizePsbt(signed: Psbt): Either<String, Transaction> = try {
        signed.inputs.indices
            // Every input is checked against the PSBT as signed: finalizing one drops its signatures
            .fold<Int, Either<String, Psbt>>(Either.Right(signed)) { psbt, index -> psbt.flatMap { finalizeInput(signed, it, index) } }
            .flatMap { psbt -> psbt.extract().transform({ "Failed to extract transaction: $it" }, { it }) }
    } catch (e: Exception) {
        AppLog.e(TAG, e) { "Exception during PSBT finalization: ${e.message}" }
        Either.Left("Finalization error: ${e.message}")
    }

    /** [psbt] with input [index] finalized from the signatures it has in [signed]. */
    private fun finalizeInput(signed: Psbt, psbt: Psbt, index: Int): Either<String, Psbt> {
        val input = signed.inputs[index].asSpent
        // BIP-174: "If the input has a PSBT_IN_SIGHASH_TYPE field, the Input Finalizer must
        // fail to finalize that input if any signature does not match the specified sighash type"
        if (PsbtSignatureVerifier.hasSignatureOfAnotherSighashType(input)) {
            return Either.Left("Input $index has a signature that doesn't use its sighash type")
        }
        val finalized = when (input) {
            is Input.WitnessInput.PartiallySignedWitnessInput ->
                witness(signed, index, input).map { psbt.finalizeWitnessInput(index, ScriptWitness(it)) }
            is Input.NonWitnessInput.PartiallySignedNonWitnessInput ->
                unlocking(signed, index, input.redeemScript).map { stack ->
                    psbt.finalizeNonWitnessInput(index, stack.map { if (it.isEmpty()) OP_0 else OP_PUSHDATA(it) })
                }
            is Input.PartiallySignedInputWithoutUtxo -> return Either.Left("Input $index missing UTXO data")
            is Input.WitnessInput.FinalizedWitnessInput,
            is Input.NonWitnessInput.FinalizedNonWitnessInput,
            is Input.FinalizedInputWithoutUtxo -> return Either.Right(psbt)
        }
        return finalized.flatMap { result -> result.transform({ "Failed to finalize input $index: $it" }, { it }) }
    }

    /** The witness of segwit [input]. vaultovich adds the scriptSig of one behind P2SH. */
    private fun witness(
        psbt: Psbt,
        index: Int,
        input: Input.WitnessInput.PartiallySignedWitnessInput,
    ): Either<String, List<ByteVector>> {
        val spent = runCatching { Script.parse(input.txOut.publicKeyScript) }.getOrNull()
            ?: return Either.Left("Failed to parse scriptPubKey for input $index")
        val witnessScript = input.witnessScript
        return when {
            Script.isPay2tr(spent) -> input.taprootKeySignature
                ?.takeIf { PsbtSignatureVerifier.verifiesKeyPathSignature(psbt, index) }
                ?.let { Either.Right(listOf(it)) }
                ?: Either.Left("Missing taproot signature for input $index")
            // P2WSH, native or behind P2SH
            witnessScript != null && (Script.isPay2wsh(spent) || Script.isPay2sh(spent)) -> unlocking(psbt, index, witnessScript)
            // P2WPKH, native or behind P2SH
            Script.isPay2wpkh(spent) || (Script.isPay2sh(spent) && input.redeemScript != null) -> unlocking(psbt, index, null)
            else -> Either.Left("Unsupported script type for input $index")
        }
    }

    /**
     * What unlocks input [index], in the order it is pushed. [script] is the witness or redeem script
     * that holds its keys, pushed last; null when the output itself pays to one key's hash.
     */
    private fun unlocking(psbt: Psbt, index: Int, script: List<ScriptElt>?): Either<String, List<ByteVector>> {
        val multisig = script?.let(MultisigScript::of)
        val pushes = if (multisig != null) {
            val valid = PsbtSignatureVerifier.multisigSignatures(psbt, index)
            val signatures = multisig.keys.mapNotNull(valid::get)
            if (signatures.size < multisig.required) {
                return Either.Left("Input $index: need ${multisig.required} valid signatures, have ${signatures.size}")
            }
            // OP_CHECKMULTISIG pops one element too many, which has to be empty
            listOf(ByteVector.empty) + signatures.take(multisig.required)
        } else {
            val (key, signature) = PsbtSignatureVerifier.singleKeySignature(psbt, index)
                ?: return Either.Left("Missing signature for input $index")
            listOf(signature, key.value)
        }
        return Either.Right(pushes + listOfNotNull(script?.let { Script.write(it).byteVector() }))
    }
}
