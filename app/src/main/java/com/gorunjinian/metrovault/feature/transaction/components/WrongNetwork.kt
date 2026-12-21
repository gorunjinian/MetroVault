package com.gorunjinian.metrovault.feature.transaction.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.gorunjinian.metrovault.core.ui.components.InfoCard
import com.gorunjinian.metrovault.core.ui.components.InfoTone
import com.gorunjinian.metrovault.data.model.PsbtNetworkMismatch
import com.gorunjinian.metrovault.feature.transaction.SigningSubject
import com.gorunjinian.metrovault.feature.transaction.explanation
import com.gorunjinian.metrovault.feature.transaction.otherWalletNote
import com.gorunjinian.metrovault.feature.transaction.switchLabel
import com.gorunjinian.metrovault.feature.transaction.switchNote
import com.gorunjinian.metrovault.feature.transaction.title
import com.gorunjinian.metrovault.feature.wallet.details.Derivation
import com.gorunjinian.metrovault.feature.wallet.details.DerivationSwitchDialog

/**
 * Shown in place of a review whose PSBT is for the network the wallet isn't on. Offers to switch a
 * wallet that can be, behind the same confirmation as the Address Type & Network screen.
 *
 * @param error Why the last switch failed; empty before one
 */
@Composable
fun WrongNetwork(
    mismatch: PsbtNetworkMismatch,
    subject: SigningSubject,
    isSwitching: Boolean,
    error: String,
    onSwitch: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var confirming by remember { mutableStateOf(false) }

    Column(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text(
            text = mismatch.title(subject),
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center
        )
        InfoCard(text = mismatch.explanation(subject), tone = InfoTone.Warning)
        mismatch.otherWalletNote()?.let { InfoCard(text = it, tone = InfoTone.Info) }
        if (error.isNotEmpty()) InfoCard(text = error, tone = InfoTone.Danger)

        if (mismatch.canSwitch) {
            Button(
                onClick = { confirming = true },
                enabled = !isSwitching,
                modifier = Modifier.fillMaxWidth()
            ) {
                if (isSwitching) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                } else {
                    Text(mismatch.switchLabel())
                }
            }
        }
        OutlinedButton(onClick = onCancel, enabled = !isSwitching, modifier = Modifier.fillMaxWidth()) {
            Text("Cancel")
        }
    }

    val format = mismatch.format
    if (confirming && format != null) {
        DerivationSwitchDialog(
            from = Derivation(format, testnet = !mismatch.isTestnet),
            to = Derivation(format, testnet = mismatch.isTestnet),
            note = mismatch.switchNote(subject),
            onConfirm = {
                confirming = false
                onSwitch()
            },
            onDismiss = { confirming = false }
        )
    }
}
