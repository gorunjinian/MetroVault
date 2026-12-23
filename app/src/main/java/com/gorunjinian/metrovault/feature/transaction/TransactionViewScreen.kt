package com.gorunjinian.metrovault.feature.transaction

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.gorunjinian.metrovault.R
import com.gorunjinian.metrovault.core.ui.components.InfoCard
import com.gorunjinian.metrovault.core.ui.components.InfoTone
import com.gorunjinian.metrovault.core.ui.components.MetroTopBar
import com.gorunjinian.metrovault.core.ui.components.SegmentedToggle
import com.gorunjinian.metrovault.domain.service.bitcoin.OutputDestination
import com.gorunjinian.metrovault.domain.service.bitcoin.TransactionDetails
import com.gorunjinian.metrovault.domain.service.bitcoin.TransactionInputDetails
import com.gorunjinian.metrovault.domain.service.bitcoin.TransactionOutputDetails
import com.gorunjinian.metrovault.domain.service.scan.CompletedScan
import com.gorunjinian.metrovault.feature.transaction.TransactionViewModel.Stage
import com.gorunjinian.metrovault.feature.transaction.components.OutputBadge
import com.gorunjinian.metrovault.feature.transaction.components.formatAmount

/**
 * A scanned raw transaction, decoded for reading: its inputs, its outputs (marked when they pay the
 * open wallet) and how far it is signed. "Show as QR" opens [TransactionQrScreen] on top, for
 * carrying it on to a device that broadcasts it; that screen shares this one's [viewModel]. Back
 * returns to where Scan was pressed.
 *
 * @param testnet The network the user picked on Home; null to use the open wallet's
 * @param onShowQr Opens the QR screen
 * @param takeScan Returns, once, the scan the scan screen opened this one with
 */
@Composable
fun TransactionViewScreen(
    testnet: Boolean?,
    onBack: () -> Unit,
    onShowQr: () -> Unit,
    takeScan: (() -> CompletedScan?)? = null,
    viewModel: TransactionViewModel = viewModel()
) {
    val uiState by viewModel.uiState.collectAsState()

    LaunchedEffect(Unit) {
        viewModel.begin(takeScan?.invoke(), testnet)
    }

    Scaffold(
        topBar = { MetroTopBar(title = "Transaction", onBack = onBack) }
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            when (val stage = uiState.stage) {
                is Stage.Showing -> TransactionDetailsView(stage, onShowQr = onShowQr, onDone = onBack)
                is Stage.Failed -> Column(modifier = Modifier.fillMaxSize()) {
                    InfoCard(
                        text = stage.message,
                        tone = InfoTone.Danger,
                        modifier = Modifier.padding(24.dp)
                    )
                    Spacer(modifier = Modifier.weight(1f))
                    DoneButton(onBack, Modifier.padding(horizontal = 24.dp, vertical = 16.dp))
                }
                Stage.Starting -> CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
            }
        }
    }
}

@Composable
private fun TransactionDetailsView(stage: Stage.Showing, onShowQr: () -> Unit, onDone: () -> Unit) {
    var showInSats by rememberSaveable { mutableStateOf(true) }
    val details = stage.details

    Column(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            SigningStatusCard(details.inputs)
            stage.walletNote?.let { InfoCard(text = it, tone = InfoTone.Neutral) }
            TxidCard(details.txid)
            SegmentedToggle(
                firstOption = "sats",
                secondOption = "BTC",
                isSecondSelected = !showInSats,
                onSelectFirst = { showInSats = true },
                onSelectSecond = { showInSats = false },
                modifier = Modifier.fillMaxWidth()
            )
            InputsCard(details.inputs)
            OutputsCard(details.outputs, showInSats)
            SummaryCard(details, stage.isTestnet, showInSats)
            Text(
                text = TRANSACTION_LIMITS_NOTE,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(onClick = onShowQr, modifier = Modifier.fillMaxWidth()) {
                Icon(
                    painter = painterResource(R.drawable.ic_qr_code_2),
                    contentDescription = null,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text("Show as QR")
            }
            DoneButton(onDone)
        }
    }
}

@Composable
private fun DoneButton(onDone: () -> Unit, modifier: Modifier = Modifier) {
    Button(onClick = onDone, modifier = modifier.fillMaxWidth()) {
        Text("Done")
    }
}

/** How far it is signed, in the colors of the key and address checks. */
@Composable
private fun SigningStatusCard(inputs: List<TransactionInputDetails>) {
    val scheme = MaterialTheme.colorScheme
    val (container, content, icon) = when (signingState(inputs)) {
        SigningState.SIGNED -> Triple(scheme.primaryContainer, scheme.onPrimaryContainer, R.drawable.ic_check_circle)
        SigningState.PARTLY_SIGNED -> Triple(scheme.tertiaryContainer, scheme.onTertiaryContainer, R.drawable.ic_warning)
        SigningState.UNSIGNED -> Triple(scheme.surfaceVariant, scheme.onSurfaceVariant, R.drawable.ic_info)
    }
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = container, contentColor = content)
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(painter = painterResource(icon), contentDescription = null, modifier = Modifier.size(32.dp), tint = content)
            Text(text = signingSummary(inputs), style = MaterialTheme.typography.titleMedium)
        }
    }
}

@Composable
private fun TxidCard(txid: String) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = "Transaction ID",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(text = txid, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
        }
    }
}

@Composable
private fun InputsCard(inputs: List<TransactionInputDetails>) {
    ListCard(title = "Inputs (${inputs.size})") {
        inputs.forEachIndexed { index, input ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = outpointText(input.previousTxid, input.previousIndex),
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.weight(1f)
                )
                if (input.isSigned) {
                    OutputBadge(
                        text = "SIGNED",
                        textColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        background = MaterialTheme.colorScheme.secondaryContainer
                    )
                } else {
                    OutputBadge(
                        text = "UNSIGNED",
                        textColor = MaterialTheme.colorScheme.onTertiaryContainer,
                        background = MaterialTheme.colorScheme.tertiaryContainer
                    )
                }
            }
            if (index < inputs.lastIndex) HorizontalDivider()
        }
    }
}

@Composable
private fun OutputsCard(outputs: List<TransactionOutputDetails>, showInSats: Boolean) {
    ListCard(title = "Outputs (${outputs.size})") {
        outputs.forEachIndexed { index, output ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) { OutputDestinationText(output) }
                Spacer(modifier = Modifier.width(12.dp))
                Text(
                    text = formatAmount(output.amountSats, showInSats),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Bold,
                    color = if (output.walletAddress != null) MaterialTheme.colorScheme.onSurfaceVariant
                    else MaterialTheme.colorScheme.onSurface
                )
            }
            if (index < outputs.lastIndex) HorizontalDivider()
        }
    }
}

/** Where an output's coins go: an address (marked when it's the open wallet's), data, or a bare script. */
@Composable
private fun OutputDestinationText(output: TransactionOutputDetails) {
    when (val destination = output.destination) {
        is OutputDestination.Address -> Row(verticalAlignment = Alignment.CenterVertically) {
            val walletAddress = output.walletAddress
            // Wraps, so long (P2WSH, P2TR) addresses stay fully visible
            Text(
                text = destination.address,
                style = MaterialTheme.typography.bodySmall,
                color = if (walletAddress != null) MaterialTheme.colorScheme.onSurfaceVariant
                else MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f, fill = false)
            )
            when {
                walletAddress == null -> {}
                walletAddress.isChange == true -> OutputBadge(
                    text = "CHANGE",
                    textColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    background = MaterialTheme.colorScheme.secondaryContainer
                )
                else -> OutputBadge(
                    text = "RECEIVE",
                    textColor = MaterialTheme.colorScheme.onTertiaryContainer,
                    background = MaterialTheme.colorScheme.tertiaryContainer
                )
            }
        }
        is OutputDestination.Data -> {
            DestinationLabel("Data (OP_RETURN), pays no one")
            Text(
                text = destination.text?.let { "\"$it\"" } ?: destination.hex.ifEmpty { "Empty" },
                style = MaterialTheme.typography.bodySmall,
                fontFamily = if (destination.text == null) FontFamily.Monospace else null
            )
        }
        is OutputDestination.Script -> {
            DestinationLabel("Script with no address")
            Text(
                text = destination.hex,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace
            )
        }
    }
}

@Composable
private fun DestinationLabel(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

@Composable
private fun SummaryCard(details: TransactionDetails, isTestnet: Boolean, showInSats: Boolean) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(text = "Summary", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
            SummaryRow("Total output", details.totalOutputSats?.let { formatAmount(it, showInSats) } ?: "Out of range")
            SummaryRow("Network", if (isTestnet) "Testnet" else "Mainnet")
            SummaryRow("Size", "${details.virtualSize} vB (${details.size} bytes)")
            SummaryRow("SegWit", if (details.isSegwit) "Yes" else "No")
            SummaryRow("Replaceable (RBF)", if (details.signalsRbf) "Yes" else "No")
            SummaryRow("Lock time", lockTimeText(details.lockTime))
            SummaryRow("Version", details.version.toString())
        }
    }
}

@Composable
private fun SummaryRow(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.End,
            modifier = Modifier.padding(start = 16.dp)
        )
    }
}

@Composable
private fun ListCard(title: String, content: @Composable () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(text = title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Spacer(modifier = Modifier.height(4.dp))
            content()
        }
    }
}
