package com.gorunjinian.metrovault.feature.scan

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.gorunjinian.metrovault.core.ui.components.InfoCard
import com.gorunjinian.metrovault.core.ui.components.InfoTone
import com.gorunjinian.metrovault.core.ui.components.MetroTopBar
import com.gorunjinian.metrovault.domain.service.scan.CompletedScan
import com.gorunjinian.metrovault.domain.service.scan.ScannedPayload

/** What the text screen shows for the scan it was handed. No toString: the text may be anything. */
sealed interface ScannedTextView {
    /** @property summary Its length, which shows space the text itself doesn't: "12 characters" */
    class Shown(val text: String, val summary: String) : ScannedTextView

    /** Nothing to read, said in place of the text. */
    class Unshown(val message: String, val isProblem: Boolean) : ScannedTextView

    companion object {
        fun of(scan: CompletedScan?): ScannedTextView {
            val payload = scan?.payload
                ?: return Unshown("There's no text to show. Scan a QR code from the Scan button.", isProblem = true)
            val text = (payload as? ScannedPayload.Text)?.text
                ?: return Unshown(payload.mismatchMessage("plain text"), isProblem = true)
            if (text.isBlank()) {
                return Unshown("This QR code holds only blank space (${characterCount(text)}).", isProblem = false)
            }
            return Shown(text, textSummary(text))
        }
    }
}

/** "1 character", "40 characters on 3 lines": counted as a reader sees them, an emoji as one. */
fun textSummary(text: String): String {
    val characters = characterCount(text)
    // A final line break starts no line anyone sees
    val lines = text.trimEnd('\r', '\n').lines().size
    return if (lines > 1) "$characters on $lines lines" else characters
}

private fun characterCount(text: String): String {
    val count = text.codePointCount(0, text.length)
    return if (count == 1) "1 character" else "$count characters"
}

/**
 * A scanned QR code that holds plain text, shown exactly as it was read: every space and line
 * break kept, in a fixed-width font so they can be told apart. Read-only, with nothing to copy.
 * Opened by the scan screen, which hands it the scan; Back returns to where Scan was pressed.
 *
 * @param takeScan Returns, once, the scan the scan screen opened this one with
 */
@Composable
fun ScannedTextScreen(
    onBack: () -> Unit,
    takeScan: (() -> CompletedScan?)? = null
) {
    val view = remember { ScannedTextView.of(takeScan?.invoke()) }

    Scaffold(
        topBar = { MetroTopBar(title = "Scanned Text", onBack = onBack) }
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
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                when (view) {
                    is ScannedTextView.Shown -> {
                        Text(
                            text = "This QR code holds plain text. ${view.summary}.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
                        ) {
                            Text(
                                text = view.text,
                                modifier = Modifier.padding(16.dp),
                                style = MaterialTheme.typography.bodyMedium,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                    }
                    is ScannedTextView.Unshown -> InfoCard(
                        text = view.message,
                        tone = if (view.isProblem) InfoTone.Danger else InfoTone.Info
                    )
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
