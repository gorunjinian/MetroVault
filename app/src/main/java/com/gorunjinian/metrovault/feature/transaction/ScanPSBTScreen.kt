package com.gorunjinian.metrovault.feature.transaction

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.gorunjinian.metrovault.core.ui.components.MetroTopBar
import com.gorunjinian.metrovault.domain.service.scan.CompletedScan
import com.gorunjinian.metrovault.feature.scan.components.ScannerView
import com.gorunjinian.metrovault.feature.transaction.ScanPSBTViewModel.Stage
import com.gorunjinian.metrovault.feature.transaction.components.QrDensityButton
import com.gorunjinian.metrovault.feature.transaction.components.SignedPSBTDisplay
import com.gorunjinian.metrovault.feature.transaction.components.TransactionConfirmation

/**
 * PSBT scanning and signing: scan a PSBT in any supported QR format, review it, sign it, and show
 * the result as a QR again. [ScannerView] does the scanning and [ScanPSBTViewModel] the rest; this
 * file shows the stage it is at.
 *
 * @param takeScan Returns, once, the scan another screen opened this one with; null when there is none
 */
@Composable
fun ScanPSBTScreen(
    onBack: () -> Unit,
    takeScan: (() -> CompletedScan?)? = null,
    viewModel: ScanPSBTViewModel = viewModel()
) {
    val uiState by viewModel.uiState.collectAsState()
    val stage = uiState.stage

    LaunchedEffect(Unit) {
        viewModel.begin(takeScan?.invoke())
    }

    Scaffold(
        topBar = {
            MetroTopBar(
                title = "Sign PSBT",
                onBack = onBack,
                actions = {
                    if (stage is Stage.Signed) {
                        if (stage.showsFinalized) {
                            FinalizedBadge()
                            Spacer(modifier = Modifier.width(8.dp))
                        }
                        QrDensityButton(selected = uiState.density, onSelect = viewModel::setDensity)
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            when (stage) {
                // Blank for the moment until the screen knows whether a scan was handed over
                Stage.Starting -> {}

                is Stage.Scanning -> ScannerView(
                    onScan = viewModel::onScan,
                    errorMessage = stage.error,
                    modifier = Modifier.weight(1f)
                )

                Stage.Parsing -> ParsingIndicator()

                is Stage.Reviewing -> TransactionConfirmation(
                    psbtDetails = stage.details,
                    outputsWithType = stage.outputs,
                    isProcessing = stage.isSigning,
                    errorMessage = stage.error,
                    onSign = { viewModel.sign(trustWitnessUtxo = false) },
                    onSignAnyway = if (stage.signAnywayAvailable) {
                        { viewModel.sign(trustWitnessUtxo = true) }
                    } else {
                        null
                    },
                    onCancel = viewModel::scanAgain,
                    signBlockedReason = stage.signBlockedReason
                )

                is Stage.Signed -> SignedPSBTDisplay(
                    signedQRResult = stage.qr,
                    selectedFormat = uiState.outputFormat,
                    isLoading = stage.isDrawingQr,
                    errorMessage = stage.error,
                    alternativePathsUsed = stage.signing.alternativePathsUsed,
                    addressLookupFallbackUsed = stage.signing.usedAddressLookupFallback,
                    addressLookupInputIndices = stage.signing.addressLookupInputIndices,
                    refusals = stage.signing.refusals,
                    canFinalize = stage.canFinalize,
                    isFinalized = stage.showsFinalized,
                    onFinalize = { viewModel.showFinalized(true) },
                    onToggleView = { viewModel.showFinalized(!stage.showsFinalized) },
                    onFormatChange = viewModel::setOutputFormat,
                    onScanAnother = viewModel::scanAgain,
                    onDone = onBack
                )
            }
        }
    }
}

@Composable
private fun ParsingIndicator() {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            CircularProgressIndicator(
                modifier = Modifier.size(64.dp),
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(modifier = Modifier.height(16.dp))
            Text(
                text = "Parsing transaction...",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
    }
}

/** Marks the top bar while the QR shows the finalized transaction rather than the signed PSBT. */
@Composable
private fun FinalizedBadge() {
    Surface(
        color = MaterialTheme.colorScheme.tertiaryContainer,
        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
        shape = RoundedCornerShape(6.dp)
    ) {
        Text(
            text = "Finalized",
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold
        )
    }
}
