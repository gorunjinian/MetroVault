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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.gorunjinian.metrovault.core.ui.components.MetroTopBar
import com.gorunjinian.metrovault.domain.Wallet
import com.gorunjinian.metrovault.domain.service.scan.CompletedScan
import com.gorunjinian.metrovault.domain.service.scan.ScanAction
import com.gorunjinian.metrovault.domain.service.scan.ScanContext
import com.gorunjinian.metrovault.domain.service.scan.ScanRouter
import com.gorunjinian.metrovault.domain.service.scan.ScanWallet
import com.gorunjinian.metrovault.feature.scan.components.ScannerView

/**
 * The scanner behind the Scan buttons on Home and in a wallet. It reads any QR code the app knows,
 * [ScanRouter] decides what the code is for, and [onOpen] opens the screen that acts on it.
 * Whatever no screen takes is explained under the camera, which keeps scanning.
 *
 * @param inWallet Opened inside a wallet, which every action then targets
 * @param onOpen Opens the screen that takes the action, handing it the scan; false when none does
 */
@Composable
fun ScanScreen(
    wallet: Wallet,
    inWallet: Boolean,
    onBack: () -> Unit,
    onOpen: (ScanAction, CompletedScan) -> Boolean
) {
    val wallets by wallet.wallets.collectAsState()
    val router = remember(wallet) {
        // Only for warning that a scanned seed is already in the vault, which compares the seed
        // without a passphrase
        ScanRouter { words -> wallet.calculateFingerprint(words, passphrase = "") }
    }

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

    /** Opens the screen this scan is for; otherwise says why not and the camera keeps scanning. */
    fun handleScan(scan: CompletedScan): Boolean {
        val context = ScanContext(wallets.map { ScanWallet.of(it) }, activeWallet)
        val action = router.route(scan.payload, context)
        if (onOpen(action, scan)) return true
        errorMessage = action.unopenedMessage(scan.payload)
        return false
    }

    Scaffold(
        topBar = { MetroTopBar(title = "Scan QR Code", onBack = onBack) }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            if (isReady) {
                ScannerView(
                    onScan = { handleScan(it) },
                    errorMessage = errorMessage,
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}
