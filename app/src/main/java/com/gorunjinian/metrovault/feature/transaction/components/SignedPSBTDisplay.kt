package com.gorunjinian.metrovault.feature.transaction.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.gorunjinian.metrovault.R
import com.gorunjinian.metrovault.core.qr.FileSaving
import com.gorunjinian.metrovault.core.qr.OutputFormat
import com.gorunjinian.metrovault.core.qr.QRDensity
import com.gorunjinian.metrovault.core.qr.QrDrawing
import com.gorunjinian.metrovault.core.qr.missingQrMessage
import com.gorunjinian.metrovault.core.ui.components.QrFrameCounter
import com.gorunjinian.metrovault.core.ui.components.QrPlaybackControls
import com.gorunjinian.metrovault.core.ui.components.rememberQrPlayback
import com.gorunjinian.metrovault.data.model.InputSigningRefusal
import com.gorunjinian.metrovault.feature.file.SaveToFile

/**
 * Display component for signed PSBT QR codes, also used to show a scanned raw transaction again.
 *
 * Supports:
 * - Single-frame QR codes
 * - Animated multi-frame QR codes with playback controls
 * - Multiple output formats (BC-URv1, BBQr, BC-URv2)
 * - Finalization for single-sig transactions
 *
 * Playback runs here; the screen owns which QR is drawn. QR density is picked with
 * [QrDensityButton] in the screen's top bar.
 *
 * @param drawing The QR, or why there is none: a message then stands in its place, with the format
 *   still to be picked
 * @param errorMessage Shown under the title when not empty, such as a finalization that failed
 * @param qrDescription What the QR holds, for screen readers
 * @param saveToFile Saving what is shown, the signed PSBT or the finalized transaction, to a file,
 *   with or without a QR; null on a screen that signed nothing
 */
@Composable
fun SignedPSBTDisplay(
    drawing: QrDrawing,
    selectedFormat: OutputFormat,
    selectedDensity: QRDensity,
    isLoading: Boolean = false,
    errorMessage: String = "",
    title: String = "Transaction Signed",
    qrDescription: String = "Signed PSBT QR Code",
    scanAnotherLabel: String = "Sign Another Transaction",
    alternativePathsUsed: List<String> = emptyList(),
    addressLookupFallbackUsed: Boolean = false,
    addressLookupInputIndices: List<Int> = emptyList(),
    refusals: List<InputSigningRefusal> = emptyList(),
    canFinalize: Boolean = false,
    isFinalized: Boolean = false,
    onFinalize: () -> Unit = {},
    onToggleView: () -> Unit = {},
    saveToFile: SaveToFile? = null,
    onFormatChange: (OutputFormat) -> Unit,
    onScanAnother: () -> Unit,
    onDone: () -> Unit
) {
    val qr = (drawing as? QrDrawing.Drawn)?.qr
    val missingQr = drawing.missingQrMessage(selectedFormat, selectedDensity, saveToFile?.fileSaving ?: FileSaving.NONE)
    val playback = rememberQrPlayback(qr)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Top
    ) {
        // Title - centered at top
        Text(
            text = title,
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.primary,
            fontWeight = FontWeight.Bold
        )
        
        // Finalized toggle - only show if can finalize (single-sig)
        if (canFinalize) {
            Spacer(modifier = Modifier.height(12.dp))
            
            Row(
                modifier = Modifier
                    .background(
                        MaterialTheme.colorScheme.surfaceVariant,
                        RoundedCornerShape(6.dp)
                    )
                    .padding(3.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Signed PSBT option
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .background(
                            if (!isFinalized) MaterialTheme.colorScheme.primary
                            else Color.Transparent
                        )
                        .clickable(enabled = !isLoading && isFinalized) { 
                            onToggleView() 
                        }
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "Signed",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (!isFinalized) MaterialTheme.colorScheme.onPrimary
                               else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                
                // Finalized option
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .background(
                            if (isFinalized) MaterialTheme.colorScheme.primary
                            else Color.Transparent
                        )
                        .clickable(enabled = !isLoading && !isFinalized) { 
                            onFinalize() 
                        }
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "Finalized",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (isFinalized) MaterialTheme.colorScheme.onPrimary
                               else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
        
        if (errorMessage.isNotEmpty()) {
            Spacer(modifier = Modifier.height(12.dp))
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.errorContainer
                )
            ) {
                Text(
                    text = errorMessage,
                    modifier = Modifier.padding(12.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onErrorContainer
                )
            }
        }

        // Alternative path warning card (Stage 2 fallback)
        if (alternativePathsUsed.isNotEmpty()) {
            Spacer(modifier = Modifier.height(12.dp))
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.tertiaryContainer
                )
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_warning),
                        contentDescription = "Warning",
                        modifier = Modifier.size(24.dp),
                        tint = MaterialTheme.colorScheme.onTertiaryContainer
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "Alternative Path Used",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onTertiaryContainer
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text  = "Signing used a different derivation path than specified in this wallet. " +
                               "This can happen when coordinator wallets convert paths.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onTertiaryContainer
                    )
                }
            }
        }

        // Address-lookup fallback warning card (Stage 3 fallback)
        //
        // Fires when Stage 1 (BIP-174 fingerprint match) missed for at least one
        // input and Stage 3 (script-derivation from the wallet's own seed) had to
        // rescue the signing. The PSBT is malformed in the sense that it doesn't
        // declare which of its inputs belong to this wallet via
        // PSBT_IN_BIP32_DERIVATION. Signing still succeeded (and the plan's Part 2
        // fix wrote the missing derivation fields back onto the signed output), but
        // the user's source wallet should be fixed — otherwise every future PSBT
        // from it will also hit this fallback, and hardware wallets using strict
        // fingerprint matching (Jade, Coldcard, etc.) will reject them entirely.
        if (addressLookupFallbackUsed) {
            Spacer(modifier = Modifier.height(12.dp))
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.tertiaryContainer
                )
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_warning),
                        contentDescription = "Warning",
                        modifier = Modifier.size(24.dp),
                        tint = MaterialTheme.colorScheme.onTertiaryContainer
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "PSBT Missing Key Origin",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onTertiaryContainer
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    val inputCount = addressLookupInputIndices.size
                    val inputsDescription = when {
                        inputCount == 0 -> "inputs"  // defensive; shouldn't happen
                        inputCount == 1 -> "input #${addressLookupInputIndices.first()}"
                        inputCount <= 5 -> "inputs #${addressLookupInputIndices.joinToString(", #")}"
                        else -> "$inputCount inputs"
                    }
                    Text(
                        text = "Signed $inputsDescription by address matching. " +
                                "Hardware wallets may reject this PSBT — re-import your wallet from the device.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onTertiaryContainer
                    )
                }
            }
        }

        // Some inputs belong to this wallet but were refused, so what is on screen is only a
        // PARTIAL signature. Without this the user would export it believing it complete, and only
        // find out when their coordinator refuses to broadcast.
        if (refusals.isNotEmpty()) {
            Spacer(modifier = Modifier.height(12.dp))
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.errorContainer
                )
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_warning),
                        contentDescription = "Warning",
                        modifier = Modifier.size(24.dp),
                        tint = MaterialTheme.colorScheme.onErrorContainer
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = if (refusals.size == 1) "1 Input Not Signed" else "${refusals.size} Inputs Not Signed",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onErrorContainer
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "This transaction is only partially signed and cannot be broadcast as-is.",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onErrorContainer
                    )
                    refusals.forEach { refusal ->
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = refusal.message,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        // Format selector toggle - bigger and centered
        Row(
            modifier = Modifier
                .background(
                    MaterialTheme.colorScheme.surfaceVariant,
                    RoundedCornerShape(12.dp)
                )
                .padding(6.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutputFormat.entries.forEach { format ->
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(
                            if (selectedFormat == format) MaterialTheme.colorScheme.primary
                            else Color.Transparent
                        )
                        .clickable { onFormatChange(format) }
                        .padding(horizontal = 16.dp, vertical = 10.dp)
                ) {
                    Text(
                        text = format.displayName,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = if (selectedFormat == format) FontWeight.Bold else FontWeight.Medium,
                        color = if (selectedFormat == format) MaterialTheme.colorScheme.onPrimary
                               else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        // QR Code Container - using square corners to avoid clipping QR edges
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f),
            shape = RectangleShape,
            color = Color.White
        ) {
            // Wrap in Box to ensure single root composable and fix UiComposable warning
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                if (isLoading) {
                    // Show loading indicator while regenerating QR for new format
                    CircularProgressIndicator(
                        modifier = Modifier.size(48.dp),
                        color = MaterialTheme.colorScheme.surfaceContainer
                    )
                } else if (missingQr != null) {
                    Text(
                        text = missingQr,
                        modifier = Modifier.padding(24.dp),
                        style = MaterialTheme.typography.bodyLarge,
                        textAlign = TextAlign.Center,
                        color = Color.Black // On the white the QR would have
                    )
                } else {
                    val displayBitmap = qr?.frames?.getOrNull(playback.frame)
                    if (displayBitmap != null) {
                        Image(
                            bitmap = displayBitmap.asImageBitmap(),
                            contentDescription = qrDescription,
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.FillBounds
                        )
                    } else {
                        // Placeholder while loading or if frame is null
                        CircularProgressIndicator(
                            modifier = Modifier.size(48.dp),
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }
        }
        
        // Frame counter and playback controls for animated QR
        if (qr?.isAnimated == true) {
            Spacer(modifier = Modifier.height(8.dp))
            QrPlaybackControls(playback)
            Spacer(modifier = Modifier.height(8.dp))
            QrFrameCounter(playback, qr.totalParts)
        }

        if (saveToFile is SaveToFile.Button) {
            Spacer(modifier = Modifier.height(12.dp))
            FilledTonalButton(
                onClick = saveToFile.save,
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_download),
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text("Save to File")
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        OutlinedButton(
            onClick = onScanAnother,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(scanAnotherLabel)
        }

        Spacer(modifier = Modifier.height(8.dp))

        Button(
            onClick = onDone,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Done")
        }
    }
}

/** The top-bar button for picking how dense the signed QR is drawn, with [selected] checked. */
@Composable
fun QrDensityButton(selected: QRDensity, onSelect: (QRDensity) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }) {
            Icon(
                painter = painterResource(R.drawable.ic_density),
                contentDescription = "QR Density"
            )
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false }
        ) {
            QRDensity.entries.forEach { density ->
                DropdownMenuItem(
                    text = { Text(density.displayName) },
                    onClick = {
                        expanded = false
                        if (density != selected) onSelect(density)
                    },
                    leadingIcon = if (density == selected) {
                        { Icon(painter = painterResource(R.drawable.ic_check), contentDescription = null) }
                    } else null
                )
            }
        }
    }
}
