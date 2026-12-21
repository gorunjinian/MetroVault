package com.gorunjinian.metrovault.feature.wallet.details

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.gorunjinian.metrovault.core.ui.components.MetroTopBar
import com.gorunjinian.metrovault.data.model.AddressFormat
import com.gorunjinian.metrovault.data.model.DerivationPaths
import com.gorunjinian.metrovault.domain.Wallet
import kotlinx.coroutines.launch

/**
 * "Address Type & Network" screen — lets the user move a persisted single-seed wallet between
 * mainnet and testnet, and between the five address formats (Taproot / Native SegWit / Nested
 * SegWit / Legacy / Silent Payments), without re-importing the seed. The same seed backs every
 * choice; only the derivation path (and, for Silent Payments, the wallet's SP flag and cached
 * scan/spend pubkeys) changes.
 *
 * Each choice is a card, in a Network and an Address Type section told apart by the fill of the
 * active card. Tapping another card produces one [DerivationChange], which is confirmed in a single
 * dialog and applied by [Wallet.changeDerivation]. While it runs, the tapped card shows an inline
 * spinner and every card is disabled. Multisig and stateless wallets never reach this screen.
 */

@Composable
fun AddressTypeScreen(
    wallet: Wallet,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()

    val walletsList by wallet.wallets.collectAsState()
    val walletId = wallet.getActiveWalletId()
    val metadata = walletsList.find { it.id == walletId }
    val currentPath = metadata?.derivationPath ?: ""
    val activeAccount = metadata?.activeAccountNumber ?: 0
    val isTestnet = DerivationPaths.isTestnet(currentPath)
    val current = if (currentPath.isEmpty()) null else Derivation(AddressFormat.fromPath(currentPath), isTestnet)

    // The change awaiting confirmation. The highlighted cards stay bound to the persisted path, so
    // cancelling the dialog simply leaves them where they were.
    var pending by remember { mutableStateOf<DerivationChange?>(null) }
    // The change being applied while the wallet unloads and reloads.
    var inFlight by remember { mutableStateOf<DerivationChange?>(null) }
    val isSwitching = inFlight != null

    Scaffold(
        topBar = {
            MetroTopBar(
                title = "Address Type & Network",
                onBack = onBack
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            contentPadding = PaddingValues(vertical = 16.dp)
        ) {
            item {
                Text(
                    text = "Change the network and address format this wallet derives from. The same seed is " +
                        "used; only the derivation path and address format change. Accounts and " +
                        "their custom names are preserved.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            item { SectionTitle("Network") }

            items(items = NetworkOption.entries, key = { it.name }) { network ->
                val isActive = current?.testnet == network.testnet
                OptionCard(
                    title = network.title,
                    description = network.description,
                    isActive = isActive,
                    spinning = inFlight?.let { it.changesNetwork && it.to.testnet == network.testnet } == true,
                    enabled = !isSwitching && !isActive,
                    onClick = {
                        current?.let { pending = DerivationChange(it, it.copy(testnet = network.testnet)) }
                    },
                    activeFill = MaterialTheme.colorScheme.surfaceContainerHighest
                )
            }

            item { SectionTitle("Address Type") }

            items(items = FORMAT_ORDER, key = { it.name }) { format ->
                val isActive = current?.format == format
                OptionCard(
                    title = format.label(isTestnet),
                    description = DerivationPaths.account(format, activeAccount, isTestnet),
                    isActive = isActive,
                    spinning = inFlight?.let { !it.changesNetwork && it.to.format == format } == true,
                    enabled = !isSwitching && !isActive,
                    onClick = {
                        current?.let { pending = DerivationChange(it, it.copy(format = format)) }
                    },
                    activeFill = MaterialTheme.colorScheme.primaryContainer
                )
            }
        }
    }

    val change = pending
    if (change != null && walletId != null) {
        DerivationSwitchDialog(
            from = change.from,
            to = change.to,
            onConfirm = {
                inFlight = change
                pending = null
                scope.launch {
                    wallet.changeDerivation(walletId, change.to.format, change.to.testnet)
                    inFlight = null
                }
            },
            onDismiss = { pending = null }
        )
    }
}

/**
 * One tapped card: the wallet moves [from] its derivation [to] one with another network or another
 * format, never both. Keeps [from], since the wallet's own path changes while the switch still runs.
 */
private data class DerivationChange(val from: Derivation, val to: Derivation) {
    val changesNetwork: Boolean get() = from.testnet != to.testnet
}

/** The network cards, in display order. */
private enum class NetworkOption(val testnet: Boolean, val title: String, val description: String) {
    MAINNET(testnet = false, title = "Mainnet", description = "Real bitcoin"),
    TESTNET4(testnet = true, title = "Testnet4", description = "Test coins with no value"),
}

/** Display order of the address type cards. The four script types come first, Silent Payments last. */
private val FORMAT_ORDER = listOf(
    AddressFormat.NATIVE_SEGWIT,
    AddressFormat.LEGACY,
    AddressFormat.NESTED_SEGWIT,
    AddressFormat.TAPROOT,
    AddressFormat.SILENT_PAYMENTS,
)

@Composable
private fun SectionTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleLarge,
        modifier = Modifier.padding(top = 8.dp)
    )
}

/**
 * One selectable card: a title, a line beneath it (the account-level derivation path, for an address
 * format), a "Currently active" marker on the highlighted card, and an inline spinner while the
 * switch to this card is in flight. [activeFill] is a color of the theme's, which also gives the text on it.
 */
@Composable
private fun OptionCard(
    title: String,
    description: String,
    isActive: Boolean,
    spinning: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    activeFill: Color,
) {
    OutlinedCard(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick),
        colors = if (isActive) {
            CardDefaults.outlinedCardColors(
                containerColor = activeFill
            )
        } else {
            CardDefaults.outlinedCardColors()
        },
        border = if (isActive) {
            BorderStroke(2.dp, MaterialTheme.colorScheme.primary)
        } else {
            BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
        }
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium
                )
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (isActive && !spinning) {
                    Text(
                        text = "Currently active",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
            if (spinning) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp
                )
            }
        }
    }
}
