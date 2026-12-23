package com.gorunjinian.metrovault.feature.transaction

import com.gorunjinian.metrovault.core.util.NetworkUtils
import com.gorunjinian.metrovault.data.model.KeysElsewhere
import com.gorunjinian.metrovault.data.model.PsbtNetworkMismatch
import com.gorunjinian.metrovault.data.model.PsbtNetworkMismatch.OpenWallet

/** What a PSBT asks to be signed, for the wording of [PsbtNetworkMismatch]. */
enum class SigningSubject(internal val request: String, internal val signed: String) {
    TRANSACTION("transaction", "transaction"),
    MESSAGE("message request", "message"),
}

private val PsbtNetworkMismatch.network: String get() = NetworkUtils.name(isTestnet)
private val PsbtNetworkMismatch.walletNetwork: String get() = NetworkUtils.name(!isTestnet)

internal fun PsbtNetworkMismatch.title(subject: SigningSubject): String = "This ${subject.request} is for $network"

/** Why the open wallet can't sign it as it is, and what to do. */
internal fun PsbtNetworkMismatch.explanation(subject: SigningSubject): String = when (wallet) {
    OpenWallet.SINGLE_KEY -> when (val keys = elsewhere) {
        null -> "This wallet is set to $walletNetwork. Switch it to $network to review and sign this ${subject.signed}."
        is KeysElsewhere.OtherAccount ->
            "This wallet is set to $walletNetwork, and the ${subject.signed} spends from ${keys.description()}, " +
                "which the wallet isn't set to either. Switch it to $network first, then change that in " +
                "${keys.screens()}, and open the ${subject.signed} again."
        KeysElsewhere.OtherKey ->
            "This wallet is set to $walletNetwork, and it has no address for the key this ${subject.signed} " +
                "needs, which may be a multisig key." + openTheRightWallet()
    }
    OpenWallet.MULTISIG -> "This multisig wallet is set up on $walletNetwork, and a setup's network can't be " +
        "changed." + openTheRightWallet()
    OpenWallet.STATELESS -> "This wallet is open on $walletNetwork. To sign this ${subject.signed}, close the wallet " +
        "and open its seed again with Testnet turned ${if (isTestnet) "on" else "off"}."
}

/** Not said beside [otherWalletNote], which names that wallet. */
private fun PsbtNetworkMismatch.openTheRightWallet(): String =
    if (otherWallet == null) " Open the $network wallet it was made for, or import that wallet first." else ""

private fun KeysElsewhere.OtherAccount.description(): String =
    listOfNotNull(format?.let { "${it.displayName} addresses" }, account?.let { "account $it" }).joinToString(" of ")

private fun KeysElsewhere.OtherAccount.screens(): String = listOfNotNull(
    format?.let { "Address Type & Network" }, account?.let { "Different Accounts" }
).joinToString(" and ")

/** Names the saved wallet that can sign it already; null when there is none. */
internal fun PsbtNetworkMismatch.otherWalletNote(): String? =
    otherWallet?.let { "Your wallet \"$it\" is already on $network and can sign this." }

/** "Switch to Testnet", for the button. */
internal fun PsbtNetworkMismatch.switchLabel(): String = "Switch to ${network.replaceFirstChar { it.uppercase() }}"

/** What the confirmation adds to what switching changes. */
internal fun PsbtNetworkMismatch.switchNote(subject: SigningSubject): String =
    "The wallet stays on $network until you switch it back in Address Type & Network." +
        if (!isTestnet && subject == SigningSubject.TRANSACTION) "\n\nThis transaction spends real bitcoin." else ""

internal const val SWITCH_FAILED =
    "The wallet couldn't be switched. Go back, open the wallet again, and check its network before you retry."
