package com.gorunjinian.metrovault.feature.scan

import com.gorunjinian.metrovault.domain.service.scan.ChooseReason
import com.gorunjinian.metrovault.domain.service.scan.ScanAction
import com.gorunjinian.metrovault.domain.service.scan.WalletTarget

/**
 * What a scan read on Home needs before a screen can take it. Inside a wallet every action runs
 * against the open wallet, so none of this applies there.
 */
sealed interface HomeScanStep {
    /** Its screen needs no wallet: Import Multisig, verifying a signature, a key's details or text. */
    data object OpenNow : HomeScanStep

    /** Open this stored wallet, asking for its passphrase, then the action's screen in it. */
    data class OpenWallet(val walletId: String) : HomeScanStep

    /** The user picks one of [walletIds], which then opens as for [OpenWallet]. */
    data class PickWallet(val walletIds: List<String>, val reason: ChooseReason) : HomeScanStep

    /**
     * Import the seed for good or open it for this session only.
     *
     * @property existingWalletIds Stored wallets already made from this seed without a passphrase
     */
    data class ChooseSeedImport(val existingWalletIds: List<String>) : HomeScanStep

    /**
     * A raw transaction doesn't say which network it's on: the user picks one, and it opens with
     * no wallet, its outputs unmarked.
     */
    data object ChooseNetwork : HomeScanStep
}

/** What opening [this] from Home takes, or null when nothing on Home opens it yet. */
fun ScanAction.homeStep(): HomeScanStep? = when (this) {
    is ScanAction.SignPsbt -> target.homeStep()
    is ScanAction.SignMessagePsbt -> target.homeStep()
    is ScanAction.SignTextRequest -> target.homeStep()
    is ScanAction.CheckAddress -> target.homeStep()
    is ScanAction.CheckExtendedKeys -> target.homeStep()
    is ScanAction.VerifySignedMessage,
    is ScanAction.VerifySignature,
    is ScanAction.ImportMultisig,
    is ScanAction.ShowKeyDetails,
    is ScanAction.ShowText -> HomeScanStep.OpenNow
    is ScanAction.ImportSeed -> HomeScanStep.ChooseSeedImport(existingWalletIds)
    is ScanAction.ShowTransaction -> HomeScanStep.ChooseNetwork
    // No view for this yet
    is ScanAction.SilentPaymentAddressOwnership -> null
    // Explained under the camera instead
    is ScanAction.Unsupported,
    is ScanAction.Rejected -> null
}

private fun WalletTarget.homeStep(): HomeScanStep? = when (this) {
    is WalletTarget.Resolved -> HomeScanStep.OpenWallet(walletId)
    is WalletTarget.Choose -> HomeScanStep.PickWallet(walletIds, reason)
    // Only a scan read inside a wallet targets the open one
    WalletTarget.ActiveWallet -> null
}
