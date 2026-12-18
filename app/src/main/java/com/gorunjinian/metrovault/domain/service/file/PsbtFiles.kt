package com.gorunjinian.metrovault.domain.service.file

import com.gorunjinian.metrovault.core.file.PickedDocument
import com.gorunjinian.metrovault.core.file.isFromAndroid
import com.gorunjinian.metrovault.core.file.readAtMost
import com.gorunjinian.metrovault.core.logging.AppLog
import com.gorunjinian.metrovault.domain.service.scan.CompletedScan
import com.gorunjinian.metrovault.domain.service.scan.ScanPayloadClassifier
import com.gorunjinian.metrovault.domain.service.scan.ScannedPayload

/** Why a picked file wasn't taken. */
enum class PsbtReadProblem {
    /** The phone has no app that answers the request for a file. */
    NO_FILE_PICKER,

    /** Not from one of Android's own document providers, so it was never opened. */
    UNSUPPORTED_LOCATION,
    TOO_LARGE,

    /** The storage failed, or was removed. */
    UNREADABLE,

    /** Anything else a file can hold, a seed or a key included: what it is isn't looked into. */
    NOT_A_PSBT,

    /** A finished transaction, said apart so the user knows they picked the wrong file of a pair. */
    FINISHED_TRANSACTION,
    DAMAGED_PSBT
}

/** How saving a file ended. */
enum class PsbtSaveResult {
    SAVED,

    /** Not from one of Android's own document providers, so nothing was written. */
    UNSUPPORTED_LOCATION,

    /** The storage failed, was full or was removed. An incomplete file is deleted if possible. */
    FAILED,

    /** The app was restarted while the picker was open, and what was to be saved went with it. */
    NOTHING_TO_SAVE
}

/**
 * Reads and writes the files PSBTs travel in. A file can carry more than a QR code and comes from
 * storage other devices and apps write to, so it is trusted no more than a scan is: read once, up
 * to a limit, and only as a PSBT. Both functions block on storage.
 */
object PsbtFiles {

    sealed interface ReadResult {
        /** [scan] holds a [ScannedPayload.Psbt] or a [ScannedPayload.MessagePsbt], nothing else. */
        class Loaded(val scan: CompletedScan) : ReadResult
        data class Refused(val problem: PsbtReadProblem) : ReadResult
    }

    /**
     * The PSBT in [document]. The file is read once and everything after works on that copy, so
     * changing the file later can't change what is reviewed or signed.
     */
    fun read(document: PickedDocument): ReadResult {
        if (!document.isFromAndroid()) return ReadResult.Refused(PsbtReadProblem.UNSUPPORTED_LOCATION)
        return try {
            val bytes = document.open().use { it.readAtMost(MAX_FILE_BYTES) }
                ?: return ReadResult.Refused(PsbtReadProblem.TOO_LARGE)
            when (val payload = ScanPayloadClassifier.classifyPsbtFile(bytes)) {
                null -> ReadResult.Refused(PsbtReadProblem.NOT_A_PSBT)
                is ScannedPayload.Psbt, is ScannedPayload.MessagePsbt -> {
                    // Only shown, so a provider that fails to give one costs the PSBT nothing
                    val name = runCatching { document.name() }.getOrNull()
                    ReadResult.Loaded(CompletedScan(payload, text = null, fromFile = true, fileName = displayableFileName(name)))
                }
                is ScannedPayload.RawTransaction -> ReadResult.Refused(PsbtReadProblem.FINISHED_TRANSACTION)
                else -> ReadResult.Refused(PsbtReadProblem.DAMAGED_PSBT)
            }
        } catch (e: Throwable) {
            // Providers run in another process and can throw anything; an oversized allocation is an Error
            AppLog.e(TAG) { "Reading the file failed: ${e::class.simpleName}" }
            ReadResult.Refused(PsbtReadProblem.UNREADABLE)
        }
    }

    /** Writes [export] to [document], and reads it back before calling it saved. */
    fun save(document: PickedDocument, export: PsbtFileExport): PsbtSaveResult {
        if (!document.isFromAndroid()) return PsbtSaveResult.UNSUPPORTED_LOCATION
        val bytes = export.bytes()
        try {
            document.overwrite(bytes)
        } catch (e: Throwable) {
            AppLog.e(TAG) { "Writing the file failed: ${e::class.simpleName}" }
            deleteIncomplete(document, bytes)
            return PsbtSaveResult.FAILED
        }
        if (contentOf(document, bytes.size)?.contentEquals(bytes) == true) return PsbtSaveResult.SAVED
        // Whatever was there before is gone by now, so a file that isn't right is only a broken one
        document.delete()
        return PsbtSaveResult.FAILED
    }

    /** Deletes the empty file the picker created, when there turns out to be nothing to put in it. */
    fun discard(document: PickedDocument) {
        if (document.isFromAndroid() && contentOf(document, limit = 0) != null) document.delete()
    }

    /**
     * Deletes [document] if writing [bytes] to it stopped partway: it holds nothing, or only their
     * beginning. The user may have chosen to replace an existing file, and a failure before
     * anything was written leaves that one as it was. It isn't ours to delete, least of all when
     * it is a complete earlier copy of the same bytes.
     */
    private fun deleteIncomplete(document: PickedDocument, bytes: ByteArray) {
        val content = contentOf(document, bytes.size) ?: return
        if (content.size < bytes.size && content.indices.all { content[it] == bytes[it] }) document.delete()
    }

    /** What [document] holds, or null if that is more than [limit] bytes or can't be read. */
    private fun contentOf(document: PickedDocument, limit: Int): ByteArray? = try {
        document.open().use { it.readAtMost(limit) }
    } catch (_: Throwable) {
        null
    }

    private const val TAG = "PsbtFiles"

    /** As much as a BBQr may hold (`QRFrameAssembler`), and far more than a real PSBT needs. */
    internal const val MAX_FILE_BYTES = 4 * 1024 * 1024
}

/**
 * [raw], a name any app or device could have given the file, made safe to show: without control
 * and formatting characters ("tx", a right-to-left override, then "gpj.psbt" reads as "txtbsp.jpg"),
 * with every run of white space one space, at most [MAX_MARKS] marks on one letter, and the middle
 * left out past [MAX_NAME_LENGTH] characters, so that the end, with the extension, still shows.
 * Null when nothing is left.
 */
fun displayableFileName(raw: String?): String? {
    if (raw == null) return null
    val kept = StringBuilder()
    var marks = 0
    var space = false
    for (codePoint in raw.codePoints()) {
        when (Character.getType(codePoint).toByte()) {
            Character.CONTROL, Character.FORMAT, Character.PRIVATE_USE, Character.SURROGATE,
            Character.UNASSIGNED -> if (Character.isWhitespace(codePoint)) space = true
            Character.SPACE_SEPARATOR, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR -> space = true
            Character.NON_SPACING_MARK, Character.ENCLOSING_MARK, Character.COMBINING_SPACING_MARK ->
                if (marks < MAX_MARKS && kept.isNotEmpty() && !space) {
                    kept.appendCodePoint(codePoint)
                    marks++
                }
            else -> {
                if (space && kept.isNotEmpty()) kept.append(' ')
                space = false
                marks = 0
                kept.appendCodePoint(codePoint)
            }
        }
    }
    val name = kept.toString()
    if (name.isEmpty()) return null
    val length = name.codePointCount(0, name.length)
    if (length <= MAX_NAME_LENGTH) return name
    val head = name.substring(0, name.offsetByCodePoints(0, NAME_HEAD))
    val tail = name.substring(name.offsetByCodePoints(0, length - NAME_TAIL))
    return "$head…$tail"
}

private const val MAX_MARKS = 2
private const val MAX_NAME_LENGTH = 64
private const val NAME_HEAD = 40
private const val NAME_TAIL = 20
