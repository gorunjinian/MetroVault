package com.gorunjinian.metrovault.feature.transaction.components

import android.annotation.SuppressLint
import com.gorunjinian.metrovault.data.model.PsbtDetails
import com.gorunjinian.metrovault.data.model.PsbtOutput
import com.gorunjinian.metrovault.data.model.PsbtOutputOwnership
import com.gorunjinian.metrovault.domain.service.psbt.TransactionValidity

/**
 * Format satoshis to the specified unit with comma separators for thousands
 * @param satoshis The amount in satoshis
 * @param showInSats If true, display as sats with comma separators; if false, display as BTC
 * @return Formatted string with appropriate unit suffix
 */
@SuppressLint("DefaultLocale")
fun formatAmount(satoshis: Long, showInSats: Boolean): String {
    return if (showInSats) {
        // Format as sats with comma separators
        "%,d sats".format(satoshis)
    } else {
        // Format as BTC with proper decimal places
        val btc = satoshis / 100_000_000.0
        val formatted = String.format("%.8f", btc).trimEnd('0').trimEnd('.')
        "$formatted BTC"
    }
}

/**
 * Helper data class to track output type during display
 *
 * @property claimMismatch the PSBT claims this output for the wallet but its script does not
 *   derive from the wallet's keys; it is counted as sent and flagged
 * @property untrackedIndex the output pays the wallet, but at an address index no wallet scans;
 *   it is counted as sent and flagged
 */
data class OutputWithType(
    val output: PsbtOutput,
    val isOurAddress: Boolean,
    val isChangeAddress: Boolean?,
    val claimMismatch: Boolean = false,
    val untrackedIndex: Boolean = false
) {
    companion object {
        fun of(output: PsbtOutput, ownership: PsbtOutputOwnership): OutputWithType = when (ownership) {
            is PsbtOutputOwnership.Ours -> OutputWithType(output, isOurAddress = true, isChangeAddress = ownership.isChange)
            PsbtOutputOwnership.External -> OutputWithType(output, isOurAddress = false, isChangeAddress = false)
            PsbtOutputOwnership.ClaimMismatch ->
                OutputWithType(output, isOurAddress = false, isChangeAddress = false, claimMismatch = true)
            // Counted in "Sending": coins no wallet will find are as good as gone until searched for
            PsbtOutputOwnership.UntrackedIndex ->
                OutputWithType(output, isOurAddress = false, isChangeAddress = false, untrackedIndex = true)
        }
    }
}

/**
 * What the review shows as "Sending": the [outputs] that leave the wallet (neither change nor a
 * receive address of ours), summed as the signer sums amounts. Null past 21 million BTC, where
 * `sumOf` would wrap, and whenever [details]' amounts are out of range at all: the inputs, or our
 * own outputs, may be what overflows, and an ordinary "Sending" and total beside them would make
 * an impossible transaction look normal.
 */
internal fun sendingTotal(details: PsbtDetails, outputs: List<OutputWithType>): Long? =
    TransactionValidity.moneyTotal(outputs.filter { !it.isOurAddress }.map { it.output.value })
        ?.takeIf { details.amountsInRange }

/**
 * Whether the review says only the fee leaves the wallet: nothing is [sent][sendingTotal], and the
 * fee is known and verified. Not when it is unverified, since it is then what to check rather than
 * a reassurance, nor when it is 0: a real self-send pays one, and what moves nothing at all (a
 * message-signing request) is no self-send.
 */
internal fun isSelfSend(details: PsbtDetails, sending: Long?): Boolean {
    val fee = details.fee ?: return false
    return sending == 0L && details.feeVerified && fee > 0
}
