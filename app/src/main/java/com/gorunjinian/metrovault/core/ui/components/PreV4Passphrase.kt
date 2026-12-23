package com.gorunjinian.metrovault.core.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

// What the user is told about a passphrase read the way MetroVault did before v4.0.0 (#111): as
// typed, where BIP-39 first puts it in a standard form (NFKD). Only passphrases that form changes
// are affected: an accented letter typed as one character, a ligature, a full-width letter.

/** Under a passphrase dialog's fingerprint, when only the pre-4.0 reading gives the key's own. */
const val PRE_V4_PASSPHRASE_MATCHED =
    "This fingerprint comes from how MetroVault read passphrases before v4.0.0: exactly as " +
        "typed. Apps that follow BIP-39 read accented and other special characters in a standard " +
        "form, and restore a different wallet from these words and this passphrase. Move the " +
        "funds to a new wallet."

/**
 * Shown on a wallet opened with a passphrase read the pre-4.0 way, for as long as it is open.
 * [isMultisig] words it for a multisig, where it is one of the saved keys.
 */
@Composable
fun PreV4PassphraseWarningCard(isMultisig: Boolean, modifier: Modifier = Modifier) {
    val subject = if (isMultisig) "One of this wallet's keys was" else "This wallet was"
    val remedy = if (isMultisig) {
        "Move the funds to a new multisig wallet whose keys you can restore."
    } else {
        "Move the funds to a new wallet and back that one up."
    }
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "Move these funds to a new wallet",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = "$subject opened with a passphrase read the way MetroVault did before v4.0.0: " +
                    "exactly as typed. Apps that follow BIP-39 read accented and other special " +
                    "characters in a standard form, so they restore a different wallet from these " +
                    "words and this passphrase. $remedy",
                style = MaterialTheme.typography.bodyMedium
            )
        }
    }
}

/**
 * In a seed wizard's passphrase step, when the pre-4.0 reading of the passphrase gives another
 * wallet: [preV4Fingerprint] is that wallet's master fingerprint, cased as the step shows its own.
 * With [onUsePreV4Change], the step can open that wallet ([usePreV4]); without, it says where to.
 */
@Composable
fun PreV4PassphraseOption(
    preV4Fingerprint: String,
    modifier: Modifier = Modifier,
    usePreV4: Boolean = false,
    onUsePreV4Change: ((Boolean) -> Unit)? = null
) {
    val advice = if (onUsePreV4Change != null) {
        "Use it only if that is your wallet's fingerprint, then move the funds to a new wallet."
    } else {
        "If that is your wallet's fingerprint, open it as a stateless wallet with the pre-4.0 " +
            "reading turned on, then move the funds to a new wallet."
    }
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "Made in MetroVault before v4.0.0? It read this passphrase exactly as typed, " +
                    "which gives master fingerprint $preV4Fingerprint. $advice",
                style = MaterialTheme.typography.bodySmall
            )
            if (onUsePreV4Change != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(checked = usePreV4, onCheckedChange = onUsePreV4Change)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Use the pre-4.0 reading",
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            }
        }
    }
}
