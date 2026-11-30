package com.gorunjinian.metrovault.feature.scan

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.gorunjinian.metrovault.R
import com.gorunjinian.metrovault.core.logging.AppLog
import com.gorunjinian.metrovault.core.ui.components.InfoCard
import com.gorunjinian.metrovault.core.ui.components.InfoTone
import com.gorunjinian.metrovault.core.ui.components.MetroTopBar
import com.gorunjinian.metrovault.data.model.BitcoinAddress
import com.gorunjinian.metrovault.domain.Wallet
import com.gorunjinian.metrovault.domain.service.scan.CompletedScan
import com.gorunjinian.metrovault.domain.service.scan.KeyCheck
import com.gorunjinian.metrovault.domain.service.scan.ScannedPayload
import com.gorunjinian.vaultovich.KeyPath
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** What the screen shows once the check has run. */
private sealed interface KeyCheckResult {
    /** @property firstAddresses The open wallet's own, to compare with the watch-only wallet's */
    class Checked(
        val wallet: CheckedWallet,
        val layout: KeyCheckLayout,
        val firstAddresses: FirstAddresses?
    ) : KeyCheckResult

    class Failed(val message: String) : KeyCheckResult
}

/** The open wallet's receive and change addresses at index 0. */
private class FirstAddresses(val receive: BitcoinAddress, val change: BitcoinAddress)

/**
 * Checks scanned extended public keys against the open single-sig wallet's seed and says, for
 * each, whether a watch-only wallet built from it would agree with this one. Opened by the scan
 * screen, which hands it the keys; Back returns to where Scan was pressed.
 *
 * @param takeScan Returns, once, the scan the scan screen opened this one with
 */
@Composable
fun KeyCheckScreen(
    wallet: Wallet,
    onBack: () -> Unit,
    takeScan: (() -> CompletedScan?)? = null
) {
    var result by remember { mutableStateOf<KeyCheckResult?>(null) }
    var showMore by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        val scan = takeScan?.invoke()
        // Deriving the paths to compare against takes a moment
        result = withContext(Dispatchers.Default) { checkKeys(wallet, scan) }
    }

    Scaffold(
        topBar = { MetroTopBar(title = "Check Key", onBack = onBack) }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                when (val current = result) {
                    null -> Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 48.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator()
                    }
                    is KeyCheckResult.Failed -> InfoCard(text = current.message, tone = InfoTone.Danger)
                    is KeyCheckResult.Checked -> {
                        val shown = current.layout.shown
                        shown.firstOrNull()?.let { KeyCheckCard(it, current.wallet) }
                        current.firstAddresses?.let { FirstAddressesCard(it) }
                        shown.drop(1).forEach { KeyCheckCard(it, current.wallet) }
                        val more = current.layout.more
                        if (more.isNotEmpty()) {
                            TextButton(
                                onClick = { showMore = !showMore },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(if (showMore) "Hide ${moreKeysLabel(more)}" else "Show ${moreKeysLabel(more)}")
                                Spacer(modifier = Modifier.width(8.dp))
                                Icon(
                                    painter = painterResource(
                                        if (showMore) R.drawable.ic_keyboard_arrow_up else R.drawable.ic_arrow_down
                                    ),
                                    contentDescription = null,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                            if (showMore) more.forEach { KeyCheckCard(it, current.wallet) }
                        }
                    }
                }
            }

            Button(
                onClick = onBack,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 16.dp)
            ) {
                Text("Done")
            }
        }
    }
}

/** Runs the check on the handed-over keys, or says why it can't. Call off the main thread. */
private fun checkKeys(wallet: Wallet, scan: CompletedScan?): KeyCheckResult {
    val payload = scan?.payload
        ?: return KeyCheckResult.Failed("There's no key to check. Scan one from this wallet's Scan button.")
    val keys = payload as? ScannedPayload.ExtendedKeys
        ?: return KeyCheckResult.Failed(payload.mismatchMessage("an extended public key"))
    return try {
        val checks = wallet.checkExtendedKeys(keys.keys)
            ?: return KeyCheckResult.Failed("Only a single-signature wallet with its seed can check a key.")
        val checked = CheckedWallet(
            name = wallet.getActiveWalletName(),
            accountPath = KeyPath(wallet.getActiveWalletDerivationPath()),
            fingerprint = wallet.getMasterFingerprint().orEmpty().lowercase()
        )
        KeyCheckResult.Checked(checked, arrangeKeyChecks(checks), firstAddresses(wallet))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // Never shown: release builds rename classes, and the text means nothing to the user
        AppLog.e("KeyCheckScreen", e) { "Checking keys failed" }
        KeyCheckResult.Failed("Couldn't check this key against this wallet.")
    }
}

/** Null when the wallet has no address list, which no wallet that can check a key lacks. */
private fun firstAddresses(wallet: Wallet): FirstAddresses? {
    val receive = wallet.generateAddresses(count = 1, offset = 0, isChange = false)?.firstOrNull() ?: return null
    val change = wallet.generateAddresses(count = 1, offset = 0, isChange = true)?.firstOrNull() ?: return null
    return FirstAddresses(receive, change)
}

/**
 * The open wallet's first receive and change addresses. A watch-only wallet built from a key that
 * matches shows the same ones, so comparing them on the coordinator confirms it end to end.
 */
@Composable
private fun FirstAddressesCard(addresses: FirstAddresses) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(text = "This Wallet's First Addresses", style = MaterialTheme.typography.titleMedium)
            Text(
                text = "The watch-only wallet should show the same ones.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
            AddressRow(label = "Receive", address = addresses.receive)
            AddressRow(label = "Change", address = addresses.change)
        }
    }
}

@Composable
private fun AddressRow(label: String, address: BitcoinAddress) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = address.derivationPath,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Text(
            text = address.address,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            fontFamily = FontFamily.Monospace
        )
    }
}

/** One key: the verdict with its icon, what would go wrong, then the key as it was written. */
@Composable
private fun KeyCheckCard(check: KeyCheck, wallet: CheckedWallet) {
    val verdict = check.verdict(wallet)
    val colors = verdict.tone.colors()
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = colors.container, contentColor = colors.content)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    painter = painterResource(colors.icon),
                    contentDescription = null,
                    modifier = Modifier.size(32.dp),
                    tint = colors.content
                )
                Text(text = verdict.title, style = MaterialTheme.typography.titleMedium)
            }
            Text(text = verdict.body, style = MaterialTheme.typography.bodyMedium)
            verdict.issues.forEach { issue ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(text = "•", style = MaterialTheme.typography.bodyMedium)
                    Text(text = issue, style = MaterialTheme.typography.bodyMedium)
                }
            }
            HorizontalDivider(
                modifier = Modifier.padding(vertical = 4.dp),
                color = colors.content.copy(alpha = 0.2f)
            )
            check.key.facts().forEach { fact -> FactRow(fact, colors.content) }
        }
    }
}

@Composable
private fun FactRow(fact: KeyFact, content: Color) {
    Row(verticalAlignment = Alignment.Top) {
        Text(
            text = fact.label,
            style = MaterialTheme.typography.labelMedium,
            color = content.copy(alpha = 0.7f),
            modifier = Modifier
                .width(72.dp)
                .padding(top = 2.dp)
        )
        Text(
            text = fact.value,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            fontFamily = if (fact.isCode) FontFamily.Monospace else null
        )
    }
}

private class ToneColors(val container: Color, val content: Color, val icon: Int)

@Composable
private fun KeyVerdictTone.colors(): ToneColors {
    val scheme = MaterialTheme.colorScheme
    return when (this) {
        KeyVerdictTone.MATCH -> ToneColors(scheme.primaryContainer, scheme.onPrimaryContainer, R.drawable.ic_check_circle)
        KeyVerdictTone.CAUTION -> ToneColors(scheme.tertiaryContainer, scheme.onTertiaryContainer, R.drawable.ic_warning)
        KeyVerdictTone.INFO -> ToneColors(scheme.surfaceVariant, scheme.onSurfaceVariant, R.drawable.ic_info)
        KeyVerdictTone.NOT_OURS -> ToneColors(scheme.errorContainer, scheme.onErrorContainer, R.drawable.ic_cancel)
        KeyVerdictTone.MISMATCH -> ToneColors(scheme.errorContainer, scheme.onErrorContainer, R.drawable.ic_warning)
    }
}
