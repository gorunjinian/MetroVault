package com.gorunjinian.metrovault.navigation

import com.gorunjinian.metrovault.domain.service.file.PsbtFileTransfers
import com.gorunjinian.metrovault.domain.service.file.PsbtFileTransfers.ImportState
import com.gorunjinian.metrovault.domain.service.file.PsbtReadProblem
import com.gorunjinian.metrovault.feature.file.message
import com.gorunjinian.metrovault.feature.file.unlockMessage
import com.gorunjinian.metrovault.file.FakeDocument
import com.gorunjinian.metrovault.file.PsbtFixtures
import com.gorunjinian.metrovault.navigation.AppSessionViewModel.NavigationEvent
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** What a file picked before the unlock does to where the unlock leads. */
class AfterUnlockTest {

    private class HeldStorage : CoroutineDispatcher() {
        private val held = ArrayDeque<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) { held += block }
        fun finish() { while (held.isNotEmpty()) held.removeFirst().run() }
    }

    private val scope = CoroutineScope(Job() + Dispatchers.Unconfined)
    private val storage = HeldStorage()
    private var sessionActive = true
    private val psbt = FakeDocument(PsbtFixtures.spend)
    private val notAPsbt = FakeDocument("no psbt".encodeToByteArray())

    @After
    fun close() = scope.cancel()

    private fun files(wait: Duration = 5.seconds) = PsbtFileTransfers(scope, storage, waitLimit = wait)

    /** The event, with the storage answering only once the unlock is waiting for it. */
    private fun eventFor(files: PsbtFileTransfers, meanwhile: () -> Unit = {}): NavigationEvent? = runBlocking {
        val event = scope.async { eventForPickedFile(files) { sessionActive } }
        meanwhile()
        storage.finish()
        event.await()
    }

    @Test
    fun withNoFileTheUnlockGoesOnAsBefore() = assertNull(eventFor(files()))

    @Test
    fun aWaitingPsbtIsWhatTheUnlockLeadsTo() {
        val files = files()
        files.open(psbt)
        storage.finish()
        assertEquals(NavigationEvent.ToHomeThenPsbt, eventFor(files))
        assertNotNull("left for the navigation to take", files.take())
    }

    @Test
    fun aPsbtReadOnlyAfterTheUnlockStillOpens() {
        val files = files()
        files.open(psbt)
        assertEquals(ImportState.Reading, files.importState.value)
        assertEquals(NavigationEvent.ToHomeThenPsbt, eventFor(files))
        assertNotNull(files.take())
    }

    @Test
    fun aFileThatGaveNoPsbtIsExplainedOnceAndForgotten() {
        for (readBefore in listOf(true, false)) {
            val files = files()
            files.open(notAPsbt)
            if (readBefore) storage.finish()
            val reason = ImportState.Refused(PsbtReadProblem.NOT_A_PSBT)
            assertEquals(NavigationEvent.FileNotOpened(reason), eventFor(files))
            // Or the next lock would bring the old message back
            assertEquals(ImportState.None, files.importState.value)
            assertNull(eventFor(files))
        }
    }

    @Test
    fun aPsbtThatTimedOutJustBeforeIsExplainedToo() = runBlocking {
        val files = files(wait = 1.milliseconds)
        files.open(psbt)
        storage.finish()
        while (files.importState.value != ImportState.TimedOut) delay(1)
        assertEquals(NavigationEvent.FileNotOpened(ImportState.TimedOut), eventForPickedFile(files) { true })
    }

    @Test
    fun leavingTheAppDuringTheUnlockOpensNothing() {
        val files = files()
        files.open(psbt)
        val event = eventFor(files) {
            sessionActive = false
            files.dropImport()
        }
        assertEquals(NavigationEvent.ToHome, event)
        assertNull(files.take())
    }

    @Test
    fun aRotationDuringTheUnlockKeepsThePsbtForTheNextOne() {
        val files = files()
        files.open(psbt)
        // It ends the session like any pause, but nobody has left the app
        assertEquals(NavigationEvent.ToHome, eventFor(files) { sessionActive = false })
        assertEquals(ImportState.Waiting, files.importState.value)
        sessionActive = true
        assertEquals(NavigationEvent.ToHomeThenPsbt, eventFor(files))
    }

    @Test
    fun everyProblemIsToldOnHomeInItsOwnWords() = runBlocking {
        for (problem in PsbtReadProblem.entries) {
            val files = files()
            files.refuse(problem)
            val event = eventForPickedFile(files) { true } as NavigationEvent.FileNotOpened
            assertEquals(problem.message, event.reason.unlockMessage)
        }
    }
}
