package com.gorunjinian.metrovault.feature.scan

import com.gorunjinian.metrovault.domain.service.scan.ChooseReason
import com.gorunjinian.metrovault.domain.service.scan.ScanAction
import com.gorunjinian.metrovault.domain.service.scan.ScannedPayload

/** What the payload is, to follow "This QR code holds". */
val ScannedPayload.label: String
    get() = when (this) {
        is ScannedPayload.Psbt -> "a transaction to sign"
        is ScannedPayload.MessagePsbt, is ScannedPayload.SignRequest -> "a message-signing request"
        is ScannedPayload.Address -> "a Bitcoin address"
        is ScannedPayload.SilentPaymentAddress -> "a silent payment address"
        is ScannedPayload.SignedMessage -> "a signed message"
        is ScannedPayload.Signature -> "a signature"
        is ScannedPayload.Seed -> "a wallet seed"
        is ScannedPayload.MultisigSetup -> "a multisig setup"
        is ScannedPayload.ExtendedKeys -> "an extended public key"
        is ScannedPayload.RawTransaction -> "a finished transaction"
        is ScannedPayload.Text -> "plain text"
        is ScannedPayload.Invalid -> "unusable data"
    }

/**
 * Tells the user a scan isn't what the screen needs. A damaged payload explains itself instead.
 *
 * @param expected What the screen needs, with its article: "a transaction to sign"
 */
fun ScannedPayload.mismatchMessage(expected: String): String =
    if (this is ScannedPayload.Invalid) reason else "This QR code holds $label, not $expected."

/**
 * Shown under the scan screen's camera when no screen took [action], made from the scanned
 * [payload]: why the router refused it, where to scan it instead, or what the QR code holds.
 *
 * @param inWallet The scan screen was opened inside a wallet
 * @param fromFile The payload was read from a file, which the message then says instead
 */
fun ScanAction.unopenedMessage(payload: ScannedPayload, inWallet: Boolean, fromFile: Boolean): String {
    val message = unopenedMessage(payload, inWallet)
    // The router and the line below word every reason as being about a QR code
    return if (fromFile) message.replace("This QR code", "This file").replace("the scanner", "the app") else message
}

fun ScanAction.unopenedMessage(payload: ScannedPayload, inWallet: Boolean): String = when (this) {
    is ScanAction.Unsupported -> reason
    is ScanAction.Rejected -> invalid.reason
// Seeds are taken on Home only, by design, so this is no "yet"
    is ScanAction.ImportSeed if inWallet ->
        "This QR code holds a wallet seed. Scan it from Home to import it or open it stateless."

    else -> "This QR code holds ${payload.label}, which the scanner can't open here yet."
}

/**
 * The line above the wallet picker, saying why the user is choosing a wallet for [action].
 *
 * @param reason Why the router couldn't pick one itself
 */
fun pickerMessage(action: ScanAction, reason: ChooseReason): String {
    if (action is ScanAction.CheckExtendedKeys) return keyPickerMessage(action.keys.keys.size > 1, reason)
    val (subject, task) = when (action) {
        is ScanAction.SignPsbt -> "this transaction" to "sign it"
        is ScanAction.SignMessagePsbt, is ScanAction.SignTextRequest -> "this message-signing request" to "sign it"
        is ScanAction.CheckAddress -> "this address" to "check it"
        else -> "this QR code" to "take it"
    }
    return when (reason) {
        ChooseReason.SEVERAL_MATCH -> "Several of your wallets hold a key in $subject. Which one should $task?"
        ChooseReason.NO_MATCH -> "None of your wallets' keys appear in $subject. You can still pick one to try."
        ChooseReason.NOT_DETERMINABLE ->
            "${subject.replaceFirstChar { it.uppercase() }} doesn't say which wallet it's for. Which one should $task?"
    }
}

/** [pickerMessage] for extended keys, which are matched by the fingerprint their origin names. */
private fun keyPickerMessage(several: Boolean, reason: ChooseReason): String {
    val names = if (several) "these keys name" else "this key names"
    val them = if (several) "them" else "it"
    return when (reason) {
        ChooseReason.SEVERAL_MATCH -> "Several of your wallets have the fingerprint $names. Which one should check $them?"
        // The router shows such keys' own details instead of offering wallets to try
        ChooseReason.NO_MATCH -> "None of your wallets have the fingerprint $names. You can still pick one to check $them."
        ChooseReason.NOT_DETERMINABLE -> if (several) {
            "These keys don't say which wallet they're for. Which one should check them?"
        } else {
            "This key doesn't say which wallet it's for. Which one should check it?"
        }
    }
}

/**
 * Warns that a scanned seed is already saved, as the wallets named [walletNames]. Never says
 * "vault": that would hint that there is more than one.
 */
fun seedDuplicateMessage(walletNames: List<String>): String {
    val quoted = walletNames.map { "\"$it\"" }
    val names = if (quoted.size <= 1) {
        quoted.joinToString()
    } else {
        quoted.dropLast(1).joinToString() + " and " + quoted.last()
    }
    return "This seed is already saved as $names."
}

/**
 * What an address field takes from the payload, or null if it can't be an address. Plain text is
 * kept, so an address the classifier doesn't know still reaches the field for the user to see.
 */
val ScannedPayload.addressText: String?
    get() = when (this) {
        is ScannedPayload.Address -> address
        is ScannedPayload.SilentPaymentAddress -> address
        is ScannedPayload.Text -> text.trim()
        else -> null
    }
