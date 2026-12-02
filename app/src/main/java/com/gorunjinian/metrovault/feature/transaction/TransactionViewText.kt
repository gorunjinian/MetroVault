package com.gorunjinian.metrovault.feature.transaction

import com.gorunjinian.metrovault.domain.service.bitcoin.TransactionInputDetails
import com.gorunjinian.metrovault.domain.service.bitcoin.TransactionLockTime
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** How far a scanned transaction is signed. Its signatures are there, not verified. */
enum class SigningState { SIGNED, PARTLY_SIGNED, UNSIGNED }

fun signingState(inputs: List<TransactionInputDetails>): SigningState {
    val signed = inputs.count { it.isSigned }
    return when (signed) {
        inputs.size -> SigningState.SIGNED
        0 -> SigningState.UNSIGNED
        else -> SigningState.PARTLY_SIGNED
    }
}

/** [signingState] in words, counting the inputs. */
fun signingSummary(inputs: List<TransactionInputDetails>): String {
    val signed = inputs.count { it.isSigned }
    val total = inputs.size
    return when {
        total == 1 -> if (signed == 1) "Its input is signed" else "Its input isn't signed"
        total == 2 && signed == 2 -> "Both inputs are signed"
        total == 2 && signed == 0 -> "Neither input is signed"
        signed == total -> "All $total inputs are signed"
        signed == 0 -> "None of its $total inputs are signed"
        else -> "$signed of $total inputs are signed"
    }
}

/** Why the view shows no fee and doesn't vouch for the signatures. */
const val TRANSACTION_LIMITS_NOTE =
    "The signatures aren't verified and the fee isn't shown: both need the coins this transaction " +
        "spends, which it doesn't include."

/** When the transaction may be mined, or "None". A lock time no input enforces says so. */
fun lockTimeText(lockTime: TransactionLockTime): String = when (lockTime) {
    TransactionLockTime.None -> "None"
    is TransactionLockTime.BlockHeight -> "Block ${lockTime.height}" + notEnforced(lockTime.enforced)
    is TransactionLockTime.Timestamp ->
        TIMESTAMP.format(Instant.ofEpochSecond(lockTime.epochSeconds)) + notEnforced(lockTime.enforced)
}

private fun notEnforced(enforced: Boolean) = if (enforced) "" else " (not enforced)"

private val TIMESTAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'").withZone(ZoneOffset.UTC)

/** The output an input spends, shortened: `a1b2c3d4…e5f6a7b8:0`. */
fun outpointText(txid: String, index: Long): String =
    if (txid.length <= 16) "$txid:$index" else "${txid.take(8)}…${txid.takeLast(8)}:$index"
