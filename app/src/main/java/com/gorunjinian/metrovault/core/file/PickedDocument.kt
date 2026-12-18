package com.gorunjinian.metrovault.core.file

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream

/**
 * One document the user chose in the system file picker. [ContentDocument] is the real one; the
 * interface is what lets the rules around it be tested without Android.
 *
 * Nothing may be opened before [isFromAndroid] has passed.
 */
interface PickedDocument {
    val scheme: String?
    val authority: String?

    @Throws(IOException::class)
    fun open(): InputStream

    /** Replaces the whole content with [bytes] and returns once they are handed to the storage device. */
    @Throws(IOException::class)
    fun overwrite(bytes: ByteArray)

    /** Deletes the document if its provider lets us; failing to is not an error. */
    fun delete()

    /**
     * The name its storage shows for it, as the storage gives it, or null if it gives none. Any
     * provider can name a file anything: clean it with `displayableFileName` before showing it.
     */
    @Throws(IOException::class)
    fun name(): String?
}

/**
 * Android's own document providers: storage (the phone, SD cards and USB drives), and the two
 * behind the picker's Downloads and Recent shortcuts. All are local, and none of the names can be
 * taken by another app, since Android refuses to install a second provider under a name in use.
 */
private val ANDROID_DOCUMENT_PROVIDERS = setOf(
    "com.android.externalstorage.documents",
    "com.android.providers.downloads.documents",
    "com.android.providers.media.documents"
)

/**
 * Whether this document comes from one of [ANDROID_DOCUMENT_PROVIDERS]. Whatever the picker hands
 * back is opened with MetroVault's own rights, so without this check a `file://` address could make
 * the app read, or overwrite, its own private files, the encrypted vault included. It also keeps
 * out cloud drives and other apps' providers, which the picker is asked to hide but need not.
 */
internal fun PickedDocument.isFromAndroid(): Boolean =
    scheme == "content" && authority in ANDROID_DOCUMENT_PROVIDERS

/** Reads to the end, or returns null as soon as there are more than [limit] bytes. */
@Throws(IOException::class)
internal fun InputStream.readAtMost(limit: Int): ByteArray? {
    val read = ByteArrayOutputStream()
    val buffer = ByteArray(BUFFER_SIZE)
    while (true) {
        val count = read(buffer)
        if (count < 0) return read.toByteArray()
        if (count > limit - read.size()) return null
        read.write(buffer, 0, count)
    }
}

private const val BUFFER_SIZE = 64 * 1024
