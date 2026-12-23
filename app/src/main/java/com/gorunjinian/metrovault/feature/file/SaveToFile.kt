package com.gorunjinian.metrovault.feature.file

import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.gorunjinian.metrovault.core.qr.FileSaving
import com.gorunjinian.metrovault.domain.service.file.PsbtFileExport
import com.gorunjinian.metrovault.domain.service.file.PsbtReadProblem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What a screen that signed something offers for saving it to a file. */
sealed interface SaveToFile {
    /** What a QR that can't be drawn points to instead. */
    val fileSaving: FileSaving

    /** PSBT files are off: no button, and a QR that can't be drawn says how to turn them on. */
    data object TurnedOff : SaveToFile {
        override val fileSaving = FileSaving.TURNED_OFF
    }

    /** A Save to File button, which runs [save]. */
    class Button(val save: () -> Unit) : SaveToFile {
        override val fileSaving = FileSaving.BUTTON
    }
}

/**
 * What a Save to File button does: makes a file of what the screen shows, off the main thread, and
 * opens the picker. That locks the app, and how the save ends shows on the unlock screen.
 *
 * @param pickSaveLocation Opens the picker; false when the phone has none. Null while PSBT files are
 *   off, and then there is no button.
 * @param fileToSave What the screen shows, as a file. Read at the tap, so it is what was on screen.
 */
@Composable
fun rememberSaveToFile(
    pickSaveLocation: ((PsbtFileExport) -> Boolean)?,
    fileToSave: () -> PsbtFileExport?
): SaveToFile {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // Stays set once the picker opens: the lock that follows takes this screen away, and a second
    // tap before it would open a second picker
    var opening by remember { mutableStateOf(false) }
    if (pickSaveLocation == null) return SaveToFile.TurnedOff
    return SaveToFile.Button {
        if (!opening) {
            opening = true
            val build = fileToSave
            scope.launch {
                val export = withContext(Dispatchers.Default) { runCatching(build).getOrNull() }
                val problem = when {
                    export == null -> "Couldn't make a file of this."
                    !pickSaveLocation(export) -> PsbtReadProblem.NO_FILE_PICKER.message
                    else -> null
                }
                if (problem != null) {
                    opening = false
                    Toast.makeText(context, problem, Toast.LENGTH_LONG).show()
                }
            }
        }
    }
}
