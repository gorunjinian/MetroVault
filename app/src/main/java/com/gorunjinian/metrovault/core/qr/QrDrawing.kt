package com.gorunjinian.metrovault.core.qr

import com.gorunjinian.bbqr.FileType
import com.gorunjinian.bbqr.SplitError
import com.gorunjinian.bbqr.SplitResult
import com.gorunjinian.bcur.UR
import com.gorunjinian.bcur.UREncoder
import com.gorunjinian.metrovault.core.logging.AppLog
import com.gorunjinian.metrovault.core.util.hexToByteArray
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Base64

/**
 * A PSBT or transaction drawn as QR codes, or why it isn't. Every code of an animated QR is drawn
 * up front and kept, at over 1 MB each, so a large one has to be refused before drawing starts.
 *
 * [psbt] and [transaction] draw in the background and throw nothing but a cancellation.
 */
sealed interface QrDrawing {

    data class Drawn(val qr: AnimatedQRResult) : QrDrawing

    /** It would take more than [MAX_FRAMES] codes, or more memory than the app can have. */
    data object TooLarge : QrDrawing

    data object Failed : QrDrawing

    companion object {
        /**
         * The most codes one animated QR may have: about 180 MB of images (twice that while the
         * one on screen is drawn in another format), and a minute and a half to show them all once.
         * At the highest density that is around 60 KB as BC-UR, or 200 KB as BBQr.
         */
        const val MAX_FRAMES = 150

        /**
         * One drawing at a time. Cancelling doesn't stop one that has started, so without this,
         * tapping through the formats would hold several in memory at once. One that is cancelled
         * while it waits never starts.
         */
        private val oneAtATime: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(1)

        suspend fun psbt(base64: String, format: OutputFormat, density: QRDensity): QrDrawing = inTurn(
            frames = { frameCount(Base64.getDecoder().decode(base64), FileType.Psbt, format, density) },
            draw = { QRCodeUtils.generateSmartPSBTQR(base64, format = format, density = density) }
        )

        suspend fun transaction(hex: String, format: OutputFormat, density: QRDensity): QrDrawing = inTurn(
            frames = { frameCount(hex.hexToByteArray(), FileType.Transaction, format, density) },
            draw = { QRCodeUtils.generateRawTxQR(hex, format = format, density = density) }
        )

        internal suspend fun inTurn(frames: () -> Int, draw: () -> AnimatedQRResult?): QrDrawing =
            withContext(oneAtATime) { drawing(frames, draw) }

        /** How many codes [bytes] take, counted by the encoders that draw them. */
        internal fun frameCount(bytes: ByteArray, type: FileType, format: OutputFormat, density: QRDensity): Int =
            when (format) {
                OutputFormat.BBQR -> try {
                    SplitResult.fromData(bytes, type, DensitySettings.getBBQrSplitOptions(density)).parts.size
                } catch (_: SplitError.CannotFit) {
                    Int.MAX_VALUE // More than the 1295 the format can number
                }
                OutputFormat.UR_LEGACY, OutputFormat.UR_MODERN -> {
                    val (max, min) = DensitySettings.getURFragmentLengths(density)
                    // The UR type only changes the text in front, not how many parts there are
                    UREncoder(UR.fromBytes(bytes), max, min, 0).seqLen
                }
            }

        internal fun drawing(frames: () -> Int, draw: () -> AnimatedQRResult?): QrDrawing = try {
            if (frames() > MAX_FRAMES) TooLarge else draw()?.let(::Drawn) ?: Failed
        } catch (_: OutOfMemoryError) {
            // The images drawn so far are dropped with it, so the app carries on
            TooLarge
        } catch (e: Exception) {
            AppLog.e("QrDrawing", e) { "Drawing the QR failed" }
            Failed
        }
    }
}

/**
 * Whether [next] takes this one's place on screen. A QR that is showing stays when the same content
 * can't be drawn in another format or density; anything else gives way, so that what is shown is
 * always the content asked for.
 */
fun QrDrawing.givesWayTo(next: QrDrawing, sameContent: Boolean): Boolean =
    next is QrDrawing.Drawn || this !is QrDrawing.Drawn || !sameContent

/** Why the QR on screen stayed ([givesWayTo]), for the user. Null when [next] was drawn. */
fun keptQrMessage(next: QrDrawing): String? = when (next) {
    is QrDrawing.Drawn -> null
    QrDrawing.TooLarge -> "That would take too many QR codes. The previous one is still shown."
    QrDrawing.Failed -> "Couldn't draw that QR code. The previous one is still shown."
}

/** Whether what a QR shows could be saved as a file instead, which a missing QR's message points to. */
enum class FileSaving {
    /** Not on this screen: it shows a transaction that was scanned, not signed. */
    NONE,

    /** A Save to File button is under the QR. */
    BUTTON,

    /** Signed here, but PSBT files are off, so there is no button. */
    TURNED_OFF
}

/** What stands in the QR's place when there is none, for the user. Null when there is one. */
fun QrDrawing.missingQrMessage(
    format: OutputFormat,
    density: QRDensity,
    fileSaving: FileSaving = FileSaving.NONE
): String? = when (this) {
    is QrDrawing.Drawn -> null
    QrDrawing.Failed -> "Couldn't draw this as a QR code. Try another format." + when (fileSaving) {
        FileSaving.BUTTON -> " Or save it to a file below."
        FileSaving.TURNED_OFF -> " $TURN_ON_FILES"
        FileSaving.NONE -> ""
    }
    QrDrawing.TooLarge -> "This would take more than ${QrDrawing.MAX_FRAMES} QR codes." + when (fileSaving) {
        FileSaving.BUTTON -> when {
            format != OutputFormat.BBQR -> " Save it to a file below, or try BBQr, which needs far fewer, if your other wallet can read it."
            density != QRDensity.HIGH -> " Save it to a file below, or try a higher density, which needs fewer."
            else -> " Save it to a file below instead."
        }
        // The other ways first: they need no second signing
        FileSaving.TURNED_OFF -> fewerCodes(format, density) +
            " $TURN_ON_FILES"
        FileSaving.NONE -> fewerCodes(format, density)
    }
}

/** Where a screen that signed something sends the user while PSBT files are off. */
private const val TURN_ON_FILES = "Turn on PSBT files in Settings → Advanced, then sign again to save it as a file."

/** Which other choice of the screen's draws fewer codes, never one already picked. */
private fun fewerCodes(format: OutputFormat, density: QRDensity): String = when {
    format != OutputFormat.BBQR -> " BBQr needs far fewer, if your other wallet can read it."
    density != QRDensity.HIGH -> " A higher density needs fewer."
    else -> ""
}
