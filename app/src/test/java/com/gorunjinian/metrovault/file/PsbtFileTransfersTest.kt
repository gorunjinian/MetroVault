package com.gorunjinian.metrovault.file

import com.gorunjinian.metrovault.domain.service.file.PsbtFileExport
import com.gorunjinian.metrovault.domain.service.file.PsbtFileTransfers
import com.gorunjinian.metrovault.domain.service.file.PsbtFileTransfers.ImportState
import com.gorunjinian.metrovault.domain.service.file.PsbtFileTransfers.SaveState
import com.gorunjinian.metrovault.domain.service.file.PsbtReadProblem
import com.gorunjinian.metrovault.domain.service.file.PsbtSaveResult
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** What crosses the lock the file picker causes: one PSBT, once, and not for long. */
class PsbtFileTransfersTest {

    /** Storage whose work runs only when the test says so, as slow storage would. */
    private class HeldStorage : CoroutineDispatcher() {
        private val held = ArrayDeque<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) { held += block }
        fun finishOne() = held.removeFirst().run()
        fun finish() { while (held.isNotEmpty()) finishOne() }
    }

    private val scope = CoroutineScope(Job() + Dispatchers.Unconfined)
    private val storage = HeldStorage()

    @After
    fun close() = scope.cancel()

    private fun transfers(waitLimit: Duration = 5.minutes) = PsbtFileTransfers(scope, storage, waitLimit)
    private fun file(content: ByteArray = PsbtFixtures.spend) = FakeDocument(content)
    private val export = PsbtFileExport.signedPsbt(Base64.getEncoder().encodeToString(PsbtFixtures.spend))!!

    @Test
    fun aPsbtWaitsAndIsHandedOutOnce() {
        val transfers = transfers()
        transfers.open(file())
        assertEquals(ImportState.Reading, transfers.importState.value)
        assertNull(transfers.take())

        storage.finish()
        assertEquals(ImportState.Waiting, transfers.importState.value)
        assertNotNull(transfers.take())
        assertNull(transfers.take())
        assertEquals(ImportState.None, transfers.importState.value)
    }

    @Test
    fun askingForItTooEarlyDoesNotLoseIt() {
        // An unlock can be faster than a slow card
        val transfers = transfers()
        transfers.open(file())
        assertNull(transfers.take())
        storage.finish()
        assertNotNull(transfers.take())
    }

    @Test
    fun leavingTheAppDropsIt() {
        val transfers = transfers()
        transfers.open(file())
        storage.finish()
        transfers.dropImport()
        assertNull(transfers.take())
        assertEquals(ImportState.None, transfers.importState.value)
    }

    @Test
    fun oneStillBeingReadWhenTheAppIsLeftNeverArrives() {
        for (content in listOf(PsbtFixtures.spend, "no psbt".encodeToByteArray())) {
            val transfers = transfers()
            transfers.open(file(content))
            transfers.dropImport()
            storage.finish()
            assertNull(transfers.take())
            assertEquals(ImportState.None, transfers.importState.value)
        }
    }

    @Test
    fun itIsDroppedWhenTheTimeIsUp() = runBlocking {
        val transfers = transfers(waitLimit = 50.milliseconds)
        transfers.open(file())
        storage.finish()
        assertEquals(ImportState.Waiting, transfers.importState.value)
        withTimeout(5.seconds) { while (transfers.importState.value != ImportState.TimedOut) delay(5) }
        assertNull(transfers.take())
    }

    @Test
    fun onceTakenItsTimerIsGone() = runBlocking {
        val transfers = transfers(waitLimit = 50.milliseconds)
        transfers.open(file())
        storage.finish()
        assertNotNull(transfers.take())
        delay(200)
        assertEquals(ImportState.None, transfers.importState.value)
    }

    @Test
    fun theLimitIsTheOneAgreedOn() = assertEquals(5.minutes, PsbtFileTransfers.WAIT_LIMIT)

    @Test
    fun backingOutOfThePickerChangesNothing() {
        val transfers = transfers()
        transfers.open(null)
        assertEquals(ImportState.None, transfers.importState.value)
    }

    @Test
    fun aRefusedFileReplacesTheOneWaiting() {
        val transfers = transfers()
        transfers.open(file())
        storage.finish()
        transfers.open(file("no psbt".encodeToByteArray()))
        storage.finish()
        assertEquals(ImportState.Refused(PsbtReadProblem.NOT_A_PSBT), transfers.importState.value)
        assertNull(transfers.take())
    }

    @Test
    fun ofTwoFilesPickedOnlyTheSecondIsKept() {
        val transfers = transfers()
        transfers.open(file("no psbt".encodeToByteArray()))
        transfers.open(file(PsbtFixtures.message))
        storage.finish()
        assertEquals(ImportState.Waiting, transfers.importState.value)
        assertNotNull(transfers.take())
    }

    // ==================== Right after the unlock ====================

    @Test
    fun anUnlockQuickerThanTheStorageWaitsForIt() = runBlocking {
        val transfers = transfers()
        transfers.open(file())
        val outcome = scope.async { transfers.awaitImport() }
        assertFalse(outcome.isCompleted)
        storage.finish()
        assertEquals(ImportState.Waiting, outcome.await())
        assertNotNull(transfers.take())
    }

    @Test
    fun withNothingBeingReadTheUnlockIsNotHeldUp() = runBlocking {
        val transfers = transfers()
        assertEquals(ImportState.None, transfers.awaitImport())
        transfers.open(file("no psbt".encodeToByteArray()))
        storage.finish()
        assertEquals(ImportState.Refused(PsbtReadProblem.NOT_A_PSBT), transfers.awaitImport())
    }

    @Test
    fun storageThatHangsIsGivenUpOnForGood() = runBlocking {
        val transfers = PsbtFileTransfers(scope, storage, readLimit = 50.milliseconds)
        transfers.open(file())
        assertEquals(ImportState.Refused(PsbtReadProblem.UNREADABLE), withTimeout(5.seconds) { transfers.awaitImport() })
        // It comes back to life, long after the user has gone on to something else
        storage.finish()
        assertNull(transfers.take())
        assertEquals(ImportState.Refused(PsbtReadProblem.UNREADABLE), transfers.importState.value)
    }

    @Test
    fun aLockWhileTheUnlockWaitsLeavesNothingToOpen() = runBlocking {
        val transfers = transfers()
        transfers.open(file())
        val outcome = scope.async { transfers.awaitImport() }
        transfers.dropImport()
        assertEquals(ImportState.None, outcome.await())
        storage.finish()
        assertNull(transfers.take())
    }

    @Test
    fun aPhoneWithoutAFilePickerSaysSo() {
        val transfers = transfers()
        transfers.open(file())
        storage.finish()
        transfers.refuse(PsbtReadProblem.NO_FILE_PICKER)
        assertEquals(ImportState.Refused(PsbtReadProblem.NO_FILE_PICKER), transfers.importState.value)
        assertNull(transfers.take())
    }

    // ==================== Saving ====================

    @Test
    fun savingSurvivesTheLockThatDropsAnImport() {
        val transfers = transfers()
        val document = FakeDocument()
        transfers.prepareSave(export)
        transfers.dropImport() // The pause that opening the picker causes
        transfers.save(document)
        assertEquals(SaveState.Saving, transfers.saveState.value)
        storage.finish()
        assertEquals(SaveState.Done(PsbtSaveResult.SAVED), transfers.saveState.value)
        assertArrayEquals(PsbtFixtures.spend, document.content)
    }

    @Test
    fun whatWasToBeSavedIsWrittenOnce() {
        val transfers = transfers()
        transfers.prepareSave(export)
        transfers.save(FakeDocument())
        storage.finish()

        val second = FakeDocument()
        transfers.save(second)
        storage.finish()
        assertEquals(0, second.written)
        assertTrue(second.deleted)
        assertEquals(SaveState.Done(PsbtSaveResult.NOTHING_TO_SAVE), transfers.saveState.value)
    }

    @Test
    fun backingOutForgetsWhatWasToBeSaved() {
        val transfers = transfers()
        transfers.prepareSave(export)
        transfers.save(null)
        assertEquals(SaveState.None, transfers.saveState.value)

        val later = FakeDocument("mine".encodeToByteArray())
        transfers.save(later)
        storage.finish()
        assertEquals(SaveState.Done(PsbtSaveResult.NOTHING_TO_SAVE), transfers.saveState.value)
        assertFalse(later.deleted)
    }

    @Test
    fun closingTheAppDoesNotCutAWriteShort() {
        val transfers = transfers()
        val document = FakeDocument()
        transfers.prepareSave(export)
        transfers.save(document)
        scope.cancel()
        storage.finish()
        assertArrayEquals(PsbtFixtures.spend, document.content)
    }

    @Test
    fun anEarlierSaveNeverSpeaksForALaterOne() {
        val transfers = transfers()
        transfers.prepareSave(export)
        transfers.save(FakeDocument())
        transfers.prepareSave(export)
        transfers.save(FakeDocument { failing("ENOSPC") })

        // The first file is done, the second isn't: "saved" would be read as being about the second
        storage.finishOne()
        assertEquals(SaveState.Saving, transfers.saveState.value)
        storage.finish()
        assertEquals(SaveState.Done(PsbtSaveResult.FAILED), transfers.saveState.value)
    }

    @Test
    fun backingOutOfAnotherSaveStillTellsHowTheFirstEnded() {
        val transfers = transfers()
        transfers.prepareSave(export)
        transfers.save(FakeDocument())
        transfers.prepareSave(export)
        assertEquals(SaveState.Saving, transfers.saveState.value)
        transfers.save(null)
        storage.finish()
        assertEquals(SaveState.Done(PsbtSaveResult.SAVED), transfers.saveState.value)
    }

    @Test
    fun onlyAFinishedSaveIsDismissed() {
        val transfers = transfers()
        transfers.prepareSave(export)
        transfers.save(FakeDocument())
        transfers.dismissSaveResult()
        assertEquals(SaveState.Saving, transfers.saveState.value)
        storage.finish()
        transfers.dismissSaveResult()
        assertEquals(SaveState.None, transfers.saveState.value)
    }

    // ==================== Forgetting how a save ended ====================

    @Test
    fun whatIsToBeSavedOutlivesThePauseThatOpeningThePickerCauses() {
        val transfers = transfers()
        val document = FakeDocument()
        transfers.prepareSave(export)
        // MainActivity.onPause, as the picker comes up
        transfers.dropImport()
        transfers.forgetSaveResult()
        transfers.save(document)
        storage.finish()
        assertArrayEquals(PsbtFixtures.spend, document.content)
        assertEquals(SaveState.Done(PsbtSaveResult.SAVED), transfers.saveState.value)
    }

    @Test
    fun howASaveEndedIsForgottenOnce() {
        val transfers = transfers()
        transfers.prepareSave(export)
        transfers.save(FakeDocument())
        storage.finish()
        transfers.forgetSaveResult()
        assertEquals(SaveState.None, transfers.saveState.value)
    }

    @Test
    fun aSaveStillWritingIsNeverToldAfterwards() {
        // Or a lock long after the unlock would bring "File saved." back
        val transfers = transfers()
        val document = FakeDocument()
        transfers.prepareSave(export)
        transfers.save(document)
        transfers.forgetSaveResult()
        assertEquals(SaveState.None, transfers.saveState.value)
        storage.finish()
        assertEquals(SaveState.None, transfers.saveState.value)
        assertArrayEquals("written all the same", PsbtFixtures.spend, document.content)
    }

    @Test
    fun aSaveAfterForgettingIsToldAgain() {
        val transfers = transfers()
        transfers.prepareSave(export)
        transfers.save(FakeDocument())
        transfers.forgetSaveResult()
        transfers.prepareSave(export)
        transfers.save(FakeDocument { failing("ENOSPC") })
        storage.finish()
        assertEquals(SaveState.Done(PsbtSaveResult.FAILED), transfers.saveState.value)
    }
}
