package com.gorunjinian.metrovault.domain.service.psbt

import com.gorunjinian.metrovault.domain.service.bitcoin.OutputScripts
import com.gorunjinian.vaultovich.Psbt
import com.gorunjinian.vaultovich.Satoshi

/**
 * Transactions that can never be valid, so no signature is released for them. Signing one puts no
 * funds at risk on its own, but the review screen would show it with a negative fee or none, and a
 * careful signer refuses to sign SIGHASH_ALL over a transaction that makes no sense.
 *
 * Also refused, though a miner could include it: a transaction with an output whose script only
 * looks like an address's ([OutputScripts.isLookalike]). The review shows it as a non-standard
 * script, not as the address it resembles, but its coins go to no address: depending on the
 * script, anyone may be able to take them, or, for a version 0 witness program that is not 20 or
 * 32 bytes long, no one ever can.
 */
internal object TransactionValidity {

    private val MAX_MONEY = Satoshi.MAX_MONEY.sat

    /**
     * Why [psbt]'s transaction can never be valid, worded for the user, or null when nothing here
     * rules it out: it has no outputs (consensus rejects that, and every input would go to fees), its
     * outputs or its inputs add up to more than 21 million BTC, or its outputs are worth more than its
     * inputs. The inputs' declared amounts are used; when an input declares none, the input total is
     * unknown and only the output checks apply. An output whose script only looks like an address's
     * is refused here too.
     */
    fun invalidReason(psbt: Psbt): String? {
        val tx = psbt.global.tx
        if (tx.txOut.isEmpty()) return "the transaction has no outputs"
        val lookalike = tx.txOut.indexOfFirst { OutputScripts.isLookalike(it.publicKeyScript) }
        if (lookalike >= 0) {
            // A look-alike that is a witness program is one of version 0 with a length BIP-141 forbids
            return if (OutputScripts.witnessProgram(tx.txOut[lookalike].publicKeyScript) != null) {
                "output #$lookalike pays a version 0 witness program of the wrong length, which no one can ever spend"
            } else {
                "output #$lookalike pays a script that looks like an address but is not one"
            }
        }
        val totalOut = moneyTotal(tx.txOut.map { it.amount.toLong() })
            ?: return "the outputs add up to more than 21 million BTC"
        if (psbt.inputs.any { it.witnessUtxo == null && it.nonWitnessUtxo == null }) return null
        val amountsIn = runCatching { psbt.inputs.map { PsbtUtils.getInputValue(it) } }.getOrNull() ?: return null
        val totalIn = moneyTotal(amountsIn) ?: return "the inputs add up to more than 21 million BTC"
        return if (totalOut > totalIn) {
            "the outputs ($totalOut sat) are worth more than the inputs ($totalIn sat)"
        } else {
            null
        }
    }

    /**
     * The sum of [amounts], or null when it, or an amount (which the decoder already bounds), is
     * outside 0 to 21 million BTC, the range consensus allows. Checked term by term, so the sum cannot
     * overflow: `sumOf` would wrap, and about 4,400 outputs of 21 million BTC each would add up to a
     * negative total that passes the comparison with the inputs. The review screen's totals use it
     * too, so it never shows a wrapped total as an ordinary one.
     */
    fun moneyTotal(amounts: List<Long>): Long? {
        var total = 0L
        for (amount in amounts) {
            if (amount !in 0..MAX_MONEY) return null
            total += amount  // Both terms are at most MAX_MONEY
            if (total > MAX_MONEY) return null
        }
        return total
    }
}
