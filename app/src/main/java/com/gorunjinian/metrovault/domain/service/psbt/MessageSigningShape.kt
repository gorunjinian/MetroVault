package com.gorunjinian.metrovault.domain.service.psbt

import com.gorunjinian.vaultovich.ByteVector
import com.gorunjinian.vaultovich.Input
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
     * them back again. The second sentence says what [matches] looks for, so a spend that picked
     * up a coin worth 0 sat can be told from a request.
     */
    private const val MESSAGE_LEFT_OUT = "This PSBT is shaped like a message-signing request " +
        "(BIP-322), not a transaction, and it doesn't include the message it would sign, so the " +
        "message can't be shown. It pays no one (every output is an OP_RETURN worth 0 sat, so " +
        "everything it spends would go to the fee), it spends an input worth 0 sat, or it has version 0."

    /** Why Sign PSBT does not sign a PSBT that [matches], worded for the user. */
    const val REFUSAL = "$MESSAGE_LEFT_OUT Signing refused. To sign a message, ask the wallet that " +
        "made this request for one that includes the message, then scan it from Sign/Verify Message."

    /** Why Sign/Verify Message can't take a PSBT that [matches] but carries no message field. */
    const val NO_MESSAGE = "$MESSAGE_LEFT_OUT Ask the wallet that made this request for one that " +
        "includes the message."

    /**
     * Whether [psbt] is shaped like a BIP-322 `to_sign`. Any one of these is enough:
     *
     * - **Its version is 0,** which no relayed transaction has (Bitcoin Core's policy requires 1 or
     *   more). BIP-322's simple format uses it.
     * - **It pays only zero-value OP_RETURN outputs.** BIP-322 requires `to_sign` to have exactly
     *   one output, 0 sat to `OP_RETURN`, and every signature this app makes (SIGHASH_ALL, or
     *   SIGHASH_DEFAULT for taproot) commits to all outputs, so a coordinator can't declare them
     *   otherwise. That holds whichever input is the wallet's. BIP-322's full format may add inputs
     *   holding coins as proof of funds, and the wallet's coin can be one of them, next to a
     *   `to_spend` input that is the coordinator's own: the signature on the wallet's coin commits
     *   to the `to_spend` outpoint, and so to the message, but a BIP-143 signature does not commit
     *   to the amount the `to_spend` input declares. Such a transaction gives everything it spends
     *   to the fee, which Sign PSBT never needs to sign.
     * - **One of its inputs declares 0 sat,** as the `to_spend` input of every `to_sign` does. When
     *   that input is the wallet's it can't declare anything else: a segwit signature commits to
     *   the amount, and a legacy input's amount comes from the previous transaction, which its txid
     *   checks. This also catches a `to_sign` whose outputs pay someone, for a verifier that is lax
     *   about the outputs.
     *
     * A spend has version 1 or 2 and pays somebody. It rarely has an input worth 0 sat: such a coin
     * costs more to spend than it adds, and relay policy treats most 0-sat outputs as dust, but
     * someone can still have one mined to an address of the wallet. Sparrow's coin selectors skip a
     * group of coins whose effective value is not positive, and Sparrow groups coins by address by
     * default, so a 0-sat coin on an address that holds other coins can be selected with them. Sign
     * PSBT then refuses, and the user freezes that coin in Sparrow.
     *
     * A pay-to-anchor input is not counted: a CPFP of an anchor output spends one at 0 sat. It needs
     * no signature, and the signer never signs one: vaultovich reads a pay-to-anchor input as
     * already finalized, the signer skips finalized inputs, and `Psbt.sign` refuses one.
     */
    fun matches(psbt: Psbt): Boolean {
        val tx = psbt.global.tx
        if (tx.version == 0L) return true
        val spendsAZeroValueInput = psbt.inputs.any { input ->
            (input.witnessUtxo != null || input.nonWitnessUtxo != null) && !isPayToAnchor(input) &&
                runCatching { PsbtUtils.getInputValue(input) == 0L }.getOrDefault(false)
        }
        val paysNothing = tx.txOut.isNotEmpty() && tx.txOut.all { output ->
            output.amount == Satoshi(0) && output.publicKeyScript.toByteArray().firstOrNull() == OP_RETURN_BYTE
        }
        return spendsAZeroValueInput || paysNothing
    }

    private fun isPayToAnchor(input: Input): Boolean = PsbtUtils.getInputScriptPubKey(input) == PAY_TO_ANCHOR

    private val OP_RETURN_BYTE = Script.write(listOf(OP_RETURN))[0]

    /** `OP_1 <0x4e73>`, the pay-to-anchor output script, as vaultovich recognizes it. */
    private val PAY_TO_ANCHOR = ByteVector(Script.write(Script.pay2anchor))
}
