package com.gorunjinian.metrovault.core.file

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.result.contract.ActivityResultContract

// Both run in the system's own file picker, which needs no permission: choosing a document is what
// gives the app access to it, and to nothing else. AndroidX has contracts for the same two requests,
// but they don't set EXTRA_LOCAL_ONLY, which hides the providers that fetch from a network. The
// access is never made to outlast the app (no takePersistableUriPermission).

/** Asks the user for one existing file. Null when they back out. */
class PickDocument : ActivityResultContract<Unit, Uri?>() {
    override fun createIntent(context: Context, input: Unit): Intent =
        documentIntent(Intent.ACTION_OPEN_DOCUMENT)
            // Android knows no type for .psbt, so every file is offered and the content decides
            .setType("*/*")

    override fun parseResult(resultCode: Int, intent: Intent?): Uri? = pickedUri(resultCode, intent)
}

/** Asks the user where to create a file, suggesting the name given. Null when they back out. */
class PickSaveLocation : ActivityResultContract<String, Uri?>() {
    override fun createIntent(context: Context, input: String): Intent =
        documentIntent(Intent.ACTION_CREATE_DOCUMENT)
            // The generic type: with any other, the picker appends that type's extension to the name
            .setType("application/octet-stream")
            .putExtra(Intent.EXTRA_TITLE, input)

    override fun parseResult(resultCode: Int, intent: Intent?): Uri? = pickedUri(resultCode, intent)
}

private fun documentIntent(action: String): Intent = Intent(action)
    .addCategory(Intent.CATEGORY_OPENABLE)
    .putExtra(Intent.EXTRA_LOCAL_ONLY, true)

private fun pickedUri(resultCode: Int, intent: Intent?): Uri? =
    intent.takeIf { resultCode == Activity.RESULT_OK }?.data
