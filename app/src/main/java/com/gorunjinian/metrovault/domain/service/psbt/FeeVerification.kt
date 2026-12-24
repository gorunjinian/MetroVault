package com.gorunjinian.metrovault.domain.service.psbt

import com.gorunjinian.metrovault.data.model.InputSigningRefusal
import com.gorunjinian.vaultovich.Input
import com.gorunjinian.vaultovich.Psbt
import com.gorunjinian.vaultovich.Script

/**
 * Whether the fee shown for a PSBT is the fee its signatures can be spent with: the defence against
 * the BIP-143 fee attack (CVE-2020-14199), applied to the whole transaction rather than to the one
 * input being signed.
 *
 * A segwit v0 or legacy signature commits to the amount of its own input at most, so the fee shown,
 * worked out from the amount every input declares, holds only if each of those amounts is proven.
 * vaultovich's policy demands the previous transaction of the input it signs, and that is not
 * enough. A coordinator can present one of our coins as someone else's (a witness UTXO that lies
 * about its script and amount, or no UTXO data at all): it is skipped as not ours, and the fee is
 * computed from its false amount. Two rounds over the same transaction, each disguising the other
 * coin, yield two signatures that combine into a valid transaction paying whatever the disguise
 * hid. So once a non-taproot input is signed in a multi-input transaction, *every* input must carry
 * a previous transaction whose txid is the one its outpoint spends.
 *
 * Taproot inputs need no such rule. A BIP-341 signature with SIGHASH_DEFAULT or SIGHASH_ALL (the
 * only types MetroVault produces) commits to the amount and scriptPubKey of every input, so a
 * misstated input makes it invalid for the real transaction, and vaultovich will not produce one
 * unless every input declares the output it spends. Nor does a single input: its signature commits
 * to the only amount there is.
 */
internal object FeeVerification {

    /**
     * A [InputSigningRefusal.MissingPreviousTransaction] for each input of [psbt] whose amount is not
     * proven, when the inputs being signed require that: [signed], plus any input already refused
     * for its own missing previous transaction (one we would otherwise sign). Empty for a single
     * input, when only taproot inputs are signed, or when every amount is proven. Inputs already in
     * [refusals] for this reason are not repeated.
     */
    fun missingPreviousTransactions(
        psbt: Psbt,
        signed: List<Int>,
        refusals: List<InputSigningRefusal>,
    ): List<InputSigningRefusal> {
        val refused = refusals.filterIsInstance<InputSigningRefusal.MissingPreviousTransaction>().map { it.inputIndex }
        return unprovenInputs(psbt, signed + refused)
            .filter { it !in refused }
            .map { InputSigningRefusal.MissingPreviousTransaction(it) }
    }

    /**
     * Whether the fee worked out from the inputs' declared amounts can be shown as fact, i.e. no
     * signature of ours can end up in a transaction with a different fee. Which inputs are ours is
     * not known here, so every input counts as one we might sign: the fee is unverifiable when there
     * are several inputs, not all of them taproot, and one does not prove its amount.
     */
    fun isFeeVerifiable(psbt: Psbt): Boolean = unprovenInputs(psbt, psbt.inputs.indices.toList()).isEmpty()

    /** The inputs whose amount must be proven, given the inputs [signing], but is not. */
    private fun unprovenInputs(psbt: Psbt, signing: List<Int>): List<Int> {
        if (psbt.inputs.size < 2 || signing.all { isTaprootSpend(psbt, it) }) return emptyList()
        return psbt.inputs.indices.filterNot { provesAmount(psbt, it) }
    }

    /**
     * Whether input [index] spends a P2TR output, so our signature for it would be a BIP-341 one (see
     * the class comment). The output is its witness UTXO, or the one its outpoint names in its
     * previous transaction when it carries only that.
     */
    private fun isTaprootSpend(psbt: Psbt, index: Int): Boolean {
        val input = psbt.inputs[index]
        if (input !is Input.WitnessInput && !provesAmount(psbt, index)) return false
        val script = PsbtUtils.getInputScriptPubKey(input) ?: return false
        return runCatching { Script.isPay2tr(script) }.getOrDefault(false)
    }

    /**
     * Whether input [index] carries the previous transaction its outpoint spends, and the amount
     * shown for it (its witness UTXO, or output `outputIndex` of that transaction) is that output's.
     * The decoder already rejects a mismatch, but an [Input] can also be built in memory.
     */
    private fun provesAmount(psbt: Psbt, index: Int): Boolean {
        val input = psbt.inputs[index]
        val outPoint = psbt.global.tx.txIn[index].outPoint
        val prevTx = input.nonWitnessUtxo ?: return false
        if (prevTx.txid != outPoint.txid || outPoint.index !in 0L until prevTx.txOut.size) return false
        return when (input) {
            is Input.WitnessInput -> input.txOut == prevTx.txOut[outPoint.index.toInt()]
            is Input.NonWitnessInput -> input.outputIndex.toLong() == outPoint.index
            else -> false
        }
    }
}
