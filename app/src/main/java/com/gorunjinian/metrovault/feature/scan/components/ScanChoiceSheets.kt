package com.gorunjinian.metrovault.feature.scan.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.gorunjinian.metrovault.data.model.WalletMetadata
import com.gorunjinian.metrovault.domain.service.scan.ScanWallet
import com.gorunjinian.metrovault.feature.wallet.list.WalletBadges

/**
 * Lets the user pick the wallet a scan is for. Dismissing it picks nothing.
 *
 * @param message Why the user is choosing; shown as a warning when [isWarning]
 */
@Composable
fun WalletPickerSheet(
    message: String,
    isWarning: Boolean,
    wallets: List<WalletMetadata>,
    onPick: (walletId: String) -> Unit,
    onDismiss: () -> Unit
) {
    ScanChoiceSheet(title = "Choose a Wallet", onDismiss = onDismiss) {
        SheetMessage(message, isWarning)
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(wallets, key = { it.id }) { metadata ->
                WalletChoice(metadata, onClick = { onPick(metadata.id) })
            }
        }
    }
}

/**
 * Asks whether a scanned seed becomes a wallet in the vault or opens for this session only.
 *
 * @param duplicateMessage Set when the seed is already in the vault
 * @param onOpenExisting Opens the wallet already made from the seed; null when there is none
 */
@Composable
fun SeedImportSheet(
    duplicateMessage: String?,
    onImport: () -> Unit,
    onOpenStateless: () -> Unit,
    onOpenExisting: (() -> Unit)?,
    onDismiss: () -> Unit
) {
    ScanChoiceSheet(title = "Wallet Seed", onDismiss = onDismiss) {
        if (duplicateMessage != null) SheetMessage(duplicateMessage, isWarning = true)
        Text(
            text = "Import it as a new wallet, or open it for this session only without saving it.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Button(onClick = onImport, modifier = Modifier.fillMaxWidth()) {
            Text("Import Wallet")
        }
        OutlinedButton(onClick = onOpenStateless, modifier = Modifier.fillMaxWidth()) {
            Text("Open Stateless")
        }
        if (onOpenExisting != null) {
            TextButton(onClick = onOpenExisting, modifier = Modifier.fillMaxWidth()) {
                Text("Open Existing Wallet")
            }
        }
    }
}

/** Asks which network a scanned transaction is on, since a transaction doesn't say. */
@Composable
fun TransactionNetworkSheet(
    onPick: (testnet: Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    ScanChoiceSheet(title = "Choose a Network", onDismiss = onDismiss) {
        Text(
            text = "A raw transaction doesn't say which network it's on. Pick the one it's for, so its " +
                "addresses are written correctly.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Button(onClick = { onPick(false) }, modifier = Modifier.fillMaxWidth()) {
            Text("Mainnet")
        }
        OutlinedButton(onClick = { onPick(true) }, modifier = Modifier.fillMaxWidth()) {
            Text("Testnet")
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ScanChoiceSheet(
    title: String,
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        // Opens fully: the choices are short, and a half-open sheet would hide the last of them
        sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )
            content()
        }
    }
}

@Composable
private fun SheetMessage(message: String, isWarning: Boolean) {
    if (isWarning) {
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
        ) {
            Text(
                text = message,
                modifier = Modifier.padding(16.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer
            )
        }
    } else {
        Text(
            text = message,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

/** A wallet as its Home card shows it, without the shortcuts. */
@Composable
private fun WalletChoice(metadata: WalletMetadata, onClick: () -> Unit) {
    // Read from the cosigners for a multisig, whose derivation path is only a label
    val isTestnet = ScanWallet.of(metadata).isTestnet
    ElevatedCard(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = metadata.name,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                WalletBadges(
                    isTestnet = isTestnet,
                    isMultisig = metadata.isMultisig,
                    isSilentPayment = metadata.isSilentPayment
                )
            }
            if (!metadata.isMultisig && metadata.masterFingerprint.isNotEmpty()) {
                Text(
                    text = metadata.masterFingerprint.uppercase(),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Medium
                )
            }
        }
    }
}
