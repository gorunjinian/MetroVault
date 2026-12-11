package com.gorunjinian.metrovault.feature.transaction

import androidx.compose.ui.res.painterResource
import com.gorunjinian.metrovault.R
import com.gorunjinian.metrovault.core.ui.components.MetroTopBar
import com.gorunjinian.metrovault.data.model.BitcoinAddress
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.gorunjinian.metrovault.domain.Wallet
import com.gorunjinian.metrovault.domain.service.bitcoin.OutputScripts
import com.gorunjinian.metrovault.domain.service.util.BitcoinUtils
import com.gorunjinian.metrovault.core.ui.components.SecureOutlinedTextField
import com.gorunjinian.metrovault.domain.service.scan.CompletedScan
import com.gorunjinian.metrovault.domain.service.scan.ScannedPayload
import com.gorunjinian.metrovault.feature.scan.addressText
import com.gorunjinian.metrovault.feature.scan.components.InlineScanner
import com.gorunjinian.metrovault.feature.scan.mismatchMessage
import com.gorunjinian.vaultovich.BlockHash
import com.gorunjinian.vaultovich.ByteVector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * - Now actually scans 1000 addresses (500 receive + 500 change) as promised
 * - Scans in batches of 100 to avoid memory issues
 * - Runs on IO dispatcher to prevent UI blocking
 * - Shows progress indicator with current scan status
 * - Early exit when match is found for better performance
 */

private const val ADDRESSES_TO_SCAN = 500  // Per type (receive/change) = 1000 total
private const val BATCH_SIZE = 100

/** @param takeScan Returns, once, the scan another screen opened this one with; null when there is none */

@Composable
fun CheckAddressScreen(
    wallet: Wallet,
    onBack: () -> Unit,
    takeScan: (() -> CompletedScan?)? = null
) {
    var addressInput by remember { mutableStateOf("") }
    var isChecking by remember { mutableStateOf(false) }
    var checkResult by remember { mutableStateOf<BitcoinAddress?>(null) }
    var errorMessage by remember { mutableStateOf("") }
    var scanProgress by remember { mutableStateOf("") }
    var isScanning by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    /** Takes the address from a scan; otherwise says why not and the camera keeps scanning. */
    fun handlePayload(payload: ScannedPayload): Boolean {
        val address = payload.addressText
        if (address == null) {
            errorMessage = payload.mismatchMessage("an address")
            return false
        }
        addressInput = address
        errorMessage = ""
        isScanning = false
        return true
    }

    LaunchedEffect(Unit) {
        takeScan?.invoke()?.let { handlePayload(it.payload) }
    }

    Scaffold(
        topBar = {
            MetroTopBar(
                title = "Check Address",
                onBack = onBack
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Text(
                text = "Verify Address Ownership",
                style = MaterialTheme.typography.headlineSmall
            )

            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant
                )
            ) {
                Text(
                    text = "Enter a Bitcoin address to check if it belongs to your wallet. This will scan the first ${ADDRESSES_TO_SCAN * 2} addresses (${ADDRESSES_TO_SCAN} receive + $ADDRESSES_TO_SCAN change).",
                    modifier = Modifier.padding(16.dp),
                    style = MaterialTheme.typography.bodyMedium
                )
            }

            SecureOutlinedTextField(
                value = addressInput,
                onValueChange = { addressInput = it },
                label = { Text("Bitcoin Address") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                enabled = !isChecking && !isScanning
            )

            OutlinedButton(
                onClick = { isScanning = true },
                modifier = Modifier.fillMaxWidth(),
                enabled = !isChecking && !isScanning
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_qr_code_scanner),
                    contentDescription = null,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text("Scan Address QR Code")
            }

            // QR Scanner view
            if (isScanning) {
                InlineScanner(
                    onScan = { handlePayload(it.payload) },
                    onCancel = { isScanning = false }
                )
            }

            if (checkResult != null) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer
                    )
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
                                painter = painterResource(R.drawable.ic_check_circle),
                                contentDescription = null,
                                modifier = Modifier.size(32.dp),
                                tint = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                            Text(
                                text = "This address belongs to your wallet",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        }

                        HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

                        Text(
                            text = "Address Index: ${checkResult!!.index}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                        Text(
                            text = "Type: ${if (checkResult!!.isChange) "Change" else "Receive"} address",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                        Text(
                            text = "Path: ${checkResult!!.derivationPath}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                    }
                }
            }

            if (errorMessage.isNotEmpty()) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer
                    )
                ) {
                    Row(
                        modifier = Modifier.padding(16.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_cancel),
                            contentDescription = null,
                            modifier = Modifier.size(32.dp),
                            tint = MaterialTheme.colorScheme.onErrorContainer
                        )
                        Text(
                            text = errorMessage,
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.weight(1f))

            if (isChecking) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        text = scanProgress.ifEmpty { "Checking address..." },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Button(
                onClick = {
                    scope.launch {
                        isChecking = true
                        checkResult = null
                        errorMessage = ""
                        scanProgress = "Starting scan..."

                        val address = addressInput.trim()

                        // Compared as output scripts, never as text: Base58 is case-sensitive, so a
                        // string that differs from one of ours only in case is another address (or
                        // none at all)
                        val chainHash = withContext(Dispatchers.Default) {
                            BitcoinUtils.getChainHash(wallet.isActiveWalletTestnet())
                        }
                        val target = OutputScripts.scriptOf(address, chainHash)

                        // FIX: Actually scan 1000 addresses as promised
                        val match = target?.let {
                            withContext(Dispatchers.Default) {
                                scanForAddress(wallet, it, chainHash) { progress ->
                                    scanProgress = progress
                                }
                            }
                        }

                        when {
                            target == null ->
                                errorMessage = "This is not a valid Bitcoin address for this wallet's network"
                            match != null -> checkResult = match
                            else ->
                                errorMessage = "This address does not belong to your wallet (scanned ${ADDRESSES_TO_SCAN * 2} addresses)"
                        }

                        scanProgress = ""
                        isChecking = false
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                enabled = addressInput.isNotBlank() && !isChecking
            ) {
                Text("Check Address")
            }
        }
    }
}

/**
 * Scans receive and change addresses in batches to find a match.
 * Uses early exit for better performance when match is found.
 *
 * @param wallet The wallet to scan addresses from
 * @param target The output script of the address to search for ([OutputScripts.scriptOf])
 * @param chainHash The wallet's network, which [target] was read on
 * @param onProgress Callback for progress updates
 * @return The matching BitcoinAddress if found, null otherwise
 */
private suspend fun scanForAddress(
    wallet: Wallet,
    target: ByteVector,
    chainHash: BlockHash,
    onProgress: suspend (String) -> Unit
): BitcoinAddress? {
    fun List<BitcoinAddress>.findTarget() = find { OutputScripts.scriptOf(it.address, chainHash) == target }

    // Scan receive addresses first
    for (batchStart in 0 until ADDRESSES_TO_SCAN step BATCH_SIZE) {
        val batchEnd = minOf(batchStart + BATCH_SIZE, ADDRESSES_TO_SCAN)
        onProgress("Scanning receive addresses ${batchStart + 1}-$batchEnd...")

        val addresses = wallet.generateAddresses(
            count = BATCH_SIZE,
            offset = batchStart,
            isChange = false
        )

        val match = addresses?.findTarget()
        if (match != null) {
            return match
        }
    }

    // Scan change addresses
    for (batchStart in 0 until ADDRESSES_TO_SCAN step BATCH_SIZE) {
        val batchEnd = minOf(batchStart + BATCH_SIZE, ADDRESSES_TO_SCAN)
        onProgress("Scanning change addresses ${batchStart + 1}-$batchEnd...")

        val addresses = wallet.generateAddresses(
            count = BATCH_SIZE,
            offset = batchStart,
            isChange = true
        )

        val match = addresses?.findTarget()
        if (match != null) {
            return match
        }
    }

    return null
}