package com.gorunjinian.metrovault.feature.file

import com.gorunjinian.metrovault.domain.service.file.PsbtFileTransfers.ImportState
import com.gorunjinian.metrovault.domain.service.file.PsbtReadProblem

/** Why a picked file wasn't opened, for the user. */
val PsbtReadProblem.message: String
    get() = when (this) {
        PsbtReadProblem.NO_FILE_PICKER -> "This phone has no file picker."
        PsbtReadProblem.UNSUPPORTED_LOCATION -> "Open files from this phone's storage, an SD card or a USB drive only."
        PsbtReadProblem.TOO_LARGE -> "That file is too large to be a PSBT."
        PsbtReadProblem.UNREADABLE -> "Couldn't read that file. Check that the card or drive is still connected."
        PsbtReadProblem.NOT_A_PSBT -> "That file isn't a PSBT."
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
