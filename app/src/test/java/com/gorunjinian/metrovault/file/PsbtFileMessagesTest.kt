package com.gorunjinian.metrovault.file

import com.gorunjinian.metrovault.core.qr.FileSaving
import com.gorunjinian.metrovault.domain.service.file.PsbtFileTransfers.ImportState
import com.gorunjinian.metrovault.domain.service.file.PsbtFileTransfers.SaveState
import com.gorunjinian.metrovault.domain.service.file.PsbtSaveResult
import com.gorunjinian.metrovault.domain.service.file.PsbtFiles
import com.gorunjinian.metrovault.domain.service.file.PsbtReadProblem
import com.gorunjinian.metrovault.domain.service.scan.ChooseReason
import com.gorunjinian.metrovault.domain.service.scan.KeyMatch
import com.gorunjinian.metrovault.domain.service.scan.ScanAction
import com.gorunjinian.metrovault.domain.service.scan.ScanContext
import com.gorunjinian.metrovault.domain.service.scan.ScanRouter
import com.gorunjinian.metrovault.domain.service.scan.ScannedPayload
import com.gorunjinian.metrovault.domain.service.scan.WalletTarget
import com.gorunjinian.metrovault.feature.file.FileNotice
import com.gorunjinian.metrovault.feature.file.SaveToFile
import com.gorunjinian.metrovault.feature.file.fileNotice
import com.gorunjinian.metrovault.feature.file.message
import com.gorunjinian.metrovault.feature.file.unlockMessage
import com.gorunjinian.metrovault.feature.scan.HomeScanStep
import com.gorunjinian.metrovault.feature.scan.homeStep
import com.gorunjinian.metrovault.feature.scan.pickerMessage
import com.gorunjinian.metrovault.feature.scan.unopenedMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the user reads about a PSBT file, from the unlock screen to the wallet it goes to. */
class PsbtFileMessagesTest {

    private val router = ScanRouter { null }
    private val read = listOf(PsbtFixtures.spend, PsbtFixtures.message).map {
        (PsbtFiles.read(FakeDocument(it)) as PsbtFiles.ReadResult.Loaded).scan
    }

    @Test
    fun everyProblemHasItsOwnMessage() {
        val messages = PsbtReadProblem.entries.map { it.message }
        assertEquals(messages.size, messages.toSet().size)
        for (problem in PsbtReadProblem.entries) assertEquals(problem.message, ImportState.Refused(problem).unlockMessage)
    }

    @Test
    fun aFinishedTransactionIsCalledWhatItIs() {
        assertEquals("That file holds a finished transaction, not a PSBT.", PsbtReadProblem.FINISHED_TRANSACTION.message)
    }

    @Test
    fun theUnlockScreenNeverHintsAtAnotherPassword() {
        assertNull(ImportState.None.unlockMessage)
        val states = listOf(ImportState.Reading, ImportState.Waiting, ImportState.TimedOut) +
            PsbtReadProblem.entries.map { ImportState.Refused(it) }
        val messages = states.map { it.unlockMessage!! } + PsbtSaveResult.entries.map { it.message } +
            fileNotice(ImportState.None, SaveState.Saving)!!.text
        for (message in messages) {
            for (word in listOf("vault", "decoy", "duress", "main ")) assertFalse(message, word in message.lowercase())
        }
    }

    @Test
    fun everySaveResultHasItsOwnMessage() {
        val messages = PsbtSaveResult.entries.map { it.message }
        assertEquals(messages.size, messages.toSet().size)
        for (result in PsbtSaveResult.entries.filter { it != PsbtSaveResult.SAVED }) {
            assertTrue(result.message, "saved" !in result.message.lowercase() || "nothing was saved" in result.message.lowercase())
        }
    }

    @Test
    fun theUnlockScreenSaysHowASaveEnded() {
        assertNull(fileNotice(ImportState.None, SaveState.None))
        assertEquals(FileNotice("Saving the file…", FileNotice.Kind.WORKING), fileNotice(ImportState.None, SaveState.Saving))
        assertEquals(
            FileNotice("File saved.", FileNotice.Kind.DONE),
            fileNotice(ImportState.None, SaveState.Done(PsbtSaveResult.SAVED))
        )
        for (result in PsbtSaveResult.entries.filter { it != PsbtSaveResult.SAVED }) {
            assertEquals(FileNotice.Kind.PROBLEM, fileNotice(ImportState.None, SaveState.Done(result))!!.kind)
        }
    }

    @Test
    fun theUnlockScreenSaysHowOpeningAFileWent() {
        assertEquals(FileNotice.Kind.WORKING, fileNotice(ImportState.Reading, SaveState.None)!!.kind)
        assertEquals(FileNotice.Kind.DONE, fileNotice(ImportState.Waiting, SaveState.None)!!.kind)
        assertEquals(FileNotice.Kind.PROBLEM, fileNotice(ImportState.TimedOut, SaveState.None)!!.kind)
        for (problem in PsbtReadProblem.entries) {
            assertEquals(FileNotice(problem.message, FileNotice.Kind.PROBLEM), fileNotice(ImportState.Refused(problem), SaveState.None))
        }
        // Opening is the later of the two: the pause that the picker causes forgets how a save ended
        assertEquals(FileNotice.Kind.WORKING, fileNotice(ImportState.Reading, SaveState.Done(PsbtSaveResult.FAILED))!!.kind)
    }

    @Test
    fun theFingerprintPromptWaitsForWorkAndProblemsOnly() {
        // Unlocking forgets the notice: a failure would go unseen, and work unfinished
        val notices = listOf(ImportState.Reading, ImportState.Waiting, ImportState.TimedOut).map { fileNotice(it, SaveState.None)!! } +
            PsbtReadProblem.entries.map { fileNotice(ImportState.Refused(it), SaveState.None)!! } +
            fileNotice(ImportState.None, SaveState.Saving)!! +
            PsbtSaveResult.entries.map { fileNotice(ImportState.None, SaveState.Done(it))!! }
        for (notice in notices) assertEquals(notice.text, notice.kind != FileNotice.Kind.DONE, notice.holdsAutoPrompt)
        assertEquals(2, notices.count { !it.holdsAutoPrompt })
    }

    @Test
    fun withNoWalletAFileIsSpokenOfAsAFile() {
        for (scan in read) {
            val action = router.route(scan.payload, ScanContext(emptyList()))
            assertTrue(action is ScanAction.Unsupported)
            assertNull("nothing to open", action.homeStep())
            val message = action.unopenedMessage(scan.payload, inWallet = false, fromFile = true)
            assertTrue(message, message.startsWith("This file holds"))
            assertFalse(message, "QR" in message || "scan" in message.lowercase())
            // The scanner's own wording is as it was
            val scanned = action.unopenedMessage(scan.payload, inWallet = false, fromFile = false)
            assertEquals(action.unopenedMessage(scan.payload, inWallet = false), scanned)
            assertTrue(scanned, scanned.startsWith("This QR code holds"))
        }
    }

    @Test
    fun choosingAWalletForAFileNeverMentionsAQrCode() {
        for (scan in read) {
            val payload = scan.payload
            val action = when (payload) {
                is ScannedPayload.Psbt ->
                    ScanAction.SignPsbt(payload, target, KeyMatch.NOT_MATCHED)
                is ScannedPayload.MessagePsbt ->
                    ScanAction.SignMessagePsbt(payload, target, KeyMatch.NOT_MATCHED)
                else -> error("a file holds nothing else")
            }
            assertTrue(action.homeStep() is HomeScanStep.PickWallet)
            for (reason in ChooseReason.entries) assertFalse("QR" in pickerMessage(action, reason))
        }
    }

    private val target = WalletTarget.Choose(listOf("a"), ChooseReason.NO_MATCH)

    @Test
    fun eachWayOfSavingPointsTheMissingQrToItself() {
        assertEquals(FileSaving.TURNED_OFF, SaveToFile.TurnedOff.fileSaving)
        assertEquals(FileSaving.BUTTON, SaveToFile.Button {}.fileSaving)
    }
}
