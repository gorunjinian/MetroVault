package com.gorunjinian.metrovault.feature.file

import com.gorunjinian.metrovault.domain.service.file.PsbtFileTransfers.ImportState
import com.gorunjinian.metrovault.domain.service.file.PsbtFileTransfers.SaveState
import com.gorunjinian.metrovault.domain.service.file.PsbtReadProblem
import com.gorunjinian.metrovault.domain.service.file.PsbtSaveResult

/** Why a picked file wasn't opened, for the user. */
val PsbtReadProblem.message: String
    get() = when (this) {
        PsbtReadProblem.NO_FILE_PICKER -> "This phone has no file picker."
        PsbtReadProblem.UNSUPPORTED_LOCATION -> "Open files from this phone's storage, an SD card or a USB drive only."
        PsbtReadProblem.TOO_LARGE -> "That file is too large to be a PSBT."
        PsbtReadProblem.UNREADABLE -> "Couldn't read that file. Check that the card or drive is still connected."
        PsbtReadProblem.NOT_A_PSBT -> "That file isn't a PSBT."
        PsbtReadProblem.FINISHED_TRANSACTION -> "That file holds a finished transaction, not a PSBT."
        PsbtReadProblem.DAMAGED_PSBT -> "That PSBT is damaged or incomplete. Export it again."
    }

/** What the unlock screen says about a file being opened. Null when there is nothing to say. */
val ImportState.unlockMessage: String?
    get() = when (this) {
        ImportState.None -> null
        ImportState.Reading -> "Reading the file…"
        ImportState.Waiting -> "PSBT ready. Unlock to review it."
        ImportState.TimedOut -> "The PSBT waited too long for an unlock and was dropped. Open it again."
        is ImportState.Refused -> problem.message
    }

/** How saving a file ended, for the user. */
val PsbtSaveResult.message: String
    get() = when (this) {
        PsbtSaveResult.SAVED -> "File saved."
        PsbtSaveResult.UNSUPPORTED_LOCATION ->
            "Nothing was saved. Save files to this phone's storage, an SD card or a USB drive only."
        PsbtSaveResult.FAILED -> "Couldn't save the file. Check that the card or drive is still connected and has room."
        PsbtSaveResult.NOTHING_TO_SAVE ->
            "Nothing was saved: the app was closed while the file picker was open. Sign again to save it."
    }

/** A line about a file, for the unlock screen. */
data class FileNotice(val text: String, val kind: Kind) {
    enum class Kind { WORKING, DONE, PROBLEM }

    /**
     * Whether the fingerprint prompt must not open by itself over it: unlocking forgets the notice,
     * so a problem would go unseen, and one still being worked on unfinished.
     */
    val holdsAutoPrompt: Boolean get() = kind != Kind.DONE
}

/**
 * What the unlock screen says about files, or null for nothing. Opening comes first: the two hardly
 * meet, since leaving the app for the picker forgets how a save ended.
 */
fun fileNotice(import: ImportState, save: SaveState): FileNotice? {
    val text = import.unlockMessage
    if (text != null) {
        val kind = when (import) {
            ImportState.Reading -> FileNotice.Kind.WORKING
            ImportState.Waiting -> FileNotice.Kind.DONE
            else -> FileNotice.Kind.PROBLEM
        }
        return FileNotice(text, kind)
    }
    return when (save) {
        SaveState.None -> null
        SaveState.Saving -> FileNotice("Saving the file…", FileNotice.Kind.WORKING)
        is SaveState.Done -> FileNotice(
            save.result.message,
            if (save.result == PsbtSaveResult.SAVED) FileNotice.Kind.DONE else FileNotice.Kind.PROBLEM
        )
    }
}
