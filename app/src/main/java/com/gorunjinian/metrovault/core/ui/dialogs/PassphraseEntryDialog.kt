package com.gorunjinian.metrovault.core.ui.dialogs

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.gorunjinian.metrovault.core.ui.components.InfoCard
import com.gorunjinian.metrovault.core.ui.components.InfoTone
import com.gorunjinian.metrovault.core.ui.components.PRE_V4_PASSPHRASE_MATCHED
import com.gorunjinian.metrovault.core.ui.components.SecureOutlinedTextField
import com.gorunjinian.metrovault.domain.service.bitcoin.PassphraseFingerprint
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.milliseconds

/**
 * Dialog for re-entering BIP39 passphrase when opening a wallet
 * that has hasPassphrase = true (passphrase not saved locally) or whose
 * stored seed lacks its saved passphrase, or for adding one to any
 * single-seed wallet via the Passphrase shortcut.
 *
 * Shows a live-updating master fingerprint as user types, and a warning when it is the
 * fingerprint of the passphrase read as MetroVault did before v4.0.0 (#111).
 *
 * @param label Display name (wallet name for single-sig, key label for multi-sig)
 * @param originalFingerprint Expected fingerprint for visual comparison
 * @param onDismiss Called when user dismisses the dialog
 * @param onConfirm Called when user confirms (passphrase can be empty)
 * @param calculateFingerprint The fingerprint a passphrase gives, and under which rule
 * @param note Optional extra line shown under the prompt
 * @param prompt Replaces the "Enter the BIP39 passphrase for [label]" line
 */
@Composable
fun PassphraseEntryDialog(
    label: String,
    originalFingerprint: String,  // From metadata (for comparison, NOT displayed)
    onDismiss: () -> Unit,
    onConfirm: (passphrase: String, calculatedFingerprint: String) -> Unit,
    calculateFingerprint: suspend (passphrase: String) -> PassphraseFingerprint?,
    note: String? = null,
    prompt: String? = null
) {
    var passphrase by remember { mutableStateOf("") }
    var currentFingerprint by remember { mutableStateOf("") }
    var isPreV4 by remember { mutableStateOf(false) }
    var isCalculating by remember { mutableStateOf(true) }  // Start as true to show initial calculation

    // Calculate fingerprint in real-time as user types (with debounce)
    LaunchedEffect(passphrase) {
        isCalculating = true
        delay(150.milliseconds)  // 150ms debounce
        val fingerprint = calculateFingerprint(passphrase)
        currentFingerprint = fingerprint?.fingerprint ?: ""
        isPreV4 = fingerprint?.isPreV4 == true
        isCalculating = false
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Enter Passphrase") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                Text(
                    text = prompt ?: "Enter the BIP39 passphrase for \"$label\"",
                    style = MaterialTheme.typography.bodyMedium
                )

                if (note != null) {
                    Text(
                        text = note,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                // Passphrase input
                SecureOutlinedTextField(
                    value = passphrase,
                    onValueChange = { passphrase = it },
                    label = { Text("BIP39 Passphrase") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    isPasswordField = true
                )
                
                // Live fingerprint display
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        MaterialTheme.colorScheme.secondaryContainer
                    )
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Master Fingerprint:",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        if (isCalculating) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp
                            )
                        } else {
                            Text(
                                text = currentFingerprint.ifEmpty { "..." },
                                style = MaterialTheme.typography.bodyMedium,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                        }
                    }
                }

                if (isPreV4 && !isCalculating) {
                    InfoCard(
                        text = PRE_V4_PASSPHRASE_MATCHED,
                        tone = InfoTone.Warning,
                        textStyle = MaterialTheme.typography.bodySmall
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(passphrase, currentFingerprint) },
                enabled = currentFingerprint.isNotEmpty()
            ) {
                Text("Confirm")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}
