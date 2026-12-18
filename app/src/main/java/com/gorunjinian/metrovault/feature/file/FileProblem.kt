package com.gorunjinian.metrovault.feature.file

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.gorunjinian.metrovault.core.ui.components.InfoCard
import com.gorunjinian.metrovault.core.ui.components.InfoTone

/**
 * Why a PSBT from a file went no further, where a scanned one would show it under the camera. The
 * camera must not start for it: asking for its permission pauses the app, and so locks it.
 */
@Composable
fun FileProblem(message: String, onBack: () -> Unit) {
    InfoCard(
        text = message,
        tone = InfoTone.Danger,
        modifier = Modifier.padding(24.dp)
    )
    OutlinedButton(onClick = onBack) {
        Text("Back to Home")
    }
}
