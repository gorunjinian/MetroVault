package com.gorunjinian.metrovault.domain.service.file

import com.gorunjinian.metrovault.core.file.PickedDocument
import com.gorunjinian.metrovault.domain.service.scan.CompletedScan
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Carries PSBTs across the lock that the file picker causes. Opening the picker pauses the app, and
 * every pause ends the session, which stays that way: no key is in memory while another app is on
 * screen. What crosses the lock is the PSBT alone, which is private but holds no secret.
 *
 * - **Opening**: the app is locked when the picker returns. The file is read right then, and the
 *   PSBT waits for the next unlock. It is handed out once ([take]), and dropped when the user leaves
 *   the app again ([dropImport]) or after [waitLimit].
 * - **Saving**: what to save is set aside before the picker opens ([prepareSave]) and written when
 *   it returns. That needs no key, so no unlock either.
 *
 * Nothing here knows which password the next unlock uses, and it must stay so: the PSBT is offered
 * the same way in a main, decoy or duress session, so that one going missing can't tell an onlooker
 * which it was. Nor is the wallet that was open remembered; the PSBT names its own keys.
 *
 * Call everything from the main thread.
 *
 * @param scope Outlives a recreated activity, so a rotation loses nothing
 */
class PsbtFileTransfers(
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val waitLimit: Duration = WAIT_LIMIT,
    private val readLimit: Duration = READ_LIMIT
) {

    sealed interface ImportState {
        data object None : ImportState
        data object Reading : ImportState

        /** A PSBT is ready for [take]. Reading may finish after the unlock, so watch for this. */
        data object Waiting : ImportState

        /** Nobody took the PSBT in time, and it is gone. */
        data object TimedOut : ImportState
        data class Refused(val problem: PsbtReadProblem) : ImportState
    }

    sealed interface SaveState {
        data object None : SaveState
        data object Saving : SaveState
        data class Done(val result: PsbtSaveResult) : SaveState
    }

    private val _importState = MutableStateFlow<ImportState>(ImportState.None)
    val importState: StateFlow<ImportState> = _importState.asStateFlow()

    private val _saveState = MutableStateFlow<SaveState>(SaveState.None)
    val saveState: StateFlow<SaveState> = _saveState.asStateFlow()

    private var importJob: Job? = null
    private var waiting: CompletedScan? = null
    private var toSave: PsbtFileExport? = null
    private var savesStarted = 0

    // ==================== Opening ====================

    /** Reads the [document] the user picked, or does nothing when they picked none (null). */
    fun open(document: PickedDocument?) {
        if (document == null) return
        dropImport()
        _importState.value = ImportState.Reading
        importJob = scope.launch {
            // If the app is left meanwhile, this job is cancelled and what was read goes nowhere
            when (val result = withContext(io) { PsbtFiles.read(document) }) {
                is PsbtFiles.ReadResult.Refused -> _importState.value = ImportState.Refused(result.problem)
                is PsbtFiles.ReadResult.Loaded -> {
                    waiting = result.scan
                    _importState.value = ImportState.Waiting
                    delay(waitLimit)
                    waiting = null
                    _importState.value = ImportState.TimedOut
                }
            }
        }
    }

    /** Opening failed before there was a document: [problem] says why. */
    fun refuse(problem: PsbtReadProblem) {
        dropImport()
        _importState.value = ImportState.Refused(problem)
    }

    /**
     * How opening a file ended, for right after the unlock: that can be quicker than a slow card.
     * One still being read after [READ_LIMIT] is given up on, so that it can't hold up the unlock or
     * turn up later, when nobody expects it.
     */
    suspend fun awaitImport(): ImportState {
        withTimeoutOrNull(readLimit) { importState.first { it != ImportState.Reading } }
        if (importState.value == ImportState.Reading) refuse(PsbtReadProblem.UNREADABLE)
        return importState.value
    }

    /** The waiting PSBT, once: the caller has it now and nothing is kept here. Null if none waits. */
    fun take(): CompletedScan? {
        val scan = waiting ?: return null
        dropImport()
        return scan
    }

    /** Forgets the PSBT waiting or being read, and any message about one. */
    fun dropImport() {
        importJob?.cancel()
        importJob = null
        waiting = null
        _importState.value = ImportState.None
    }

    // ==================== Saving ====================

    /** Sets [export] aside until the picker returns. It is in memory only, and survives the lock. */
    fun prepareSave(export: PsbtFileExport) {
        toSave = export
        dismissSaveResult()
    }

    /**
     * Writes what [prepareSave] set aside to the [document] the user picked; null when they backed
     * out. [saveState] tells only how the latest save ended, so offer no other one while it is
     * [SaveState.Saving].
     */
    fun save(document: PickedDocument?) {
        val export = toSave
        toSave = null
        if (document == null) return
        _saveState.value = SaveState.Saving
        val number = ++savesStarted
        scope.launch {
            // Not cut short by the app being closed: the file exists by now, and would stay empty
            val result = withContext(io + NonCancellable) {
                if (export == null) {
                    PsbtFiles.discard(document)
                    PsbtSaveResult.NOTHING_TO_SAVE
                } else {
                    PsbtFiles.save(document, export)
                }
            }
            // An earlier one still writing must not say "saved" for this one
            if (number == savesStarted) _saveState.value = SaveState.Done(result)
        }
    }

    /**
     * Forgets how the last save ended, and won't tell how one still writing ends: for when nobody
     * is looking any more (the app was left, or unlocked). What [prepareSave] set aside stays, since
     * the pause that opening the picker causes comes before the save.
     */
    fun forgetSaveResult() {
        savesStarted++
        _saveState.value = SaveState.None
    }

    /** The user has seen how the last save ended. */
    fun dismissSaveResult() {
        if (_saveState.value is SaveState.Done) _saveState.value = SaveState.None
    }

    companion object {
        /** Enough to type a long password, and to mistype it. */
        val WAIT_LIMIT: Duration = 5.minutes

        /** Far more than the largest file takes from a slow card. */
        val READ_LIMIT: Duration = 10.seconds
    }
}
