package com.gorunjinian.metrovault.core.file

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.gorunjinian.metrovault.core.logging.AppLog
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream

/** The [PickedDocument] at [uri], an address the system file picker returned. */
class ContentDocument(private val resolver: ContentResolver, private val uri: Uri) : PickedDocument {

    override val scheme: String? get() = uri.scheme
    override val authority: String? get() = uri.authority

    override fun open(): InputStream =
        resolver.openInputStream(uri) ?: throw FileNotFoundException("The provider returned no content")

    override fun overwrite(bytes: ByteArray) {
        val descriptor = resolver.openFileDescriptor(uri, "wt")
            ?: throw FileNotFoundException("The provider returned no file")
        ParcelFileDescriptor.AutoCloseOutputStream(descriptor).use { output ->
            output.write(bytes)
            // Removable storage may be pulled out right after "saved", so don't leave it to the cache
            try {
                Os.fsync(descriptor.fileDescriptor)
            } catch (e: ErrnoException) {
                // EINVAL: this file can't be synced at all. Anything else is a write that failed.
                if (e.errno != OsConstants.EINVAL) throw IOException("The file couldn't be written out", e)
            }
        }
    }

    override fun delete() {
        try {
            DocumentsContract.deleteDocument(resolver, uri)
        } catch (e: Exception) {
            AppLog.w(TAG) { "Couldn't delete the document: ${e::class.simpleName}" }
        }
    }

    override fun name(): String? =
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getString(0) else null
        }

    private companion object {
        const val TAG = "ContentDocument"
    }
}
