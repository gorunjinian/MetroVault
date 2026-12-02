package com.gorunjinian.metrovault.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavHostController
import androidx.navigation.NavOptionsBuilder
import com.gorunjinian.metrovault.data.model.WalletFeature
import com.gorunjinian.metrovault.data.model.WalletKind
import com.gorunjinian.metrovault.data.model.WalletProfile
import com.gorunjinian.metrovault.domain.service.scan.CompletedScan
import com.gorunjinian.metrovault.domain.service.scan.ScanAction
import com.gorunjinian.metrovault.domain.service.scan.ScanHandoff

/** Set on a screen's entry by [navigateWithScan]. */
private const val SCAN_TICKET = "scanTicket"

/**
 * Open [route] and hand its screen [scan], to use as if its own camera had read it. The scan waits
 * in [handoff]; the new entry carries only the ticket for it.
 */
fun NavHostController.navigateWithScan(
    route: String,
    scan: CompletedScan,
    handoff: ScanHandoff,
    builder: NavOptionsBuilder.() -> Unit = {}
) {
    val ticket = handoff.put(scan)
    navigate(route, builder)
    currentBackStackEntry?.savedStateHandle?.set(SCAN_TICKET, ticket)
}

/**
 * How this entry's screen takes the scan it was opened with: the first call returns it, later ones
 * return null. Null when the screen was opened without a scan.
 */
@Composable
internal fun NavBackStackEntry.rememberScanTaker(handoff: ScanHandoff): (() -> CompletedScan?)? =
    remember(this) {
        savedStateHandle.get<String>(SCAN_TICKET)?.let { ticket -> { handoff.take(ticket) } }
    }

/**
 * The screen that takes [this] action when it was scanned in a wallet with [profile], or null when
 * no screen takes it yet. Wallet features go through [routeFor], so a scan can't reach a screen
 * the wallet doesn't offer.
 */
internal fun ScanAction.screenIn(profile: WalletProfile): String? = when (this) {
    is ScanAction.SignPsbt -> WalletFeature.SIGN_PSBT.routeFor(profile)
    // Sign/Verify Message shows a message-signing PSBT's message before signing it
    is ScanAction.SignMessagePsbt,
    is ScanAction.SignTextRequest,
    is ScanAction.VerifySignedMessage,
    is ScanAction.VerifySignature -> WalletFeature.SIGN_MESSAGE.routeFor(profile)
    is ScanAction.CheckAddress -> WalletFeature.CHECK_ADDRESS.routeFor(profile)
    is ScanAction.ImportMultisig -> Screen.ImportMultisig.route
    // Derived from the seed, so only a single-sig wallet can check a key (the router agrees)
    is ScanAction.CheckExtendedKeys -> Screen.KeyCheck.createRoute().takeIf { profile.kind == WalletKind.SINGLE_SIG }
    // Read with the open wallet's network, marking the outputs that pay it
    is ScanAction.ShowTransaction -> Screen.ViewTransaction.createRoute()
    // Need no wallet. The router shows key details only on Home, but they'd read the same here.
    is ScanAction.ShowKeyDetails -> Screen.KeyCheck.createRoute(details = reason)
    is ScanAction.ShowText -> Screen.ScannedText.route
    // No screen for this yet
    is ScanAction.SilentPaymentAddressOwnership -> null
    // Taken on Home only
    is ScanAction.ImportSeed -> null
    // Explained under the camera instead
    is ScanAction.Unsupported,
    is ScanAction.Rejected -> null
}

/**
 * The screen that takes [this] action with no wallet open (scanned on Home), or null when it needs
 * one. Agrees with [com.gorunjinian.metrovault.feature.scan.HomeScanStep.OpenNow].
 */
internal fun ScanAction.screenWithoutWallet(): String? = when (this) {
    is ScanAction.ImportMultisig -> Screen.ImportMultisig.route
    // Verifying needs only the address, the message and the signature
    is ScanAction.VerifySignedMessage,
    is ScanAction.VerifySignature -> Screen.SignMessage.createRoute(verifyOnly = true)
    // Read from the scan alone
    is ScanAction.ShowKeyDetails -> Screen.KeyCheck.createRoute(details = reason)
    is ScanAction.ShowText -> Screen.ScannedText.route
    // These need a wallet
    is ScanAction.SignPsbt,
    is ScanAction.SignMessagePsbt,
    is ScanAction.SignTextRequest,
    is ScanAction.CheckAddress,
    is ScanAction.CheckExtendedKeys,
    is ScanAction.SilentPaymentAddressOwnership -> null
    // Asked first on Home (how to import a seed, which network a transaction is on)
    is ScanAction.ImportSeed,
    is ScanAction.ShowTransaction,
    is ScanAction.Unsupported,
    is ScanAction.Rejected -> null
}
