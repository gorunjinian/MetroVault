package com.gorunjinian.metrovault.feature.wallet.details

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.viewmodel.compose.viewModel
import com.gorunjinian.metrovault.domain.service.file.PsbtFileExport
import com.gorunjinian.metrovault.feature.file.rememberSaveToFile
import com.gorunjinian.metrovault.R
import com.gorunjinian.metrovault.core.ui.components.InfoCard
import com.gorunjinian.metrovault.core.ui.components.InfoTone
import com.gorunjinian.metrovault.core.ui.components.MetroTopBar
import com.gorunjinian.metrovault.core.ui.components.SecureOutlinedTextField
import com.gorunjinian.metrovault.core.ui.components.SegmentedToggle
import com.gorunjinian.metrovault.core.ui.dialogs.WarningDialog
import com.gorunjinian.metrovault.core.util.SecurityUtils
import com.gorunjinian.metrovault.domain.service.scan.CompletedScan
import com.gorunjinian.metrovault.feature.scan.components.ScannerView
import com.gorunjinian.metrovault.feature.scan.textSummary
import com.gorunjinian.metrovault.feature.transaction.SigningSubject
import com.gorunjinian.metrovault.feature.transaction.components.QrDensityButton
import com.gorunjinian.metrovault.feature.transaction.components.SignedPSBTDisplay
import com.gorunjinian.metrovault.feature.transaction.components.WrongNetwork
import com.gorunjinian.vaultovich.MessageSigning

/**
 * Sign/Verify Message Screen.
 *
 * Sign messages with the wallet's keys (Electrum / BIP-137 / BIP-322) or verify signatures.
 * Silent-payment wallets are BIP-322 only, and sign via the watching wallet's message-PSBT QR:
 * scanning it only fills in the request (address + message) — the user reviews and presses Sign —
 * and the signed PSBT is then presented with [SignedPSBTDisplay], the same animated multi-format
 * QR display used by the Sign PSBT flow. All flow state and protocol calls live in
 * [SignMessageViewModel]; this file is UI only.
 *
 * @param verifyOnly Opened with no wallet (a signature scanned on Home), so it only verifies
 * @param takeScan Returns, once, the scan another screen opened this one with; null when there is none
 * @param pickSaveLocation Opens the file picker to save the signed message PSBT; null while PSBT files are off
 */

@Composable
fun SignMessageScreen(
    viewModel: SignMessageViewModel = viewModel(),
    onBack: () -> Unit,
    prefilledAddress: String? = null,
    verifyOnly: Boolean = false,
    takeScan: (() -> CompletedScan?)? = null,
    pickSaveLocation: ((PsbtFileExport) -> Boolean)? = null
) {
    val uiState by viewModel.uiState.collectAsState()

    val context = LocalContext.current

    LaunchedEffect(Unit) {
        viewModel.setVerifyOnly(verifyOnly)
        viewModel.applyPrefilledAddress(prefilledAddress)
        takeScan?.invoke()?.let { viewModel.onScanHandedOver(it) }
    }

    // Back closes the scanner, the network notice or the signed-PSBT display before leaving the
    // screen. The notice stays while the wallet is switching, which has to finish.
    val closeInnerScreen: (() -> Unit)? = when {
        uiState.isScanning -> viewModel::stopScanning
        uiState.wrongNetwork != null -> viewModel::dismissWrongNetwork
        uiState.showSignedPsbtDisplay -> ({ viewModel.setShowSignedPsbtDisplay(false) })
        else -> null
    }
    BackHandler(enabled = closeInnerScreen != null) { closeInnerScreen?.invoke() }

    Scaffold(
        topBar = {
            MetroTopBar(
                title = if (uiState.isScanning) {
                    if (uiState.scanTarget == MessageScanTarget.ADDRESS) {
                        "Scan Address QR"
                    } else {
                        "Scan Message QR"
                    }
                } else if (verifyOnly) {
                    "Verify Message"
                } else {
                    "Sign/Verify Message"
                },
                onBack = closeInnerScreen ?: onBack,
                actions = {
                    // QR density control, only while the signed message PSBT is displayed
                    if (uiState.showSignedPsbtDisplay && uiState.signedDrawing != null) {
                        QrDensityButton(selected = uiState.selectedDensity, onSelect = viewModel::setDensity)
                    }
                }
            )
        }
    ) { padding ->
        val signatureQRBitmap = uiState.signatureQRBitmap
        if (uiState.showSignatureQR && signatureQRBitmap != null) {
            SignatureQrDialog(
                bitmap = signatureQRBitmap,
                onDismiss = { viewModel.dismissSignatureQr() }
            )
        }

        val keyWarning = uiState.keyWarning
        if (uiState.confirmingKey && keyWarning != null) {
            WarningDialog(
                title = "Sign with a key outside this wallet?",
                message = keyWarning,
                confirmLabel = "Sign",
                onConfirm = viewModel::confirmKey,
                onDismiss = viewModel::cancelKeyConfirmation
            )
        }

        val wrongNetwork = uiState.wrongNetwork
        when {
            uiState.isScanning -> {
                ScannerView(
                    onScan = { scan ->
                        // Whatever it was, the form takes over: filled in, or showing why not.
                        viewModel.onScan(scan)
                        true
                    },
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(padding)
                )
            }

            wrongNetwork != null -> {
                WrongNetwork(
                    mismatch = wrongNetwork.mismatch,
                    subject = SigningSubject.MESSAGE,
                    isSwitching = wrongNetwork.isSwitching,
                    error = wrongNetwork.error,
                    onSwitch = viewModel::switchNetwork,
                    onCancel = viewModel::dismissWrongNetwork,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(padding)
                )
            }

            // The signed message PSBT, with the full format/playback controls of the PSBT flow.
            uiState.showSignedPsbtDisplay && uiState.signedDrawing != null -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(padding)
                ) {
                    SignedPSBTDisplay(
                        drawing = uiState.signedDrawing!!,
                        selectedFormat = uiState.selectedOutputFormat,
                        selectedDensity = uiState.selectedDensity,
                        errorMessage = uiState.signedQrError,
                        isLoading = uiState.isRegeneratingQR,
                        title = "Message Signed",
                        saveToFile = rememberSaveToFile(pickSaveLocation, uiState::fileToSave),
                        scanAnotherLabel = "Scan Another Message PSBT",
                        onFormatChange = { viewModel.setOutputFormat(it) },
                        onScanAnother = { viewModel.scanAnother() },
                        onDone = { viewModel.setShowSignedPsbtDisplay(false) }
                    )
                }
            }

            else -> {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(padding)
                        .padding(24.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    // Info Card
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceVariant
                        )
                    ) {
                        Text(
                            text = if (verifyOnly) {
                                "Verify a signature with the address, the message exactly as it was " +
                                "signed, and the signature."
                            } else if (uiState.isSilentPayment) {
                                "Verify signatures, or sign messages for your silent payment addresses by " +
                                "scanning the message-signing QR from the watching wallet."
                            } else {
                                "Sign messages to prove ownership of an address, or verify signatures from others."
                            },
                            modifier = Modifier.padding(16.dp),
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }

                    // Signature Format Toggle. SP wallets can only use BIP-322 — the ECDSA formats
                    // can't bind to their one-off taproot addresses.
                    val formats = MessageSigning.SignatureFormat.entries
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Signature Format",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        SegmentedToggle(
                            options = formats.map { it.displayName },
                            selectedIndex = formats.indexOf(uiState.signatureFormat),
                            onSelect = { viewModel.setSignatureFormat(formats[it]) },
                            compact = true,
                            itemEnabled = { index ->
                                !uiState.isSilentPayment || formats[index] == MessageSigning.SignatureFormat.BIP322
                            }
                        )
                    }

                    // A staged message-signing request awaiting the user's consent to sign. One for a
                    // key that isn't the wallet's own is shown in the warning colors, saying why.
                    val pendingSignRequest = uiState.pendingSignRequest
                    if (uiState.holdsRequest) {
                        Card(
                            colors = CardDefaults.cardColors(
                                containerColor = if (keyWarning != null) MaterialTheme.colorScheme.errorContainer
                                    else MaterialTheme.colorScheme.tertiaryContainer
                            )
                        ) {
                            Text(
                                text = "Message-signing request from the watching wallet. Review the " +
                                       "address and message below, then press Sign." +
                                       (pendingSignRequest?.let { "\nSigning key: ${it.displayPath}" } ?: "") +
                                       (uiState.pendingFileName?.takeIf { uiState.pendingMessagePsbt != null }
                                           ?.let { "\nFrom file: $it" } ?: "") +
                                       (keyWarning?.let { "\n\n$it" } ?: ""),
                                modifier = Modifier.padding(16.dp),
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (keyWarning != null) MaterialTheme.colorScheme.onErrorContainer
                                    else MaterialTheme.colorScheme.onTertiaryContainer
                            )
                        }
                    }

                    val message = uiState.messageInput
                    val review = remember(message, uiState.holdsRequest) {
                        MessageReview.of(message, isRequest = uiState.holdsRequest)
                    }

                    // A request's address and message are read, not edited: Clear All drops them
                    if (uiState.holdsRequest) {
                        ReviewCard(label = "Bitcoin Address", text = listOf(AnnotatedString(uiState.addressInput)))
                    } else {
                        // Address Input with QR Scanner
                        SecureOutlinedTextField(
                            value = uiState.addressInput,
                            onValueChange = { viewModel.setAddressInput(it) },
                            label = { Text("Bitcoin Address") },
                            modifier = Modifier.fillMaxWidth(),
                            // Wraps, so a long address stays fully visible
                            maxLines = 4,
                            enabled = !uiState.isProcessing,
                            trailingIcon = {
                                IconButton(
                                    onClick = { viewModel.startScanning(MessageScanTarget.ADDRESS) },
                                    enabled = !uiState.isProcessing
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_qr_code_scanner),
                                        contentDescription = "Scan QR"
                                    )
                                }
                            }
                        )

                        // Message Input (larger)
                        SecureOutlinedTextField(
                            value = uiState.messageInput,
                            onValueChange = { viewModel.setMessageInput(it) },
                            label = { Text("Message") },
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 120.dp),
                            minLines = 4,
                            // Grows with the message; one that may not fit is shown whole below
                            maxLines = MessageReview.FIELD_LINES,
                            enabled = !uiState.isProcessing,
                            supportingText = { Text(MessageReview.fieldNote(message)) }
                        )
                    }

                    review.text?.let { marked ->
                        if (review.hasHiddenParts) {
                            InfoCard(
                                text = "Parts of this message don't show on screen: hidden characters, or " +
                                    "spaces and line breaks. They are marked in [brackets] below, and the " +
                                    "signature covers them too.",
                                tone = InfoTone.Warning,
                                textStyle = MaterialTheme.typography.bodyMedium
                            )
                        }
                        ReviewCard(
                            label = if (uiState.holdsRequest) "Message" else "Message in full",
                            text = marked.annotated(
                                SpanStyle(color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.Bold)
                            ),
                            footer = textSummary(message)
                        )
                    }

                    // Signature Input
                    SecureOutlinedTextField(
                        value = uiState.signatureInput,
                        onValueChange = { viewModel.setSignatureInput(it) },
                        label = { Text("Signature") },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 2,
                        maxLines = 4,
                        enabled = !uiState.isProcessing,
                        trailingIcon = {
                            if (uiState.signatureInput.isNotBlank()) {
                                IconButton(
                                    onClick = {
                                        // Signatures are public — no auto-clear
                                        SecurityUtils.copyToClipboard(
                                            context = context,
                                            label = "Signature",
                                            text = uiState.signatureInput,
                                            sensitive = false
                                        )
                                    }
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_copy),
                                        contentDescription = "Copy signature"
                                    )
                                }
                            }
                        }
                    )

                    IconTextButton(
                        text = if (verifyOnly) "Scan Message QR" else "Sign by QR",
                        iconRes = R.drawable.ic_qr_code_scanner,
                        enabled = !uiState.isProcessing,
                        onClick = { viewModel.startScanning(MessageScanTarget.MESSAGE) }
                    )

                    // Re-showing a signature that came from elsewhere serves no one
                    if (!verifyOnly && uiState.signatureInput.isNotBlank()) {
                        IconTextButton(
                            text = "Show Signature QR",
                            iconRes = R.drawable.ic_qr_code_2,
                            enabled = !uiState.isProcessing,
                            onClick = { viewModel.showSignatureQr() }
                        )
                    }

                    // After signing a scanned message PSBT, the watching wallet needs the PSBT back.
                    if (uiState.signedDrawing != null) {
                        IconTextButton(
                            text = "Show Signed PSBT QR",
                            iconRes = R.drawable.ic_qr_code_2,
                            enabled = !uiState.isProcessing,
                            onClick = { viewModel.setShowSignedPsbtDisplay(true) }
                        )
                    }

                    if (uiState.errorMessage.isNotEmpty()) {
                        ResultCard(message = uiState.errorMessage, isSuccess = false)
                    }

                    if (uiState.successMessage.isNotEmpty()) {
                        ResultCard(message = uiState.successMessage, isSuccess = true)
                    }

                    Spacer(modifier = Modifier.weight(1f))

                    // Sign/Verify Button
                    Button(
                        onClick = { viewModel.signOrVerify() },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = (uiState.canVerify || (uiState.canSign && !verifyOnly)) && !uiState.isProcessing
                    ) {
                        if (uiState.isProcessing) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(24.dp),
                                color = MaterialTheme.colorScheme.onPrimary
                            )
                        } else {
                            Text(if (uiState.canVerify || verifyOnly) "Verify" else "Sign")
                        }
                    }

                    // Clear button
                    if (uiState.addressInput.isNotBlank() || uiState.messageInput.isNotBlank() ||
                        uiState.signatureInput.isNotBlank()
                    ) {
                        OutlinedButton(
                            onClick = { viewModel.clearAll() },
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !uiState.isProcessing
                        ) {
                            Text("Clear All")
                        }
                    }
                }
            }
        }
    }
}

/**
 * Text to read before signing, whole and in a fixed-width font: it wraps and never scrolls by itself,
 * so whatever it says is passed on the way to the Sign button. [text] comes in pieces that follow each
 * other line by line, since one very tall `Text` is cut off (see MarkedText.annotated).
 */
@Composable
private fun ReviewCard(label: String, text: List<AnnotatedString>, footer: String? = null) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Column {
                for (piece in text) {
                    Text(text = piece, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
                }
            }
            if (footer != null) {
                Text(
                    text = footer,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/** A full-width outlined button with a leading icon (the screen's recurring action shape). */
@Composable
private fun IconTextButton(
    text: String,
    iconRes: Int,
    enabled: Boolean,
    onClick: () -> Unit
) {
    OutlinedButton(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        enabled = enabled
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = null,
            modifier = Modifier.size(18.dp)
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(text)
    }
}

/**
 * How signing or verifying went, styled like Check Address's result: a check mark for a
 * signature made or found valid, a cross for anything that failed.
 */
@Composable
private fun ResultCard(message: String, isSuccess: Boolean) {
    val containerColor = if (isSuccess) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.errorContainer
    val contentColor = if (isSuccess) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onErrorContainer
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = containerColor)
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                painter = painterResource(if (isSuccess) R.drawable.ic_check_circle else R.drawable.ic_cancel),
                contentDescription = null,
                modifier = Modifier.size(32.dp),
                tint = contentColor
            )
            Text(
                text = message,
                style = MaterialTheme.typography.titleMedium,
                color = contentColor
            )
        }
    }
}

/** A dialog presenting the bare message signature as a QR code. */
@Composable
private fun SignatureQrDialog(
    bitmap: android.graphics.Bitmap,
    onDismiss: () -> Unit
) {
    Dialog(onDismissRequest = onDismiss) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surface
            )
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = "Signature QR Code",
                    style = MaterialTheme.typography.titleLarge
                )
                Spacer(modifier = Modifier.height(16.dp))
                Card(
                    modifier = Modifier.size(280.dp)
                ) {
                    Image(
                        bitmap = bitmap.asImageBitmap(),
                        contentDescription = "Signature QR Code",
                        modifier = Modifier.fillMaxSize()
                    )
                }
                Spacer(modifier = Modifier.height(16.dp))
                Text(
                    text = "Scan to verify the signature",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(16.dp))
                Button(
                    onClick = onDismiss,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Close")
                }
            }
        }
    }
}
