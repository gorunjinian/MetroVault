package com.gorunjinian.metrovault.feature.file

import android.content.ActivityNotFoundException
import android.net.Uri
import androidx.activity.ComponentActivity
import com.gorunjinian.metrovault.core.file.ContentDocument
import com.gorunjinian.metrovault.core.file.PickDocument
import com.gorunjinian.metrovault.core.file.PickSaveLocation
import com.gorunjinian.metrovault.domain.service.file.PsbtFileExport
import com.gorunjinian.metrovault.domain.service.file.PsbtFileTransfers
import com.gorunjinian.metrovault.domain.service.file.PsbtReadProblem

/**
 * Opens the system file picker and passes what the user picked to [transfers]. Opening it locks the
 * app, as every pause does.
 *
 * Belongs to the activity rather than to a screen: the lock takes the screen that asked out of the
 * composition, and a result has to find its receiver there. Create it in `onCreate`, always, so
 * that one arriving after the activity was recreated is delivered too.
 */
class PsbtFilePicker(activity: ComponentActivity, private val transfers: PsbtFileTransfers) {

    private val resolver = activity.applicationContext.contentResolver

    private val open = activity.registerForActivityResult(PickDocument()) { transfers.open(it?.document()) }
    private val create = activity.registerForActivityResult(PickSaveLocation()) { transfers.save(it?.document()) }

    /** Asks for a PSBT file. How that ends shows in [PsbtFileTransfers.importState]. */
    fun pickPsbt() {
        if (!launch { open.launch(Unit) }) transfers.refuse(PsbtReadProblem.NO_FILE_PICKER)
    }

    /** Asks where to save [export]. False if this phone has no file picker. */
    fun pickSaveLocation(export: PsbtFileExport): Boolean {
        transfers.prepareSave(export)
        return launch { create.launch(export.suggestedName) }.also { opened ->
            if (!opened) transfers.save(null)
        }
    }

    private fun launch(picker: () -> Unit): Boolean = try {
        picker()
        true
    } catch (_: ActivityNotFoundException) {
        false
    }

    private fun Uri.document() = ContentDocument(resolver, this)
}
