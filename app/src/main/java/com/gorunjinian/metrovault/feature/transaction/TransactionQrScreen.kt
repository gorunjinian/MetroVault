package com.gorunjinian.metrovault.feature.transaction

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.gorunjinian.metrovault.core.ui.components.MetroTopBar
import com.gorunjinian.metrovault.feature.transaction.TransactionViewModel.Stage
import com.gorunjinian.metrovault.feature.transaction.components.QrDensityButton
import com.gorunjinian.metrovault.feature.transaction.components.SignedPSBTDisplay

/**
 * A scanned raw transaction as a QR again, in the same view a signed transaction is shown in, for
 * carrying it on to a device that broadcasts it. Opened on top of [TransactionViewScreen], whose
 * [viewModel] it shares: the QR is drawn the first time and kept for later visits.
 *
 * @param onBack Back to the details
 * @param onDone Leaves the transaction, back to where Scan was pressed
 */
@Composable
fun TransactionQrScreen(
    viewModel: TransactionViewModel,
    onBack: () -> Unit,
    onDone: () -> Unit
) {
    val uiState by viewModel.uiState.collectAsState()
    val showing = uiState.stage as? Stage.Showing
    val drawing = showing?.drawing

    LaunchedEffect(Unit) {
        viewModel.ensureQr()
    }

    Scaffold(
        topBar = {
            MetroTopBar(
                title = "Transaction QR",
                onBack = onBack,
                actions = {
                    if (drawing != null) QrDensityButton(selected = uiState.density, onSelect = viewModel::setDensity)
                }
            )
        }
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            when {
                showing != null && drawing != null -> SignedPSBTDisplay(
                    drawing = drawing,
                    selectedFormat = uiState.outputFormat,
                    selectedDensity = uiState.density,
                    isLoading = showing.isDrawingQr,
                    errorMessage = showing.qrError,
                    title = "Raw Transaction",
                    qrDescription = "Transaction QR Code",
                    scanAnotherLabel = "Back to Details",
                    onFormatChange = viewModel::setOutputFormat,
                    onScanAnother = onBack,
                    onDone = onDone
                )
                else -> CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
            }
        }
    }
}
