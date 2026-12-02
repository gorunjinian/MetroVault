package com.gorunjinian.metrovault.feature.scan

import com.gorunjinian.metrovault.domain.service.scan.CompletedScan
import com.gorunjinian.metrovault.domain.service.scan.InvalidKind
import com.gorunjinian.metrovault.domain.service.scan.ScanSession
import com.gorunjinian.metrovault.domain.service.scan.ScannedPayload
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the Scanned Text screen shows: the text exactly as read, or why there is none. */
class ScannedTextViewTest {

    /** Scan [text] as a plain QR, through the real session. */
    private fun scan(text: String): CompletedScan = (ScanSession().receive(text) as ScanSession.Update.Complete).scan

    @Test
    fun `text is shown exactly as it was read`() {
        val text = "  Hello, world!\n\tSecond line.  "
        val shown = ScannedTextView.of(scan(text)) as ScannedTextView.Shown
        assertEquals("every space and line break is kept", text, shown.text)
        assertEquals("31 characters on 2 lines", shown.summary)
    }

    @Test
    fun `the summary counts characters as a reader sees them`() {
        assertEquals("1 character", textSummary("a"))
        assertEquals("5 characters", textSummary("hello"))
        // An emoji is one character, though it takes two UTF-16 units
        assertEquals("2 characters", textSummary("a😀"))
        // A final line break starts no line anyone sees
        assertEquals("6 characters", textSummary("hello\n"))
        assertEquals("6 characters on 3 lines", textSummary("a\nb\r\nc"))
    }

    @Test
    fun `blank text says so instead of showing nothing`() {
        val view = ScannedTextView.of(CompletedScan(ScannedPayload.Text("   "), "   ")) as ScannedTextView.Unshown
        assertEquals("This QR code holds only blank space (3 characters).", view.message)
        assertTrue("blank text is no fault", !view.isProblem)
    }

    @Test
    fun `anything but text is explained`() {
        val missing = ScannedTextView.of(null) as ScannedTextView.Unshown
        assertTrue(missing.isProblem)

        val transaction = ScannedTextView.of(CompletedScan(ScannedPayload.RawTransaction("00", "txid"), null))
        assertEquals(
            "This QR code holds a finished transaction, not plain text.",
            (transaction as ScannedTextView.Unshown).message
        )
        val damaged = ScannedTextView.of(CompletedScan(ScannedPayload.Invalid(InvalidKind.PSBT, "Damaged."), null))
        assertEquals("Damaged.", (damaged as ScannedTextView.Unshown).message)
    }
}
