package com.gorunjinian.metrovault.feature.transaction

import android.annotation.SuppressLint
import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.gorunjinian.metrovault.core.logging.AppLog
import com.gorunjinian.metrovault.core.qr.OutputFormat
import com.gorunjinian.metrovault.core.qr.QRDensity
import com.gorunjinian.metrovault.core.qr.QrDrawing
import com.gorunjinian.metrovault.core.qr.givesWayTo
import com.gorunjinian.metrovault.core.qr.keptQrMessage
import com.gorunjinian.metrovault.data.model.CosignerInfo
import com.gorunjinian.metrovault.data.model.InputSigningRefusal
import com.gorunjinian.metrovault.data.model.PsbtDetails
import com.gorunjinian.metrovault.data.model.PsbtNetworkMismatch
import com.gorunjinian.metrovault.domain.Wallet
import com.gorunjinian.metrovault.domain.service.bitcoin.PassphraseFingerprint
import com.gorunjinian.metrovault.domain.service.multisig.CosignerSeed
import com.gorunjinian.metrovault.domain.service.psbt.PsbtUtils
import com.gorunjinian.metrovault.domain.service.psbt.SigningError
import com.gorunjinian.metrovault.domain.service.psbt.SigningResult
import com.gorunjinian.metrovault.domain.service.file.PsbtFileExport
import com.gorunjinian.metrovault.domain.service.scan.CompletedScan
import com.gorunjinian.metrovault.domain.service.scan.ScannedPayload
import com.gorunjinian.metrovault.feature.scan.mismatchMessage
import com.gorunjinian.metrovault.feature.transaction.components.OutputWithType
import com.gorunjinian.metrovault.feature.transaction.components.formatAmount
import com.gorunjinian.vaultovich.Psbt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "ScanPSBTViewModel"

/**
 * Appended to a refusal the user may waive with "Sign Anyway": when the override is safe. Signing
 * the same inputs twice is the one habit that turns the missing data into an exploitable attack.
 */
private const val SIGN_ANYWAY_NOTE =
    "Sign anyway only if you have not signed any of these inputs before, in this or any other " +
        "PSBT. Signing the same inputs twice enables a fee attack."

/** What this screen takes, to follow "This QR code holds …, not". */
private const val EXPECTED = "a transaction to sign"

/**
 * Where a BIP-322 message-signing PSBT is signed instead. The review shows it as a transaction
 * that moves nothing, with no place for the message, so the user would sign a message unseen.
 */
private const val SIGN_IN_SIGN_MESSAGE = "Sign it from Sign/Verify Message, which shows you the message first."

/**
 * What Save to File saves: the version on screen, the signed PSBT or the finalized transaction.
 * Null only if it doesn't parse, which what signing returned always does. Parses, so call it off
 * the main thread.
 */
internal fun ScanPSBTViewModel.Stage.Signed.fileToSave(): PsbtFileExport? =
    if (showsFinalized) {
        finalizedTx?.let(PsbtFileExport::finalizedTransaction)
    } else {
        PsbtFileExport.signedPsbt(signing.signedPsbt)
    }

/** Whether "Sign Anyway" may waive this refusal: only previous transactions are missing. */
internal val SigningResult.Failure.canSignAnyway: Boolean
    get() = refusals.any { it is InputSigningRefusal.MissingPreviousTransaction }

/** What the review shows for this refusal; one the user may waive says when waiving is safe. */
internal val SigningResult.Failure.reviewMessage: String
    get() = if (canSignAnyway) "$message\n\n$SIGN_ANYWAY_NOTE" else message

/**
 * The Sign PSBT flow: a scanned PSBT is reviewed, signed, and shown as a QR again, as the signed
 * PSBT or the finalized transaction. Each [Stage] holds only what it shows, so moving to another
 * stage can't leave stale state behind.
 */
class ScanPSBTViewModel(application: Application) : AndroidViewModel(application) {

    @SuppressLint("StaticFieldLeak")
    private val context = application.applicationContext

    private val wallet: Wallet by lazy { Wallet.getInstance(context) }

    sealed interface Stage {
        /** Until the screen says whether it was handed a scan, so the camera isn't started for nothing. */
        data object Starting : Stage

        /** The camera is up; [error] says why the last scan wasn't taken. */
        data class Scanning(val error: String = "") : Stage

        data object Parsing : Stage

        /**
         * The PSBT is for the network the wallet isn't on, so it gets no review: its addresses would
         * be written for the wrong one and its change not recognized.
         *
         * @property error Why switching the wallet failed
         */
        data class WrongNetwork(
            val psbt: Psbt,
            val mismatch: PsbtNetworkMismatch,
            val isSwitching: Boolean = false,
            val error: String = ""
        ) : Stage

        /**
         * @property signBlockedReason Why signing is blocked ([Wallet.signingBlockedReason]: an
         *   unverified multisig wallet, or an output posing as its change). Checked before any
         *   cosigner seed is asked for; [Wallet.signPsbt] checks again
         * @property signAnywayAvailable The last attempt was refused for a check the user may waive
         * @property cosignersToScan The multisig cosigners whose seed the user keeps off the phone
         *   ([Wallet.getCosignersToScan]); signing asks for one of them first
         * @property hasSavedKeys The multisig wallet has saved keys, which can sign without a seed
         */
        data class Reviewing(
            val psbt: Psbt,
            val details: PsbtDetails,
            val outputs: List<OutputWithType>,
            val signBlockedReason: String?,
            val isSigning: Boolean = false,
            val error: String = "",
            val signAnywayAvailable: Boolean = false,
            val cosignersToScan: List<CosignerInfo> = emptyList(),
            val hasSavedKeys: Boolean = false
        ) : Stage

        /**
         * Signing waits for the seed of a cosigner the user keeps off the phone, read for this
         * signing only. Scanned after the review, so the seed is in memory as briefly as possible.
         *
         * @property review The review signing started from, and returns to
         * @property trustWitnessUtxo What the user chose for this attempt ("Sign Anyway")
         * @property seedAwaitingPassphrase A scanned seed that is no cosigner on its own and may
         *   need its passphrase
         */
        data class ScanningCosignerSeed(
            val review: Reviewing,
            val trustWitnessUtxo: Boolean,
            val isSigning: Boolean = false,
            val error: String = "",
            val seedAwaitingPassphrase: ScannedPayload.Seed? = null
        ) : Stage {
            /** The camera is up only while nothing is being signed or asked. */
            val showsCamera: Boolean get() = !isSigning && seedAwaitingPassphrase == null
        }

        /**
         * Reached whenever signing succeeded, with a QR or without: a signature must not be lost
         * because it can't be drawn.
         *
         * @property drawing The signed PSBT or [finalizedTx] as a QR, or why there is none
         * @property finalizedTx The raw transaction, once the user has asked for it
         * @property showsFinalized Whether [drawing] is of [finalizedTx] rather than the signed PSBT
         */
        data class Signed(
            val signing: SigningResult.Success,
            val canFinalize: Boolean,
            val drawing: QrDrawing,
            val finalizedTx: String? = null,
            val showsFinalized: Boolean = false,
            val isDrawingQr: Boolean = false,
            val error: String = ""
        ) : Stage
    }

    /**
     * @property outputFormat Starts as the scanned PSBT's format, so the reply goes back the same way
     * @property openedFromFile The PSBT came from a file, so there is no camera to go back to until
     *   the user asks to scan
     * @property fileName That file's name, for the review
     */
    data class UiState(
        val stage: Stage = Stage.Starting,
        val outputFormat: OutputFormat = OutputFormat.UR_LEGACY,
        val density: QRDensity = QRDensity.HIGH,
        val openedFromFile: Boolean = false,
        val fileName: String? = null
    )

    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    /** Parsing, signing or drawing in progress; replaced by the next one, cancelled on scanning again. */
    private var work: Job? = null

    /** Starts the flow, with the [scan] another screen opened this one with, if any. Only the first call counts. */
    fun begin(scan: CompletedScan?) {
        if (_uiState.value.stage != Stage.Starting) return
        if (scan == null) setStage(Stage.Scanning()) else onScan(scan)
    }

    /** Whether [scan] is a PSBT to review; otherwise says why not, and the camera keeps scanning. */
    fun onScan(scan: CompletedScan): Boolean {
        _uiState.update { it.copy(openedFromFile = scan.fromFile, fileName = scan.fileName) }
        when (val payload = scan.payload) {
            is ScannedPayload.Psbt -> open(payload.base64, payload.replyFormat)
            is ScannedPayload.MessagePsbt -> {
                setStage(Stage.Scanning("${payload.mismatchMessage(EXPECTED)} $SIGN_IN_SIGN_MESSAGE"))
                return false
            }
            else -> {
                setStage(Stage.Scanning(payload.mismatchMessage(EXPECTED)))
                return false
            }
        }
        return true
    }

    /** Back to the camera, for Cancel on the review and "Sign Another Transaction". */
    fun scanAgain() {
        // A switch under way closes the wallet and opens it again, so it has to finish
        if ((_uiState.value.stage as? Stage.WrongNetwork)?.isSwitching == true) return
        work?.cancel()
        _uiState.update { it.copy(stage = Stage.Scanning(), openedFromFile = false, fileName = null) }
    }

    private fun open(base64: String, replyFormat: OutputFormat) {
        _uiState.update { it.copy(outputFormat = replyFormat) }
        work?.cancel()
        work = viewModelScope.launch { load { PsbtUtils.parsePsbt(base64) } }
    }

    /** Shows the review of the PSBT [read] gives, or why this wallet has none for it. */
    private suspend fun load(read: () -> Psbt?) {
        setStage(Stage.Parsing)
        // Both the network check and classifying outputs can scan the wallet's addresses
        val next = inBackground("Parsing the PSBT") {
            read()?.let { psbt -> wallet.psbtNetworkMismatch(psbt)?.let { Stage.WrongNetwork(psbt, it) } ?: review(psbt) }
        }
        setStage(next ?: Stage.Scanning("Failed to parse PSBT. Invalid format or unsupported transaction type."))
    }

    private fun review(psbt: Psbt): Stage.Reviewing? {
        val details = wallet.getPsbtDetails(psbt) ?: return null
        val ownership = wallet.classifyPsbtOutputs(psbt, details.outputs.map { it.address })
        return Stage.Reviewing(
            psbt = psbt,
            details = details,
            outputs = details.outputs.zip(ownership) { output, owner -> OutputWithType.of(output, owner) },
            signBlockedReason = wallet.signingBlockedReason(psbt),
            cosignersToScan = wallet.getCosignersToScan(),
            hasSavedKeys = wallet.activeMultisigHasSavedKeys()
        )
    }

    /**
     * Switches the wallet to the PSBT's network, once the user has confirmed it, and reads the PSBT
     * again from the start. The wallet stays on that network.
     */
    fun switchNetwork() {
        val waiting = _uiState.value.stage as? Stage.WrongNetwork ?: return
        if (waiting.isSwitching || !waiting.mismatch.canSwitch) return
        setStage(waiting.copy(isSwitching = true, error = ""))
        work?.cancel()
        work = viewModelScope.launch {
            val switched = inBackground("Switching the network") { wallet.switchActiveWalletNetwork(waiting.mismatch.isTestnet) }
            if (switched == true) load { waiting.psbt } else setStage(waiting.copy(isSwitching = false, error = SWITCH_FAILED))
        }
    }

    /**
     * Signs the PSBT under review. The first attempt is always strict; [trustWitnessUtxo] is the
     * user's explicit "Sign Anyway" for a multi-input segwit v0 PSBT that omits its previous
     * transactions (see `PsbtSigner`). A multisig wallet with cosigners held off the phone asks
     * for one's seed first, every attempt: nothing of a seed outlives its signing.
     */
    fun sign(trustWitnessUtxo: Boolean) {
        // What every outcome builds on: the previous attempt's error and "Sign Anyway" are gone
        val review = (_uiState.value.stage as? Stage.Reviewing ?: return)
            .copy(isSigning = false, error = "", signAnywayAvailable = false)
        // Blocked by the signing gates: no seed is asked for (the button is disabled too)
        if (review.signBlockedReason != null) return
        work?.cancel()
        if (review.cosignersToScan.isNotEmpty()) {
            setStage(Stage.ScanningCosignerSeed(review, trustWitnessUtxo))
            return
        }
        signWith(review, trustWitnessUtxo)
    }

    private fun signWith(review: Stage.Reviewing, trustWitnessUtxo: Boolean) {
        setStage(review.copy(isSigning = true))
        work?.cancel()
        work = viewModelScope.launch {
            val signing = inBackground("Signing") { wallet.signPsbt(review.psbt, trustWitnessUtxo) }
            setStage(outcome(review, signing))
        }
    }

    /** Where signing [review] goes next: the signed QR, or the review saying why not. */
    private suspend fun outcome(review: Stage.Reviewing, signing: SigningResult?): Stage {
        val state = _uiState.value
        return when (signing) {
            null -> review.copy(error = "Something went wrong while signing. Try again.")
            is SigningResult.Failure -> review.copy(
                // Before waiving, the fee is what to check, and its card may be scrolled out of view
                error = signing.reviewMessage + (review.details.fee?.takeIf { signing.canSignAnyway }
                    ?.let { "\n\nFee the PSBT declares (unverified): ${formatAmount(it, showInSats = true)}" } ?: ""),
                signAnywayAvailable = signing.canSignAnyway
            )
            is SigningResult.Success -> {
                val canFinalize = inBackground("Checking for a complete transaction") {
                    wallet.canFinalize(signing.signedPsbt)
                } ?: false
                val drawing = drawQr(signing.signedPsbt, isTransaction = false, state.outputFormat, state.density)
                Stage.Signed(signing, canFinalize, drawing)
            }
        }
    }

    // ==================== A cosigner seed held off the phone ====================

    /** A scanned seed signs right away; anything else keeps the camera up and says what it was. */
    fun onCosignerSeedScan(scan: CompletedScan): Boolean {
        val waiting = _uiState.value.stage as? Stage.ScanningCosignerSeed ?: return false
        val seed = scan.payload as? ScannedPayload.Seed
        if (seed == null) {
            setStage(waiting.copy(error = scan.payload.mismatchMessage("a seed")))
            return false
        }
        signWithSeed(waiting, seed, passphrase = "")
        return true
    }

    /** The passphrase for [Stage.ScanningCosignerSeed.seedAwaitingPassphrase]. */
    fun enterCosignerPassphrase(passphrase: String) {
        val waiting = _uiState.value.stage as? Stage.ScanningCosignerSeed ?: return
        val seed = waiting.seedAwaitingPassphrase ?: return
        signWithSeed(waiting, seed, passphrase)
    }

    /** Back to the camera without trying a passphrase. */
    fun cancelCosignerPassphrase() {
        val waiting = _uiState.value.stage as? Stage.ScanningCosignerSeed ?: return
        setStage(waiting.copy(seedAwaitingPassphrase = null, error = ""))
    }

    /**
     * The master fingerprint the awaiting seed has with [passphrase], for the dialog's preview:
     * the pre-4.0 reading's when only that gives a cosigner the wallet asks for (#111).
     */
    suspend fun cosignerSeedFingerprint(passphrase: String): PassphraseFingerprint? {
        val waiting = _uiState.value.stage as? Stage.ScanningCosignerSeed ?: return null
        val seed = waiting.seedAwaitingPassphrase ?: return null
        val expected = waiting.review.cosignersToScan.map { it.fingerprint }
        return inBackground("Computing a fingerprint") { wallet.passphraseFingerprint(seed.words, passphrase, expected) }
    }

    /** Signs with the saved keys alone, for a wallet that has some. */
    fun signWithoutCosignerSeed() {
        val waiting = _uiState.value.stage as? Stage.ScanningCosignerSeed ?: return
        if (!waiting.review.hasSavedKeys) return
        signWith(waiting.review, waiting.trustWitnessUtxo)
    }

    /** Back to the review, with no seed scanned. */
    fun cancelCosignerSeed() {
        val waiting = _uiState.value.stage as? Stage.ScanningCosignerSeed ?: return
        work?.cancel()
        setStage(waiting.review)
    }

    /**
     * Signs with the saved keys and [seed]. A seed that is no cosigner on its own is asked for
     * its passphrase; one that still isn't, or that gives another key than the setup lists, goes
     * back to the camera with the reason. Nothing is signed in either case.
     */
    private fun signWithSeed(waiting: Stage.ScanningCosignerSeed, seed: ScannedPayload.Seed, passphrase: String) {
        val base = waiting.copy(isSigning = false, error = "", seedAwaitingPassphrase = null)
        setStage(base.copy(isSigning = true))
        work?.cancel()
        work = viewModelScope.launch {
            val signing = inBackground("Signing") {
                wallet.signPsbt(waiting.review.psbt, waiting.trustWitnessUtxo, CosignerSeed(seed.words, passphrase))
            }
            val seedError = (signing as? SigningResult.Failure)?.takeIf {
                it.error == SigningError.SEED_NOT_A_COSIGNER || it.error == SigningError.SEED_KEY_MISMATCH
            }
            val next = when {
                seedError == null -> outcome(waiting.review, signing)
                seedError.error == SigningError.SEED_NOT_A_COSIGNER && passphrase.isEmpty() ->
                    base.copy(seedAwaitingPassphrase = seed)
                else -> base.copy(error = seedError.message)
            }
            setStage(next)
        }
    }

    // ==================== The signed QR ====================

    fun setOutputFormat(format: OutputFormat) = redraw(format = format)

    fun setDensity(density: QRDensity) = redraw(density = density)

    /** Shows the finalized transaction, finalizing it the first time, or the signed PSBT again. */
    fun showFinalized(finalized: Boolean) = redraw(finalized = finalized)

    /**
     * Draws the signed QR with what changed. Another format or density is kept only once its QR is
     * drawn, so the selectors and the QR on screen never disagree ([givesWayTo]).
     */
    private fun redraw(
        format: OutputFormat = _uiState.value.outputFormat,
        density: QRDensity = _uiState.value.density,
        finalized: Boolean? = null
    ) {
        val state = _uiState.value
        val current = state.stage as? Stage.Signed ?: return
        val showsFinalized = finalized ?: current.showsFinalized
        val unchanged = format == state.outputFormat && density == state.density && showsFinalized == current.showsFinalized
        // A drawing in progress still has to be replaced, even by what's already shown, and one
        // that failed may be tried again
        if (unchanged && !current.isDrawingQr && current.drawing != QrDrawing.Failed) return
        // What every outcome builds on
        val signed = current.copy(isDrawingQr = false, error = "")
        setStage(signed.copy(isDrawingQr = true))
        work?.cancel()
        work = viewModelScope.launch {
            var tx = signed.finalizedTx
            if (showsFinalized && tx == null) {
                tx = inBackground("Finalizing") { wallet.finalizePsbt(signed.signing.signedPsbt) }
                if (tx == null) {
                    setStage(signed.copy(error = "Couldn't finalize this transaction. The signed PSBT is still shown."))
                    return@launch
                }
            }
            val content = if (showsFinalized && tx != null) tx else signed.signing.signedPsbt
            val drawing = drawQr(content, showsFinalized, format, density)
            if (!signed.drawing.givesWayTo(drawing, sameContent = showsFinalized == signed.showsFinalized)) {
                setStage(signed.copy(finalizedTx = tx, error = keptQrMessage(drawing).orEmpty()))
            } else {
                _uiState.update {
                    it.copy(
                        stage = signed.copy(drawing = drawing, finalizedTx = tx, showsFinalized = showsFinalized),
                        outputFormat = format,
                        density = density
                    )
                }
            }
        }
    }

    private suspend fun drawQr(content: String, isTransaction: Boolean, format: OutputFormat, density: QRDensity) =
        if (isTransaction) QrDrawing.transaction(content, format, density) else QrDrawing.psbt(content, format, density)

    // ==================== Helpers ====================

    private fun setStage(stage: Stage) = _uiState.update { it.copy(stage = stage) }

    /**
     * Runs [block] off the main thread. An exception is logged and becomes null, so its text never
     * reaches the screen (release builds rename classes, and it means nothing to the user anyway).
     */
    private suspend fun <T> inBackground(what: String, block: suspend () -> T): T? = try {
        withContext(Dispatchers.Default) { block() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        AppLog.e(TAG, e) { "$what failed" }
        null
    }
}
