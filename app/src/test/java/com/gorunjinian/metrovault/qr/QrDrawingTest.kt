package com.gorunjinian.metrovault.qr

import com.gorunjinian.bbqr.FileType
import com.gorunjinian.metrovault.core.qr.AnimatedQRResult
import com.gorunjinian.metrovault.core.qr.OutputFormat
import com.gorunjinian.metrovault.core.qr.QRDensity
import com.gorunjinian.metrovault.core.qr.QrDrawing
import com.gorunjinian.metrovault.core.qr.QrDrawing.Companion.MAX_FRAMES
import com.gorunjinian.metrovault.core.qr.givesWayTo
import com.gorunjinian.metrovault.core.qr.keptQrMessage
import com.gorunjinian.metrovault.core.qr.FileSaving
import com.gorunjinian.metrovault.core.qr.missingQrMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** A PSBT too large for QR codes is refused before anything is drawn, and never ends the app. */
class QrDrawingTest {

    private val drawn = QrDrawing.Drawn(AnimatedQRResult(emptyList(), totalParts = 0, isAnimated = false))

    /** Nothing in it compresses, as with signatures and keys. */
    private fun bytes(size: Int) = ByteArray(size).also { Random(1).nextBytes(it) }
    private fun base64(size: Int) = Base64.getEncoder().encodeToString(bytes(size))
    private fun frames(size: Int, format: OutputFormat, density: QRDensity = QRDensity.HIGH) =
        QrDrawing.frameCount(bytes(size), FileType.Psbt, format, density)

    // ==================== The limit ====================

    @Test
    fun upToTheLimitItIsDrawnAndPastItNotEvenStarted() {
        assertEquals(drawn, QrDrawing.drawing({ 1 }, { drawn.qr }))
        assertEquals(drawn, QrDrawing.drawing({ MAX_FRAMES }, { drawn.qr }))
        for (count in listOf(MAX_FRAMES + 1, Int.MAX_VALUE)) {
            assertEquals(QrDrawing.TooLarge, QrDrawing.drawing({ count }, { error("drawing started") }))
        }
    }

    @Test
    fun runningOutOfMemoryIsTooLargeAndAnythingElseFailed() {
        assertEquals(QrDrawing.TooLarge, QrDrawing.drawing({ 1 }, { throw OutOfMemoryError() }))
        assertEquals(QrDrawing.TooLarge, QrDrawing.drawing({ throw OutOfMemoryError() }, { drawn.qr }))
        assertEquals(QrDrawing.Failed, QrDrawing.drawing({ 1 }, { null }))
        assertEquals(QrDrawing.Failed, QrDrawing.drawing({ 1 }, { throw IllegalStateException() }))
        assertEquals(QrDrawing.Failed, QrDrawing.drawing({ throw IllegalArgumentException() }, { drawn.qr }))
    }

    @Test
    fun whatFitsIsWhatTheLimitWasChosenFor() {
        for (ur in listOf(OutputFormat.UR_LEGACY, OutputFormat.UR_MODERN)) {
            assertTrue(frames(59_000, ur) <= MAX_FRAMES)
            assertTrue(frames(61_000, ur) > MAX_FRAMES)
        }
        assertTrue(frames(195_000, OutputFormat.BBQR) <= MAX_FRAMES)
        assertTrue(frames(205_000, OutputFormat.BBQR) > MAX_FRAMES)
    }

    @Test
    fun anOrdinaryPsbtFitsWhateverIsPicked() {
        for (format in OutputFormat.entries) for (density in QRDensity.entries) {
            assertTrue("$format $density", frames(10_000, format, density) <= MAX_FRAMES)
        }
    }

    @Test
    fun theLargestFileIsCountedWithoutFailing() {
        // As much as a file may hold (PsbtFiles.MAX_FILE_BYTES); BBQr can't even number its codes
        for (format in OutputFormat.entries) for (density in QRDensity.entries) {
            assertTrue("$format $density", frames(4 * 1024 * 1024, format, density) > MAX_FRAMES)
        }
    }

    @Test
    fun aLargePsbtOrTransactionIsTooLargeAndAnUnreadableOneFailed() = runBlocking {
        for (format in OutputFormat.entries) for (density in QRDensity.entries) {
            assertEquals(QrDrawing.TooLarge, QrDrawing.psbt(base64(300_000), format, density))
            assertEquals(QrDrawing.TooLarge, QrDrawing.transaction(bytes(300_000).toHexString(), format, density))
            assertEquals(QrDrawing.Failed, QrDrawing.psbt("not base64!", format, density))
            assertEquals(QrDrawing.Failed, QrDrawing.transaction("xyz", format, density))
        }
    }

    @Test
    fun tappingThroughTheFormatsDrawsOnlyWhatIsStillWanted() = runBlocking {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val drawings = AtomicInteger()
        val atOnce = AtomicInteger()
        var most = 0
        val draw = {
            most = maxOf(most, atOnce.incrementAndGet())
            drawings.incrementAndGet()
            started.countDown()
            release.await(5, TimeUnit.SECONDS)
            atOnce.decrementAndGet()
            drawn.qr
        }
        val first = launch(Dispatchers.Default) { QrDrawing.inTurn({ 1 }, draw) }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        // Each tap cancels the one before it, which is still waiting for the first to finish
        val abandoned = List(5) {
            launch(Dispatchers.Default) { QrDrawing.inTurn({ 1 }, draw) }.also { delay(20); it.cancel() }
        }
        first.cancel()
        val last = async(Dispatchers.Default) { QrDrawing.inTurn({ 1 }, draw) }
        delay(20)
        release.countDown()

        assertEquals(drawn, last.await())
        abandoned.forEach { it.join() }
        assertEquals("the first, which had started, and the last", 2, drawings.get())
        assertEquals(1, most)
    }

    // ==================== What stays on screen ====================

    @Test
    fun aQrThatIsShowingStaysWhenAnotherFormatCantBeDrawn() {
        for (next in listOf(QrDrawing.TooLarge, QrDrawing.Failed)) {
            assertFalse(drawn.givesWayTo(next, sameContent = true))
            assertNotNull(keptQrMessage(next))
        }
        assertTrue(drawn.givesWayTo(drawn, sameContent = true))
        assertNull(keptQrMessage(drawn))
    }

    @Test
    fun otherContentAlwaysTakesOver() {
        // Asked for the finalized transaction, the signed PSBT must not stay up in its place
        for (next in listOf(drawn, QrDrawing.TooLarge, QrDrawing.Failed)) assertTrue(drawn.givesWayTo(next, sameContent = false))
    }

    @Test
    fun withNoQrShowingTheNewChoiceAlwaysCounts() {
        // So the reason shown is about the format that is selected
        for (current in listOf(QrDrawing.TooLarge, QrDrawing.Failed)) {
            for (next in listOf(drawn, QrDrawing.TooLarge, QrDrawing.Failed)) assertTrue(current.givesWayTo(next, sameContent = true))
        }
    }

    @Test
    fun theMessageNeverSuggestsWhatIsAlreadyPicked() {
        for (format in OutputFormat.entries) for (density in QRDensity.entries) {
            assertNull(drawn.missingQrMessage(format, density))
            assertNotNull(QrDrawing.Failed.missingQrMessage(format, density))
            val message = QrDrawing.TooLarge.missingQrMessage(format, density)!!
            assertEquals("$format $density", format != OutputFormat.BBQR, "BBQr" in message)
            if (density == QRDensity.HIGH) assertFalse("$format $density", "higher density" in message)
            assertFalse("file" in message)
        }
    }

    @Test
    fun withASaveButtonTheMessageRecommendsAFile() {
        for (format in OutputFormat.entries) for (density in QRDensity.entries) {
            val message = QrDrawing.TooLarge.missingQrMessage(format, density, FileSaving.BUTTON)!!
            assertTrue(message, "Save it to a file below" in message)
            // The other ways out stay, and still never suggest what is already picked
            assertEquals("$format $density", format != OutputFormat.BBQR, "BBQr" in message)
            if (density == QRDensity.HIGH) assertFalse(message, "higher density" in message)
            assertTrue("save it to a file below" in QrDrawing.Failed.missingQrMessage(format, density, FileSaving.BUTTON)!!.lowercase())
            assertNull(drawn.missingQrMessage(format, density, FileSaving.BUTTON))
        }
    }

    @Test
    fun withFilesTurnedOffTheMessageSaysWhereToTurnThemOn() {
        val turnOn = "Turn on PSBT files in Settings → Advanced, then sign again to save it as a file."
        for (format in OutputFormat.entries) for (density in QRDensity.entries) {
            val message = QrDrawing.TooLarge.missingQrMessage(format, density, FileSaving.TURNED_OFF)!!
            assertTrue(message, message.endsWith(" $turnOn"))
            // What the screen offers itself comes first, unchanged
            assertEquals(QrDrawing.TooLarge.missingQrMessage(format, density) + " " + turnOn, message)
            assertFalse(message, "below" in message)
            assertEquals(
                "Couldn't draw this as a QR code. Try another format. $turnOn",
                QrDrawing.Failed.missingQrMessage(format, density, FileSaving.TURNED_OFF)
            )
            assertNull(drawn.missingQrMessage(format, density, FileSaving.TURNED_OFF))
        }
    }

    @Test
    fun aScreenThatSignedNothingNeverMentionsFiles() {
        // The raw transaction view shows a transaction scanned: there is nothing to sign again
        for (format in OutputFormat.entries) for (density in QRDensity.entries) {
            for (drawing in listOf(QrDrawing.TooLarge, QrDrawing.Failed)) {
                val message = drawing.missingQrMessage(format, density, FileSaving.NONE)!!
                assertFalse(message, "file" in message.lowercase() || "sign" in message.lowercase())
            }
        }
    }
}
