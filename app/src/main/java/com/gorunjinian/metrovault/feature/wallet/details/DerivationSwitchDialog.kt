package com.gorunjinian.metrovault.feature.wallet.details

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import com.gorunjinian.metrovault.data.model.AddressFormat

/** The address type and network a wallet derives its addresses for. */
internal data class Derivation(val format: AddressFormat, val testnet: Boolean) {
    val label: String get() = format.label(testnet)
}

/**
 * Confirms moving a wallet [from] one address type or network [to] another, which
 * `Wallet.changeDerivation` then does.
 *
 * @param note What else to say, after what changes
 */
@Composable
internal fun DerivationSwitchDialog(
    from: Derivation,
    to: Derivation,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    note: String? = null,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(derivationSwitchTitle(from, to)) },
        text = { Text(listOfNotNull(derivationSwitchText(from, to), note).joinToString("\n\n")) },
        confirmButton = { TextButton(onClick = onConfirm) { Text("Switch") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

internal fun derivationSwitchTitle(from: Derivation, to: Derivation): String = when {
    to.testnet == from.testnet -> "Switch to ${to.format.displayName}?"
    to.testnet -> "Switch to Testnet?"
    else -> "Switch to Mainnet?"
}

internal fun derivationSwitchText(from: Derivation, to: Derivation): String = buildString {
    append("This wallet's addresses will change from ${from.label} to ${to.label}. ")
    append("The same seed is used — switching back restores the previous addresses.")
    // The scan key is re-derived for the new purpose/network either way.
    if (to.format.isSilentPayment) {
        append(" Export the scan key to your watching wallet afterwards so it can detect incoming payments.")
    }
}
