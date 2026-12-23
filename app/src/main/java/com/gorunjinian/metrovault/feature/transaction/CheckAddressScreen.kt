package com.gorunjinian.metrovault.feature.transaction

import androidx.compose.ui.res.painterResource
import com.gorunjinian.metrovault.R
import com.gorunjinian.metrovault.core.ui.components.MetroTopBar
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.gorunjinian.metrovault.domain.Wallet
import com.gorunjinian.metrovault.domain.service.bitcoin.AddressCheckResult
import com.gorunjinian.metrovault.core.ui.components.SecureOutlinedTextField
import com.gorunjinian.metrovault.domain.service.scan.CompletedScan
import com.gorunjinian.metrovault.domain.service.scan.ScannedPayload
import com.gorunjinian.metrovault.feature.scan.addressText
import com.gorunjinian.metrovault.feature.scan.components.InlineScanner
import com.gorunjinian.metrovault.feature.scan.mismatchMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** @param takeScan Returns, once, the scan another screen opened this one with; null when there is none */
@Composable
fun CheckAddressScreen(
    wallet: Wallet,
    onBack: () -> Unit,
    takeScan: (() -> CompletedScan?)? = null
) {
    var addressInput by remember { mutableStateOf("") }
    var isChecking by remember { mutableStateOf(false) }
    var checkResult by remember { mutableStateOf<AddressCheckResult?>(null) }
    var errorMessage by remember { mutableStateOf("") }
    var isScanning by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val searchRange = remember { wallet.addressSearchRange() }

    /** Takes the address from a scan; otherwise says why not and the camera keeps scanning. */
    fun handlePayload(payload: ScannedPayload): Boolean {
        val address = payload.addressText
        if (address == null) {
            errorMessage = payload.mismatchMessage("an address")
            return false
        }
        addressInput = address
        checkResult = null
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
                    text = "Enter a Bitcoin address to check if it belongs to your wallet. This will scan the first ${searchRange * 2} addresses ($searchRange receive + $searchRange change).",
                    modifier = Modifier.padding(16.dp),
                    style = MaterialTheme.typography.bodyMedium
                )
            }

            SecureOutlinedTextField(
                value = addressInput,
                onValueChange = {
                    addressInput = it
                    // The result is the checked address's, not this one's
                    checkResult = null
                },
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
                            text = "Type: ${if (checkResult!!.isChange == true) "Change" else "Receive"} address",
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
                        text = "Checking address...",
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

                        val address = addressInput.trim()
                        val (isValid, result) = withContext(Dispatchers.Default) {
                            val isValid = wallet.isAddressOnWalletNetwork(address)
                            isValid to if (isValid) wallet.checkAddressBelongsToWallet(address) else null
                        }
                        when {
                            !isValid -> errorMessage = "This is not a valid Bitcoin address for this wallet's network"
                            result == null -> errorMessage = "No wallet addresses are available to check right now"
                            result.belongs -> checkResult = result
                            else ->
                                errorMessage = "This address does not belong to your wallet (scanned ${searchRange * 2} addresses)"
                        }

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
