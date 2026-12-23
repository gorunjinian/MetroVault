package com.gorunjinian.metrovault.feature.transaction

import com.gorunjinian.metrovault.domain.service.psbt.PsbtUtils
import com.gorunjinian.metrovault.domain.service.psbt.SigningError
import com.gorunjinian.metrovault.domain.service.psbt.SigningResult
import org.junit.Assert.assertNull
import org.junit.Assert.assertArrayEquals
import android.app.Application
import com.gorunjinian.metrovault.core.qr.OutputFormat
import com.gorunjinian.metrovault.data.model.InputSigningRefusal
import com.gorunjinian.metrovault.domain.service.scan.CompletedScan
import com.gorunjinian.metrovault.domain.service.scan.ScannedPayload
import com.gorunjinian.metrovault.feature.transaction.ScanPSBTViewModel.Stage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import com.gorunjinian.metrovault.core.qr.QrDrawing
import com.gorunjinian.metrovault.file.PsbtFixtures
import com.gorunjinian.vaultovich.Transaction
import java.util.Base64
import org.junit.Test

/**
 * The Sign PSBT flow's decisions that need no wallet: how it starts, which scans it refuses, and
 * what a refused signing attempt says.
 */
class ScanPSBTViewModelTest {

    private fun viewModel() = ScanPSBTViewModel(Application())

    private val text = CompletedScan(ScannedPayload.Text("hello"), "hello")

    @Test
    fun withoutAHandedScanItOpensTheCamera() {
        val viewModel = viewModel()
        assertEquals(Stage.Starting, viewModel.uiState.value.stage)

        viewModel.begin(null)
        assertEquals(Stage.Scanning(), viewModel.uiState.value.stage)
    }

    @Test
    fun aScanThatIsntAPsbtKeepsTheCameraAndSaysWhy() {
        val viewModel = viewModel()
        viewModel.begin(null)

        assertFalse(viewModel.onScan(text))
        assertEquals(
            Stage.Scanning("This QR code holds plain text, not a transaction to sign."),
            viewModel.uiState.value.stage
        )

        viewModel.scanAgain()
        assertEquals(Stage.Scanning(), viewModel.uiState.value.stage)
    }

    @Test
    fun aMessageSigningPsbtPointsToSignMessage() {
        // The review has no place for the message, so signing here would sign it unseen
        val messagePsbt = ScannedPayload.MessagePsbt("cHNidP8BAAoCAAAAAAAAAAAAAA==", OutputFormat.UR_LEGACY, emptySet())
        val viewModel = viewModel()
        viewModel.begin(null)

        assertFalse(viewModel.onScan(CompletedScan(messagePsbt, null)))
        assertEquals(
            Stage.Scanning(
                "This QR code holds a message-signing request, not a transaction to sign. " +
                    "Sign it from Sign/Verify Message, which shows you the message first."
            ),
            viewModel.uiState.value.stage
        )
    }

    @Test
    fun onlyTheFirstStartCounts() {
        val viewModel = viewModel()
        viewModel.begin(null)
        // The screen starting again (it was recomposed) must not replay a scan
        viewModel.begin(text)
        assertEquals(Stage.Scanning(), viewModel.uiState.value.stage)
    }

    @Test
    fun aHandedScanThatIsntAPsbtOpensTheCameraWithTheReason() {
        val viewModel = viewModel()
        viewModel.begin(text)
        assertEquals(
            Stage.Scanning("This QR code holds plain text, not a transaction to sign."),
            viewModel.uiState.value.stage
        )
    }

    private fun failure(vararg refusals: InputSigningRefusal) = SigningResult.Failure(
        SigningError.entries.first(),
        "Refused.",
        refusals.toList()
    )

    @Test
    fun onlyMissingPreviousTransactionsCanBeSignedAnyway() {
        val missing = failure(InputSigningRefusal.MissingPreviousTransaction(0), InputSigningRefusal.KeyMismatch(1))
        assertTrue(missing.canSignAnyway)
        assertTrue(missing.reviewMessage.startsWith("Refused.\n\n"))
        assertTrue(
            "says when waiving is safe",
            "not signed any of these inputs before, in this or any other PSBT" in missing.reviewMessage
        )

        for (other in listOf(failure(InputSigningRefusal.KeyMismatch(0)), failure())) {
            assertFalse(other.canSignAnyway)
            assertEquals("Refused.", other.reviewMessage)
        }
    }

    @Test
    fun theSignAnywayNoteSaysWhatSigningTwiceRisks() {
        // "Sign Anyway" is what a disguised input of the wallet's own (a two-round fee attack) is
        // refused with, so the note is the last thing between the user and a second signature
        val note = failure(InputSigningRefusal.MissingPreviousTransaction(0)).reviewMessage
        assertTrue(note, "Signing the same inputs twice enables a fee attack." in note)
    }

    @Test
    fun aPsbtFromAFileNeverStartsTheCameraUntilTheUserScans() {
        // One that is refused, since opening a transaction needs the wallet
        val refused = ScannedPayload.MessagePsbt("cHNidP8BAAoCAAAAAAAAAAAAAA==", OutputFormat.UR_MODERN, emptySet())
        val fromFile = viewModel()
        fromFile.begin(CompletedScan(refused, null, fromFile = true, fileName = "tx.psbt"))
        // With this set, the screen shows the reason alone where the camera would be
        assertTrue(fromFile.uiState.value.openedFromFile)
        assertEquals("tx.psbt", fromFile.uiState.value.fileName)
        assertTrue((fromFile.uiState.value.stage as Stage.Scanning).error.isNotEmpty())
        fromFile.scanAgain()
        assertFalse(fromFile.uiState.value.openedFromFile)
        // Or the next PSBT scanned would be reviewed as coming from that file
        assertNull(fromFile.uiState.value.fileName)
        assertEquals(Stage.Scanning(), fromFile.uiState.value.stage)

        val scanned = viewModel()
        scanned.begin(CompletedScan(refused, null))
        assertFalse(scanned.uiState.value.openedFromFile)
    }

    private val signedPsbt = Base64.getEncoder().encodeToString(PsbtFixtures.spend)
    private val finalizedHex = Transaction.write(PsbtFixtures.transaction).toHexString()

    private fun signed(finalizedTx: String? = null, showsFinalized: Boolean = false) = Stage.Signed(
        signing = SigningResult.Success(PsbtUtils.parsePsbt(signedPsbt)!!),
        canFinalize = true,
        drawing = QrDrawing.TooLarge,
        finalizedTx = finalizedTx,
        showsFinalized = showsFinalized
    )

    @Test
    fun saveToFileSavesTheVersionOnScreen() {
        val psbt = signed().fileToSave()!!
        assertTrue(psbt.suggestedName.endsWith("-signed.psbt"))
        assertArrayEquals(PsbtFixtures.spend, psbt.bytes())

        // Finalized once, then switched back: the PSBT again
        assertTrue(signed(finalizedHex, showsFinalized = false).fileToSave()!!.suggestedName.endsWith("-signed.psbt"))

        val transaction = signed(finalizedHex, showsFinalized = true).fileToSave()!!
        assertTrue(transaction.suggestedName.endsWith("-final.txn"))
        assertEquals(finalizedHex, transaction.bytes().decodeToString())
    }

    @Test
    fun aFinalizedViewWithNoTransactionSavesNothing() {
        // Never shown this way, but the PSBT must not be saved under the transaction's name either
        assertNull(signed(finalizedTx = null, showsFinalized = true).fileToSave())
    }
}
