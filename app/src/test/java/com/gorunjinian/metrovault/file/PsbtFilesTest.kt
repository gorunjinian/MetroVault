package com.gorunjinian.metrovault.file

import com.gorunjinian.metrovault.core.file.readAtMost
import com.gorunjinian.metrovault.domain.service.file.PsbtFileExport
import com.gorunjinian.metrovault.domain.service.file.PsbtFiles
import com.gorunjinian.metrovault.domain.service.file.PsbtReadProblem
import com.gorunjinian.metrovault.domain.service.file.PsbtSaveResult
import com.gorunjinian.metrovault.domain.service.file.displayableFileName
import com.gorunjinian.metrovault.domain.service.scan.ScanNetwork
import com.gorunjinian.metrovault.domain.service.scan.ScannedPayload
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/** A picked file is opened only where it may be, read once and up to a limit, and only as a PSBT. */
class PsbtFilesTest {

    private val psbt = PsbtFixtures.spend
    private val base64 = Base64.getEncoder().encodeToString(psbt)
    private val hex = psbt.toHexString()

    private fun refusal(document: FakeDocument) = (PsbtFiles.read(document) as PsbtFiles.ReadResult.Refused).problem
    private fun refusal(text: String) = refusal(FakeDocument(text.encodeToByteArray()))
    private fun loaded(content: ByteArray) = (PsbtFiles.read(FakeDocument(content)) as PsbtFiles.ReadResult.Loaded).scan.payload

    // ==================== Where a document may come from ====================

    @Test
    fun androidsOwnProvidersAreAccepted() {
        for (authority in listOf(STORAGE, "com.android.providers.downloads.documents", "com.android.providers.media.documents")) {
            assertTrue(authority, PsbtFiles.read(FakeDocument(psbt, authority = authority)) is PsbtFiles.ReadResult.Loaded)
        }
    }

    @Test
    fun anythingElseIsNeitherOpenedWrittenNorDeleted() {
        val export = PsbtFileExport.signedPsbt(base64)!!
        val elsewhere = listOf(
            "file" to null, "file" to STORAGE, "android.resource" to STORAGE, null to null, null to STORAGE, "content" to null,
            "content" to "", "content" to "com.google.android.apps.docs.storage", "content" to "com.gorunjinian.metrovault",
            // Another user's storage, and look-alikes
            "content" to "10@$STORAGE", "content" to "$STORAGE.evil", "content" to "evil.$STORAGE",
            "content" to "COM.ANDROID.EXTERNALSTORAGE.DOCUMENTS", "CONTENT" to STORAGE, "content" to " $STORAGE"
        )
        for ((scheme, authority) in elsewhere) {
            val document = FakeDocument(psbt, scheme, authority)
            assertEquals("$scheme $authority", PsbtReadProblem.UNSUPPORTED_LOCATION, refusal(document))
            assertEquals("$scheme $authority", PsbtSaveResult.UNSUPPORTED_LOCATION, PsbtFiles.save(document, export))
            PsbtFiles.discard(FakeDocument(ByteArray(0), scheme, authority).also { assertFalse(it.deleted) })
            assertEquals("$scheme $authority", 0, document.opened + document.written)
            assertFalse("$scheme $authority", document.deleted)
        }
    }

    // ==================== What a file may hold ====================

    @Test
    fun binaryBase64AndHexAllGiveTheSamePsbt() {
        val expected = ScannedPayload.Psbt(base64, com.gorunjinian.metrovault.core.qr.OutputFormat.UR_MODERN, setOf("73c5da0a"), ScanNetwork.TESTNET)
        val wrapped = Base64.getMimeEncoder(76, "\r\n".encodeToByteArray()).encodeToString(psbt)
        for (text in listOf(base64, "$base64\n", "  $base64\r\n\r\n", wrapped, hex, hex.uppercase(), "$hex\n")) {
            assertEquals(text.take(20), expected, loaded(text.encodeToByteArray()))
        }
        assertEquals(expected, loaded(psbt))
    }

    @Test
    fun whatIsReadSaysItCameFromAFile() {
        // Or a refusal further on would start the camera, whose permission request locks the app
        for (content in listOf(psbt, PsbtFixtures.message)) {
            assertTrue((PsbtFiles.read(FakeDocument(content)) as PsbtFiles.ReadResult.Loaded).scan.fromFile)
        }
    }

    @Test
    fun aMessageSigningPsbtIsKeptApartFromATransaction() {
        assertTrue(loaded(PsbtFixtures.message) is ScannedPayload.MessagePsbt)
    }

    @Test
    fun secretsAndEverythingElseAQrMayHoldAreNotTaken() {
        val others = listOf(
            "", " \n", "hello", PsbtFixtures.WORDS,
            "000000000000000000000000000000000000000000000003",
            "5HueCGU8rMjxEXxiPuD5BDku4MkFqeZyd4dZ1jvhTVqvbTLvyTJ",
            "bc1qcr8te4kr609gcawutmrza0j4xv80jy8z306fyu",
            "ur:crypto-psbt/hdcxlkahssqzwfvslofzoxwkrewngotktbmwjkwdcmnefsaaehrlolkskncnktlbaypkvoonhknt",
            "PSBT", "a PSBT: $base64"
        )
        for (text in others) assertEquals(text.take(30), PsbtReadProblem.NOT_A_PSBT, refusal(text))
        // 16 raw bytes that would make a CompactSeedQR, and bytes that aren't text
        assertEquals(PsbtReadProblem.NOT_A_PSBT, refusal(FakeDocument(ByteArray(16) { it.toByte() })))
        assertEquals(PsbtReadProblem.NOT_A_PSBT, refusal(FakeDocument(ByteArray(64) { 0xff.toByte() })))
    }

    @Test
    fun aDamagedPsbtIsSaidToBeOne() {
        // Cut short at every length, extended, and broken as text
        for (size in 5 until psbt.size) assertEquals("$size", PsbtReadProblem.DAMAGED_PSBT, refusal(FakeDocument(psbt.copyOf(size))))
        assertEquals(PsbtReadProblem.DAMAGED_PSBT, refusal(FakeDocument(psbt + 0)))
        assertEquals(PsbtReadProblem.DAMAGED_PSBT, refusal(FakeDocument(psbt + "\n".encodeToByteArray())))
        assertEquals(PsbtReadProblem.DAMAGED_PSBT, refusal(hex.dropLast(1)))
        assertEquals(PsbtReadProblem.DAMAGED_PSBT, refusal(base64.take(40)))
    }

    @Test
    fun aDamagedByteNeverEscapesAsAnException() {
        for (i in psbt.indices) for (value in listOf(0x00, 0x7f, 0xfd, 0xfe, 0xff)) {
            val changed = psbt.copyOf().also { it[i] = value.toByte() }
            val result = PsbtFiles.read(FakeDocument(changed))
            assertTrue("byte $i = $value: $result", (result as? PsbtFiles.ReadResult.Refused)?.problem != PsbtReadProblem.UNREADABLE)
        }
    }

    // ==================== Limits and failures ====================

    @Test
    fun readingStopsAtTheLimit() {
        assertArrayEquals(ByteArray(10), ByteArray(10).inputStream().readAtMost(10))
        assertNull(ByteArray(11).inputStream().readAtMost(10))
        assertArrayEquals(ByteArray(0), ByteArray(0).inputStream().readAtMost(0))
        assertNull(ByteArray(1).inputStream().readAtMost(0))

        val endless = EndlessStream()
        assertNull(endless.readAtMost(PsbtFiles.MAX_FILE_BYTES))
        assertTrue("${endless.read}", endless.read <= PsbtFiles.MAX_FILE_BYTES + 64 * 1024)
    }

    @Test
    fun aFileOverTheLimitIsTooLargeEvenIfItStartsAsAPsbt() {
        assertEquals(PsbtReadProblem.TOO_LARGE, refusal(FakeDocument(psbt.copyOf(PsbtFiles.MAX_FILE_BYTES + 1))))
        assertEquals(PsbtReadProblem.DAMAGED_PSBT, refusal(FakeDocument(psbt.copyOf(PsbtFiles.MAX_FILE_BYTES))))
    }

    @Test
    fun aFileIsOpenedOnceSoItCantChangeUnderTheReview() {
        val document = FakeDocument(psbt)
        PsbtFiles.read(document)
        assertEquals(1, document.opened)
    }

    @Test
    fun storageThatFailsIsUnreadable() {
        assertEquals(PsbtReadProblem.UNREADABLE, refusal(FakeDocument(content = null)))
        for (error in listOf(SecurityException(), IllegalStateException(), OutOfMemoryError(), StackOverflowError())) {
            val document = object : com.gorunjinian.metrovault.core.file.PickedDocument by FakeDocument(psbt) {
                override fun open() = throw error
            }
            assertEquals(PsbtFiles.ReadResult.Refused(PsbtReadProblem.UNREADABLE), PsbtFiles.read(document))
        }
    }

    // ==================== Saving ====================

    private val export = PsbtFileExport.signedPsbt(base64)!!

    @Test
    fun aSavedFileHoldsExactlyThePsbtAndOpensAgain() {
        val document = FakeDocument()
        assertEquals(PsbtSaveResult.SAVED, PsbtFiles.save(document, export))
        assertArrayEquals(psbt, document.content)
        assertFalse(document.deleted)
        assertTrue(PsbtFiles.read(document) is PsbtFiles.ReadResult.Loaded)
    }

    @Test
    fun aFileThatStoppedPartwayIsDeleted() {
        for (reached in listOf(0, 1, psbt.size - 1)) {
            val document = FakeDocument { content = it.copyOf(reached); failing("ENOSPC") }
            assertEquals(PsbtSaveResult.FAILED, PsbtFiles.save(document, export))
            assertTrue("$reached", document.deleted)
        }
    }

    @Test
    fun aFileThatReadsBackWrongIsNotCalledSaved() {
        val broken = listOf<(ByteArray) -> ByteArray?>(
            { it.copyOf(it.size - 1) }, { it + 0 }, { it.copyOf().also { b -> b[9] = (b[9] + 1).toByte() } }, { ByteArray(0) }, { null }
        )
        for (change in broken) {
            val document = FakeDocument { content = change(it) }
            assertEquals(PsbtSaveResult.FAILED, PsbtFiles.save(document, export))
            assertTrue(document.deleted)
        }
    }

    @Test
    fun aFileTheUserChoseToReplaceSurvivesAFailureBeforeWriting() {
        // Another file, a longer one starting the same, and a complete earlier copy of this PSBT
        for (existing in listOf("old notes".encodeToByteArray(), psbt + psbt, psbt)) {
            val document = FakeDocument(existing) { failing("EROFS") }
            assertEquals(PsbtSaveResult.FAILED, PsbtFiles.save(document, export))
            assertFalse(document.deleted)
            assertArrayEquals(existing, document.content)
        }
    }

    @Test
    fun writingErrorsNeverEscape() {
        for (error in listOf(SecurityException(), OutOfMemoryError())) {
            assertEquals(PsbtSaveResult.FAILED, PsbtFiles.save(FakeDocument { throw error }, export))
        }
    }

    @Test
    fun onlyAnEmptyFileIsDiscarded() {
        assertTrue(FakeDocument().also(PsbtFiles::discard).deleted)
        assertFalse(FakeDocument(byteArrayOf(1)).also(PsbtFiles::discard).deleted)
        assertFalse(FakeDocument(content = null).also(PsbtFiles::discard).deleted)
    }

    // ==================== A finished transaction ====================

    @Test
    fun aFinishedTransactionIsSaidToBeOne() {
        val tx = com.gorunjinian.vaultovich.Transaction.write(PsbtFixtures.transaction)
        // Binary, and hex text as Sparrow and this app save one, with the line end an editor adds
        for (content in listOf(tx, tx.toHexString().encodeToByteArray(), "${tx.toHexString().uppercase()}\r\n".encodeToByteArray())) {
            assertEquals(PsbtReadProblem.FINISHED_TRANSACTION, refusal(FakeDocument(content)))
        }
    }

    @Test
    fun onlyAWholeTransactionIsCalledOne() {
        val tx = com.gorunjinian.vaultovich.Transaction.write(PsbtFixtures.transaction)
        val hex = tx.toHexString()
        for (content in listOf(tx.copyOf(tx.size - 1), tx + 0, hex.dropLast(2).encodeToByteArray(), "$hex 00".encodeToByteArray())) {
            assertEquals(PsbtReadProblem.NOT_A_PSBT, refusal(FakeDocument(content)))
        }
    }

    // ==================== The file's name ====================

    @Test
    fun theReviewIsToldTheFilesName() {
        val read = PsbtFiles.read(FakeDocument(PsbtFixtures.spend, nameGiven = { "Sparrow tx.psbt" })) as PsbtFiles.ReadResult.Loaded
        assertEquals("Sparrow tx.psbt", read.scan.fileName)
        assertTrue(read.scan.fromFile)
    }

    @Test
    fun aFileWithoutANameIsReadAllTheSame() {
        val names = listOf<() -> String?>({ null }, { "" }, { "\u202e\u200b" }, { failing("provider gone") }, { throw SecurityException() })
        for (name in names) {
            val read = PsbtFiles.read(FakeDocument(PsbtFixtures.spend, nameGiven = name))
            assertNull((read as PsbtFiles.ReadResult.Loaded).scan.fileName)
        }
    }

    @Test
    fun theNameIsAskedOnlyOfAPsbtFromAndroidsStorage() {
        val elsewhere = FakeDocument(PsbtFixtures.spend, authority = "com.example.files", nameGiven = { "x.psbt" })
        PsbtFiles.read(elsewhere)
        assertEquals(0, elsewhere.named)
        val notAPsbt = FakeDocument("hello".encodeToByteArray(), nameGiven = { "x.psbt" })
        PsbtFiles.read(notAPsbt)
        assertEquals(0, notAPsbt.named)
    }

    @Test
    fun anOrdinaryNameIsShownAsItIs() {
        for (name in listOf("a1b2c3d4-signed.psbt", "Überweisung März.psbt", "交易 2026.psbt", "פסבט.psbt", "tx 🚀.psbt")) {
            assertEquals(name, displayableFileName(name))
        }
        assertNull(displayableFileName(null))
    }

    @Test
    fun aNameCantDisguiseItself() {
        // A right-to-left override would show "tx\u202egpj.psbt" as "txtbsp.jpg"
        assertEquals("txgpj.psbt", displayableFileName("tx\u202egpj.psbt"))
        for (hidden in listOf("\u200b", "\u200e", "\u200f", "\u2066", "\u2069", "\u061c", "\ufeff", "\u0000", "\u001b", "\ue000")) {
            assertEquals(hidden.codePointAt(0).toString(16), "tx.psbt", displayableFileName("tx${hidden}.psbt"))
        }
        // Lines and runs of space become one space, none at either end
        assertEquals("a b c.psbt", displayableFileName("\n a\t\r\nb\u2028\u00a0 c.psbt  "))
        assertNull(displayableFileName(" \u200b\n\u202e "))
    }

    @Test
    fun markPilesAreCut() {
        // Hundreds of combining marks on one letter would draw over the rest of the review
        val zalgo = "t" + "\u0301".repeat(300) + "x.psbt"
        assertEquals("t\u0301\u0301x.psbt", displayableFileName(zalgo))
        // Marks that belong, such as a decomposed é, stay
        assertEquals("Re\u0301sume\u0301.psbt", displayableFileName("Re\u0301sume\u0301.psbt"))
        // Nor can a mark start the name, or hang on a space
        assertEquals("x.psbt", displayableFileName("\u0301x.psbt"))
        assertEquals("a b.psbt", displayableFileName("a \u0301b.psbt"))
    }

    @Test
    fun aLongNameKeepsItsEnd() {
        val long = "a".repeat(100) + "-final-signed.psbt"
        val shown = displayableFileName(long)!!
        assertTrue(shown, shown.endsWith("final-signed.psbt"))
        assertTrue(shown, shown.startsWith("aaaa") && "…" in shown)
        assertEquals(61, shown.codePointCount(0, shown.length))
        // Never split between the two halves of a character
        val emoji = "🚀".repeat(80) + ".psbt"
        val cut = displayableFileName(emoji)!!
        // An unpaired half shows up as a code point of its own
        assertTrue(cut, cut.codePoints().noneMatch { Character.getType(it) == Character.SURROGATE.toInt() })
        assertTrue(cut.endsWith(".psbt"))
        assertEquals(61, cut.codePointCount(0, cut.length))
        assertEquals(64, displayableFileName("b".repeat(64))!!.length)
    }
}
