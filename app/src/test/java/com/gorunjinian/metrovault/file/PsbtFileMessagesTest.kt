package com.gorunjinian.metrovault.file

import com.gorunjinian.metrovault.domain.service.file.PsbtFileTransfers.ImportState
import com.gorunjinian.metrovault.domain.service.file.PsbtFiles
import com.gorunjinian.metrovault.domain.service.file.PsbtReadProblem
import com.gorunjinian.metrovault.domain.service.scan.ChooseReason
import com.gorunjinian.metrovault.domain.service.scan.KeyMatch
import com.gorunjinian.metrovault.domain.service.scan.ScanAction
import com.gorunjinian.metrovault.domain.service.scan.ScanContext
import com.gorunjinian.metrovault.domain.service.scan.ScanRouter
import com.gorunjinian.metrovault.domain.service.scan.ScannedPayload
import com.gorunjinian.metrovault.domain.service.scan.WalletTarget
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
    fun theUnlockScreenNeverHintsAtAnotherPassword() {
        assertNull(ImportState.None.unlockMessage)
        val states = listOf(ImportState.Reading, ImportState.Waiting, ImportState.TimedOut) +
            PsbtReadProblem.entries.map { ImportState.Refused(it) }
        for (state in states) {
            val message = state.unlockMessage!!
            for (word in listOf("vault", "decoy", "duress", "main ")) assertFalse(message, word in message.lowercase())
        }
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
}
