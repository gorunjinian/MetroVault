package com.gorunjinian.metrovault.domain.service.psbt

import com.gorunjinian.vaultovich.OP_RETURN
import com.gorunjinian.vaultovich.Psbt
import com.gorunjinian.vaultovich.Satoshi
import com.gorunjinian.vaultovich.Script

/**
 * The shape of a BIP-322 `to_sign` transaction, whose signature proves a message instead of
 * spending coins. The message is committed to only through the input's previous txid; the PSBT's
 * message field is a courtesy a coordinator can leave out, and Sign PSBT would then show a 0-sat
 * self-send and sign a message the user never saw. Only Sign Message, which recomputes `to_spend`
 * from the address and message it shows, may sign one.
 */
internal object MessageSigningShape {

    /**
     * What both screens meet: Sign PSBT turns away a PSBT that carries its message field as soon
     * as it is scanned, and Sign/Verify Message signs one, so a PSBT that [matches] reaches either
     * screen's refusal only without the field. Sending the user to the other screen would send
     * them back again.
     */
    private const val MESSAGE_LEFT_OUT = "This PSBT is shaped like a message-signing request " +
        "(BIP-322), not a transaction, and it doesn't include the message it would sign, so the " +
        "message can't be shown."

    /** Why Sign PSBT does not sign a PSBT that [matches], worded for the user. */
    const val REFUSAL = "$MESSAGE_LEFT_OUT Signing refused. To sign a message, ask the wallet that " +
        "made this request for one that includes the message, then scan it from Sign/Verify Message."

    /** Why Sign/Verify Message can't take a PSBT that [matches] but carries no message field. */
    const val NO_MESSAGE = "$MESSAGE_LEFT_OUT Ask the wallet that made this request for one that " +
        "includes the message."

    /**
     * Whether [psbt] is shaped like a BIP-322 `to_sign`: its transaction has version 0, which no
     * relayed transaction has (Bitcoin Core's policy requires 1 or more), or it pays only
     * zero-value OP_RETURN outputs and one of its inputs declares 0 sat. The second covers
     * BIP-322's full format, which allows other versions and may add inputs holding coins as proof
     * of funds: the `to_spend` input still declares 0 sat, since a segwit signature commits to the
     * amount and a verifier takes it from `to_spend`, whose output is worth 0. A spend has version
     * 1 or 2 and pays somebody, or spends only coins worth something, so it never matches.
     */
    fun matches(psbt: Psbt): Boolean {
        val tx = psbt.global.tx
        if (tx.version == 0L) return true
        val spendsAZeroValueInput = psbt.inputs.any { input ->
            (input.witnessUtxo != null || input.nonWitnessUtxo != null) &&
                runCatching { PsbtUtils.getInputValue(input) == 0L }.getOrDefault(false)
        }
        val paysNothing = tx.txOut.isNotEmpty() && tx.txOut.all { output ->
            output.amount == Satoshi(0) && output.publicKeyScript.toByteArray().firstOrNull() == OP_RETURN_BYTE
        }
        return spendsAZeroValueInput && paysNothing
    }

    private val OP_RETURN_BYTE = Script.write(listOf(OP_RETURN))[0]
}
