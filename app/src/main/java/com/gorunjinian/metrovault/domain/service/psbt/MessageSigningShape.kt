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

    /** Why Sign PSBT does not sign a PSBT that [matches], worded for the user. */
    const val REFUSAL = "This PSBT is shaped like a message-signing request (BIP-322), not a " +
        "transaction, and its message isn't shown here. Signing refused. To sign a message, scan " +
        "the request from Sign/Verify Message, which shows you the message first."

    /**
     * Whether [psbt] is shaped like a BIP-322 `to_sign`: its transaction has version 0, which no
     * relayed transaction has (Bitcoin Core's policy requires 1 or more), or its inputs all declare
     * 0 sat and its outputs are all zero-value OP_RETURN, so it spends and pays nothing. The second
     * covers BIP-322's full format, which allows other versions. A spend has version 1 or 2 and
     * inputs worth something, so it never matches.
     */
    fun matches(psbt: Psbt): Boolean {
        val tx = psbt.global.tx
        if (tx.version == 0L) return true
        val spendsNothing = psbt.inputs.isNotEmpty() && psbt.inputs.all { input ->
            (input.witnessUtxo != null || input.nonWitnessUtxo != null) &&
                runCatching { PsbtUtils.getInputValue(input) == 0L }.getOrDefault(false)
        }
        val paysNothing = tx.txOut.isNotEmpty() && tx.txOut.all { output ->
            output.amount == Satoshi(0) && output.publicKeyScript.toByteArray().firstOrNull() == OP_RETURN_BYTE
        }
        return spendsNothing && paysNothing
    }

    private val OP_RETURN_BYTE = Script.write(listOf(OP_RETURN))[0]
}
