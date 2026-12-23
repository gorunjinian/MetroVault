package com.gorunjinian.metrovault.feature.transaction

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.gorunjinian.metrovault.core.ui.components.InfoCard
import com.gorunjinian.metrovault.core.ui.components.InfoTone
import com.gorunjinian.metrovault.core.ui.components.MetroTopBar
import com.gorunjinian.metrovault.core.ui.dialogs.PassphraseEntryDialog
import com.gorunjinian.metrovault.data.model.CosignerInfo
import com.gorunjinian.metrovault.domain.service.scan.CompletedScan
import com.gorunjinian.metrovault.domain.service.file.PsbtFileExport
import com.gorunjinian.metrovault.feature.file.FileProblem
import com.gorunjinian.metrovault.feature.file.rememberSaveToFile
import com.gorunjinian.metrovault.feature.scan.components.ScannerView
import com.gorunjinian.metrovault.feature.transaction.ScanPSBTViewModel.Stage
import com.gorunjinian.metrovault.feature.transaction.components.QrDensityButton
import com.gorunjinian.metrovault.feature.transaction.components.SignedPSBTDisplay
import com.gorunjinian.metrovault.feature.transaction.components.TransactionConfirmation
import com.gorunjinian.metrovault.feature.transaction.components.WrongNetwork

/**
 * PSBT scanning and signing: scan a PSBT in any supported QR format, review it, sign it, and show
 * the result as a QR again. [ScannerView] does the scanning and [ScanPSBTViewModel] the rest; this
 * file shows the stage it is at.
 *
 * @param takeScan Returns, once, the scan another screen opened this one with; null when there is none
 * @param pickSaveLocation Opens the file picker to save the signed result; null while PSBT files are off
 */
@Composable
fun ScanPSBTScreen(
    onBack: () -> Unit,
    takeScan: (() -> CompletedScan?)? = null,
    pickSaveLocation: ((PsbtFileExport) -> Boolean)? = null,
    viewModel: ScanPSBTViewModel = viewModel()
) {
    val uiState by viewModel.uiState.collectAsState()
    val stage = uiState.stage

    LaunchedEffect(Unit) {
        viewModel.begin(takeScan?.invoke())
    }

    // Leaving halfway would close the wallet without opening it again on the new network
    val isSwitching = (stage as? Stage.WrongNetwork)?.isSwitching == true
    BackHandler(enabled = isSwitching) {}

    Scaffold(
        topBar = {
            MetroTopBar(
                title = "Sign PSBT",
                onBack = { if (!isSwitching) onBack() },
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

                is Stage.Scanning -> if (uiState.openedFromFile) {
                    FileProblem(stage.error, onBack)
                } else {
                    ScannerView(
                        onScan = viewModel::onScan,
                        errorMessage = stage.error,
                        modifier = Modifier.weight(1f)
                    )
                }

                Stage.Parsing -> ParsingIndicator()

                is Stage.WrongNetwork -> WrongNetwork(
                    mismatch = stage.mismatch,
                    subject = SigningSubject.TRANSACTION,
                    isSwitching = stage.isSwitching,
                    error = stage.error,
                    onSwitch = viewModel::switchNetwork,
                    onCancel = if (uiState.openedFromFile) onBack else viewModel::scanAgain
                )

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
                    onCancel = if (uiState.openedFromFile) onBack else viewModel::scanAgain,
                    signBlockedReason = stage.signBlockedReason,
                    fileName = uiState.fileName
                )

                is Stage.ScanningCosignerSeed -> {
                    CosignerSeedStep(
                        stage = stage,
                        onScan = viewModel::onCosignerSeedScan,
                        onSignWithoutIt = viewModel::signWithoutCosignerSeed,
                        onCancel = viewModel::cancelCosignerSeed
                    )
                    if (stage.seedAwaitingPassphrase != null) {
                        PassphraseEntryDialog(
                            label = "",
                            originalFingerprint = "",
                            onDismiss = viewModel::cancelCosignerPassphrase,
                            onConfirm = { passphrase, _ -> viewModel.enterCosignerPassphrase(passphrase) },
                            calculateFingerprint = viewModel::cosignerSeedFingerprint,
                            prompt = "That seed isn't one of this wallet's keys on its own. " +
                                "If it has a BIP39 passphrase, enter it.",
                            note = expectedFingerprints(stage.review.cosignersToScan)
                        )
                    }
                }

                is Stage.Signed -> SignedPSBTDisplay(
                    saveToFile = rememberSaveToFile(pickSaveLocation, stage::fileToSave),
                    drawing = stage.drawing,
                    selectedFormat = uiState.outputFormat,
                    selectedDensity = uiState.density,
                    isLoading = stage.isDrawingQr,
                    errorMessage = stage.error,
                    alternativePathsUsed = stage.signing.alternativePathsUsed,
                    addressLookupFallbackUsed = stage.signing.addressLookupInputIndices.isNotEmpty(),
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

/** Which fingerprints the seed of [cosigners] has, as a line for the user. */
private fun expectedFingerprints(cosigners: List<CosignerInfo>): String {
    val fingerprints = cosigners.map { it.fingerprint.uppercase() }
    return if (fingerprints.size == 1) {
        "It should give fingerprint ${fingerprints.first()}."
    } else {
        "It should give one of ${fingerprints.joinToString(", ")}."
    }
}

/**
 * Asks for the seed of a cosigner the user keeps off the phone, after the review and before
 * signing. The seed signs this transaction and is dropped.
 */
@Composable
private fun ColumnScope.CosignerSeedStep(
    stage: Stage.ScanningCosignerSeed,
    onScan: (CompletedScan) -> Boolean,
    onSignWithoutIt: () -> Unit,
    onCancel: () -> Unit
) {
    val fingerprints = stage.review.cosignersToScan.map { it.fingerprint.uppercase() }
    val ask = if (fingerprints.size == 1) {
        "Scan the seed of key ${fingerprints.first()} to sign."
    } else {
        "Scan the seed of one of this wallet's keys you keep off this phone (${fingerprints.joinToString(", ")}) to sign."
    }
    InfoCard(
        text = "$ask It signs this transaction only and isn't saved.",
        tone = InfoTone.Info,
        modifier = Modifier.padding(16.dp)
    )

    when {
        stage.showsCamera -> ScannerView(
            onScan = onScan,
            errorMessage = stage.error,
            modifier = Modifier.weight(1f)
        )
        stage.isSigning -> Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                CircularProgressIndicator()
                Spacer(modifier = Modifier.height(16.dp))
                Text("Signing...", style = MaterialTheme.typography.bodyLarge)
            }
        }
        // The passphrase dialog is up
        else -> Spacer(modifier = Modifier.weight(1f))
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        if (stage.review.hasSavedKeys) {
            OutlinedButton(
                onClick = onSignWithoutIt,
                enabled = !stage.isSigning,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Sign With Saved Keys Only")
            }
        }
        TextButton(
            onClick = onCancel,
            enabled = !stage.isSigning,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Cancel")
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
