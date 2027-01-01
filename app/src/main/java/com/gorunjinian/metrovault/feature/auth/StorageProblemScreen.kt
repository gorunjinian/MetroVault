package com.gorunjinian.metrovault.feature.auth

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.gorunjinian.metrovault.core.storage.StorageUnavailableException.Problem
import com.gorunjinian.metrovault.core.ui.components.InfoCard
import com.gorunjinian.metrovault.core.ui.components.InfoTone

/**
 * Shown in place of the whole app when its storage can't be opened. It offers to try again and
 * nothing else: no reset, which someone in a hurry would press and lose their wallets.
 */
@Composable
fun StorageProblemScreen(problem: Problem, isOpening: Boolean, onRetry: () -> Unit) {
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding()
                .verticalScroll(rememberScrollState())
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = "Your wallets can't be opened",
                style = MaterialTheme.typography.headlineSmall,
                textAlign = TextAlign.Center
            )
            Text(
                text = storageProblemMessage(problem),
                style = MaterialTheme.typography.bodyLarge,
                textAlign = TextAlign.Center
            )
            InfoCard(text = KEEP_THE_APP, tone = InfoTone.Danger)
            Button(onClick = onRetry, enabled = !isOpening, modifier = Modifier.fillMaxWidth()) {
                Text(if (isOpening) "Trying…" else "Try again")
            }
        }
    }
}

private const val KEEP_THE_APP =
    "MetroVault has deleted nothing. Don't uninstall it or clear its data: that deletes your wallets from this phone."

/** What went wrong and what may help, in words that need no technical knowledge. */
internal fun storageProblemMessage(problem: Problem): String = when (problem) {
    Problem.KEYSTORE ->
        "This phone's secure key storage isn't giving MetroVault its key. That often passes: try again, " +
            "and if it doesn't help, restart the phone."
    Problem.UNREADABLE ->
        "The file that holds your wallets can't be read. Try again, and if it doesn't help, restart the phone."
    Problem.CANNOT_WRITE ->
        "MetroVault can't save your wallets in its new format. The phone may be out of space: free some up, then try again."
}
