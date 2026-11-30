package com.gorunjinian.metrovault.core.ui.dialogs

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.gorunjinian.metrovault.core.ui.components.SecureOutlinedTextField
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.milliseconds

/**
 * Dialog for re-entering BIP39 passphrase when opening a wallet
 * that has hasPassphrase = true (passphrase not saved locally) or whose
 * stored seed lacks its saved passphrase, or for adding one to any
 * single-seed wallet via the Passphrase shortcut.
 *
 * Shows a live-updating master fingerprint as user types.
 * Fingerprint is red if it doesn't match the original.
 *
 * @param label Display name (wallet name for single-sig, key label for multi-sig)
 * @param originalFingerprint Expected fingerprint for visual comparison
 * @param onDismiss Called when user dismisses the dialog
 * @param onConfirm Called when user confirms (passphrase can be empty)
 * @param calculateFingerprint Function to calculate fingerprint from passphrase
 * @param note Optional extra line shown under the prompt
 * @param prompt Replaces the "Enter the BIP39 passphrase for [label]" line
 */
@Composable
fun PassphraseEntryDialog(
    label: String,
    originalFingerprint: String,  // From metadata (for comparison, NOT displayed)
    onDismiss: () -> Unit,
    onConfirm: (passphrase: String, calculatedFingerprint: String) -> Unit,
    calculateFingerprint: suspend (passphrase: String) -> String?,
    note: String? = null,
    prompt: String? = null
) {
    var passphrase by remember { mutableStateOf("") }
    var currentFingerprint by remember { mutableStateOf("") }
    var isCalculating by remember { mutableStateOf(true) }  // Start as true to show initial calculation

    // Calculate fingerprint in real-time as user types (with debounce)
    LaunchedEffect(passphrase) {
        isCalculating = true
        delay(150.milliseconds)  // 150ms debounce
        val fingerprint = calculateFingerprint(passphrase)
        currentFingerprint = fingerprint ?: ""
        isCalculating = false
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Enter Passphrase") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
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
