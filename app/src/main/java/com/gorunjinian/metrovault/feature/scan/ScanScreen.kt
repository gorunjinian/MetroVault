package com.gorunjinian.metrovault.feature.scan

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.gorunjinian.metrovault.core.ui.components.MetroTopBar
import com.gorunjinian.metrovault.core.ui.dialogs.PassphrasePrompt
import com.gorunjinian.metrovault.core.ui.dialogs.rememberPassphrasePromptState
import com.gorunjinian.metrovault.domain.Wallet
import com.gorunjinian.metrovault.domain.service.scan.ChooseReason
import com.gorunjinian.metrovault.domain.service.scan.CompletedScan
import com.gorunjinian.metrovault.domain.service.scan.ScanAction
import com.gorunjinian.metrovault.domain.service.scan.ScanContext
import com.gorunjinian.metrovault.domain.service.scan.ScanRouter
import com.gorunjinian.metrovault.domain.service.scan.ScanWallet
import com.gorunjinian.metrovault.feature.file.FileProblem
import com.gorunjinian.metrovault.feature.home.LoadingDialog
import com.gorunjinian.metrovault.feature.scan.components.ScannerView
import com.gorunjinian.metrovault.feature.scan.components.SeedImportSheet
import com.gorunjinian.metrovault.feature.scan.components.TransactionNetworkSheet
import com.gorunjinian.metrovault.feature.scan.components.WalletPickerSheet
import kotlinx.coroutines.launch

/** The wallets a Home scan could go to, and what picking one does. */
private class WalletPicker(
    val message: String,
    val isWarning: Boolean,
    val walletIds: List<String>,
    val onPick: (walletId: String) -> Unit
)

/** A scanned seed waiting for the user to import it or open it stateless. No toString: it holds the words. */
private class SeedChoice(val scan: CompletedScan, val existingWalletIds: List<String>)

/**
 * The scanner behind the Scan buttons on Home and in a wallet. It reads any QR code the app knows,
 * [ScanRouter] decides what the code is for, and the screen that acts on it replaces this one.
 *
 * - **In a wallet**, every action runs against the open wallet.
 * - **On Home**, a wallet action opens the wallet the scan names, or the one the user picks, once
 *   its passphrase is in ([HomeScanStep]). A seed asks whether to import it or open it stateless,
 *   and a raw transaction which network it's on. Backing out of any of these returns to Home.
 *
 * Whatever no screen takes is explained under the camera, which keeps scanning.
 *
 * @param inWallet Opened inside a wallet, which every action then targets
 * @param takeScan Returns, once, the PSBT opened from a file that this screen was opened with; null
 *   to scan. It is routed as one scanned here, but the camera never starts: what can't be opened is
 *   explained in its place. Asking for the camera's permission would lock the app again.
 * @param onOpen Opens the screen that takes the action, handing it the scan: in the wallet open
 *   now, or with no wallet for an action that needs none. False when no screen takes it.
 * @param onImportSeed Opens the import wizard, or the stateless one, with the scanned seed
 * @param onShowTransaction Opens the scanned transaction, with no wallet, on the network picked
 * @param onOpenWallet Opens Wallet Details for the wallet open now
 */
@Composable
fun ScanScreen(
    wallet: Wallet,
    inWallet: Boolean,
    takeScan: (() -> CompletedScan?)? = null,
    onBack: () -> Unit,
    onOpen: (ScanAction, CompletedScan) -> Boolean,
    onImportSeed: (stateless: Boolean, scan: CompletedScan) -> Unit,
    onShowTransaction: (testnet: Boolean, scan: CompletedScan) -> Unit,
    onOpenWallet: () -> Unit
) {
    val wallets by wallet.wallets.collectAsState()
    val isLoading by wallet.isLoading.collectAsState()
    val router = remember(wallet) {
        // Only for warning that a scanned seed is already in the vault, which compares the seed
        // without a passphrase
        ScanRouter { words -> wallet.calculateFingerprint(words, passphrase = "") }
    }
    val passphrasePrompt = rememberPassphrasePromptState(wallet)
    val scope = rememberCoroutineScope()

    // In a wallet, the camera waits for the wallet as it's loaded, which takes a moment to read
    var activeWallet by remember { mutableStateOf<ScanWallet?>(null) }
    var isReady by remember { mutableStateOf(!inWallet) }
    LaunchedEffect(Unit) {
        if (inWallet) {
            activeWallet = wallet.getActiveScanWallet()
            isReady = true
        }
    }

    var errorMessage by remember { mutableStateOf("") }
    // A scan the camera accepted stops it; a new key starts it again when that scan led nowhere
    var cameraKey by remember { mutableIntStateOf(0) }
    var picker by remember { mutableStateOf<WalletPicker?>(null) }
    var seedChoice by remember { mutableStateOf<SeedChoice?>(null) }
    // A raw transaction waiting for the user to say which network it's on
    var networkChoice by remember { mutableStateOf<CompletedScan?>(null) }

    /** Back to scanning, saying why the last scan went nowhere. */
    fun resumeScanning(message: String) {
        picker = null
        seedChoice = null
        networkChoice = null
        errorMessage = message
        cameraKey++
    }

    /** Opens the stored wallet [walletId] once its passphrase is in, then runs [then]. */
    fun openWallet(walletId: String, then: () -> Unit) {
        picker = null
        val metadata = wallets.firstOrNull { it.id == walletId }
            ?: return resumeScanning("That wallet no longer exists.")
        passphrasePrompt.open(metadata, onCancel = onBack) {
            scope.launch {
                if (wallet.openWallet(walletId)) then() else resumeScanning("Couldn't open \"${metadata.name}\".")
            }
        }
    }

    /** Opens the screen this scan is for; otherwise says why not and the camera keeps scanning. */
    fun handleScan(scan: CompletedScan): Boolean {
        val context = ScanContext(wallets.map { ScanWallet.of(it) }, activeWallet)
        val action = router.route(scan.payload, context)
        val unopened = action.unopenedMessage(scan.payload, inWallet, scan.fromFile)
        // In a wallet, nothing is left to choose: the action's screen opens in it straight away
        val step = if (inWallet) HomeScanStep.OpenNow else action.homeStep()
        if (step == null) {
            errorMessage = unopened
            return false
        }
        val openScreen = { if (!onOpen(action, scan)) resumeScanning(unopened) }
        when (step) {
            HomeScanStep.OpenNow -> if (!onOpen(action, scan)) {
                errorMessage = unopened
                return false
            }
            is HomeScanStep.OpenWallet -> openWallet(step.walletId, openScreen)
            is HomeScanStep.PickWallet -> picker = WalletPicker(
                message = pickerMessage(action, step.reason),
                isWarning = step.reason == ChooseReason.NO_MATCH,
                walletIds = step.walletIds,
                onPick = { walletId -> openWallet(walletId, openScreen) }
            )
            is HomeScanStep.ChooseSeedImport -> seedChoice = SeedChoice(scan, step.existingWalletIds)
            HomeScanStep.ChooseNetwork -> networkChoice = scan
        }
        errorMessage = ""
        return true
    }

    LaunchedEffect(Unit) {
        if (takeScan == null) return@LaunchedEffect
        val scan = takeScan()
        if (scan == null) onBack() else handleScan(scan)
    }

    Scaffold(
        topBar = { MetroTopBar(title = if (takeScan == null) "Scan QR Code" else "Open PSBT", onBack = onBack) }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            if (takeScan != null) {
                if (errorMessage.isNotEmpty()) FileProblem(errorMessage, onBack)
            } else if (isReady) {
                key(cameraKey) {
                    ScannerView(
                        onScan = { handleScan(it) },
                        errorMessage = errorMessage,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
    }

    picker?.let { current ->
        WalletPickerSheet(
            message = current.message,
            isWarning = current.isWarning,
            wallets = wallets.filter { it.id in current.walletIds },
            onPick = current.onPick,
            onDismiss = onBack
        )
    }

    seedChoice?.let { choice ->
        val existing = wallets.filter { it.id in choice.existingWalletIds }
        SeedImportSheet(
            duplicateMessage = if (existing.isEmpty()) null else seedDuplicateMessage(existing.map { it.name }),
            onImport = {
                seedChoice = null
                onImportSeed(false, choice.scan)
            },
            onOpenStateless = {
                seedChoice = null
                onImportSeed(true, choice.scan)
            },
            onOpenExisting = if (existing.isEmpty()) null else {
                {
                    seedChoice = null
                    if (existing.size == 1) {
                        openWallet(existing.single().id, onOpenWallet)
                    } else {
                        picker = WalletPicker(
                            message = "Which wallet should open?",
                            isWarning = false,
                            walletIds = existing.map { it.id },
                            onPick = { walletId -> openWallet(walletId, onOpenWallet) }
                        )
                    }
                }
            },
            onDismiss = onBack
        )
    }

    networkChoice?.let { scan ->
        TransactionNetworkSheet(
            onPick = { testnet ->
                networkChoice = null
                onShowTransaction(testnet, scan)
            },
            onDismiss = onBack
        )
    }

    PassphrasePrompt(passphrasePrompt)

    if (isLoading) LoadingDialog()
}
