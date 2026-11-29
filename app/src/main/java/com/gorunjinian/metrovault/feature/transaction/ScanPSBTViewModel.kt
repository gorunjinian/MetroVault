package com.gorunjinian.metrovault.feature.transaction

import android.annotation.SuppressLint
import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.gorunjinian.metrovault.core.logging.AppLog
import com.gorunjinian.metrovault.core.qr.AnimatedQRResult
import com.gorunjinian.metrovault.core.qr.OutputFormat
import com.gorunjinian.metrovault.core.qr.QRCodeUtils
import com.gorunjinian.metrovault.core.qr.QRDensity
import com.gorunjinian.metrovault.data.model.InputSigningRefusal
import com.gorunjinian.metrovault.data.model.PsbtDetails
import com.gorunjinian.metrovault.domain.Wallet
import com.gorunjinian.metrovault.domain.service.psbt.PsbtService
import com.gorunjinian.metrovault.domain.service.scan.CompletedScan
import com.gorunjinian.metrovault.domain.service.scan.ScannedPayload
import com.gorunjinian.metrovault.feature.scan.mismatchMessage
import com.gorunjinian.metrovault.feature.transaction.components.OutputWithType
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
 * Appended to a refusal the user may waive with "Sign Anyway": what the override gives up, and the
 * one habit that turns the missing data into an exploitable attack.
 */
private const val SIGN_ANYWAY_NOTE =
    "Sign anyway only if you have not signed this transaction before. Signing the same inputs " +
        "twice enables a fee attack."

private const val QR_FAILED = "Couldn't draw that QR code. The previous one is still shown."

/** Whether "Sign Anyway" may waive this refusal: only previous transactions are missing. */
internal val Wallet.PsbtSigningResult.Failure.canSignAnyway: Boolean
    get() = refusals.any { it is InputSigningRefusal.MissingPreviousTransaction }

/** What the review shows for this refusal; one the user may waive says what waiving gives up. */
internal val Wallet.PsbtSigningResult.Failure.reviewMessage: String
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
         * @property signBlockedReason Why signing is blocked (an unverified multisig wallet); the
         *   authoritative check is in [Wallet.signPsbt]
         * @property signAnywayAvailable The last attempt was refused for a check the user may waive
         */
        data class Reviewing(
            val psbt: String,
            val details: PsbtDetails,
            val outputs: List<OutputWithType>,
            val signBlockedReason: String?,
            val isSigning: Boolean = false,
            val error: String = "",
            val signAnywayAvailable: Boolean = false
        ) : Stage

        /**
         * @property finalizedTx The raw transaction, once the user has asked for it
         * @property showsFinalized Whether [qr] shows [finalizedTx] rather than the signed PSBT
         */
        data class Signed(
            val signing: Wallet.PsbtSigningResult.Success,
            val canFinalize: Boolean,
            val qr: AnimatedQRResult,
            val finalizedTx: String? = null,
            val showsFinalized: Boolean = false,
            val isDrawingQr: Boolean = false,
            val error: String = ""
        ) : Stage
    }

    /** [outputFormat] starts as the scanned PSBT's format, so the reply goes back the same way. */
    data class UiState(
        val stage: Stage = Stage.Starting,
        val outputFormat: OutputFormat = OutputFormat.UR_LEGACY,
        val density: QRDensity = QRDensity.HIGH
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
        when (val payload = scan.payload) {
            is ScannedPayload.Psbt -> open(payload.base64, payload.replyFormat)
            is ScannedPayload.MessagePsbt -> open(payload.base64, payload.replyFormat)
            else -> {
                setStage(Stage.Scanning(payload.mismatchMessage("a transaction to sign")))
                return false
            }
        }
        return true
    }

    /** Back to the camera, for Cancel on the review and "Sign Another Transaction". */
    fun scanAgain() {
        work?.cancel()
        setStage(Stage.Scanning())
    }

    private fun open(psbt: String, replyFormat: OutputFormat) {
        _uiState.update { it.copy(stage = Stage.Parsing, outputFormat = replyFormat) }
        work?.cancel()
        work = viewModelScope.launch {
            // Classifying outputs can scan the wallet's addresses, so both run off the main thread
            val review = inBackground("Parsing the PSBT") {
                val details = wallet.getPsbtDetails(psbt) ?: return@inBackground null
                val ownership = wallet.classifyPsbtOutputs(psbt, details.outputs.map { it.address })
                Stage.Reviewing(
                    psbt = psbt,
                    details = details,
                    outputs = details.outputs.zip(ownership) { output, owner -> OutputWithType.of(output, owner) },
                    signBlockedReason = signBlockedReason()
                )
            }
            setStage(review ?: Stage.Scanning("Failed to parse PSBT. Invalid format or unsupported transaction type."))
        }
    }

    /** Set for an unverified multisig wallet, which can't sign until it's registered. */
    private fun signBlockedReason(): String? {
        val id = wallet.getActiveWalletId() ?: return null
        val metadata = wallet.wallets.value.find { it.id == id }?.takeIf { it.isMultisig } ?: return null
        if (wallet.isMultisigRegistered(metadata)) return null
        return "This multisig wallet isn't verified yet. Register it from Wallet Details before signing."
    }

    /**
     * Signs the PSBT under review. The first attempt is always strict; [trustWitnessUtxo] is the
     * user's explicit "Sign Anyway" for a multi-input segwit v0 PSBT that omits its previous
     * transactions (see `PsbtSigner`).
     */
    fun sign(trustWitnessUtxo: Boolean) {
        // What every outcome builds on: the previous attempt's error and "Sign Anyway" are gone
        val review = (_uiState.value.stage as? Stage.Reviewing ?: return)
            .copy(isSigning = false, error = "", signAnywayAvailable = false)
        setStage(review.copy(isSigning = true))
        work?.cancel()
        work = viewModelScope.launch {
            val state = _uiState.value
            val signing = inBackground("Signing") { wallet.signPsbt(review.psbt, trustWitnessUtxo) }
            val next = when (signing) {
                null -> review.copy(error = "Something went wrong while signing. Try again.")
                is Wallet.PsbtSigningResult.Failure -> review.copy(
                    error = signing.reviewMessage,
                    signAnywayAvailable = signing.canSignAnyway
                )
                is Wallet.PsbtSigningResult.Success -> {
                    val shown = inBackground("Drawing the signed PSBT") {
                        val canFinalize = wallet.canFinalize(signing.signedPsbt)
                        drawQr(signing.signedPsbt, isTransaction = false, state.outputFormat, state.density)
                            ?.let { qr -> Stage.Signed(signing, canFinalize, qr) }
                    }
                    shown ?: review.copy(error = "Failed to generate QR code")
                }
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
     * Draws the signed QR with what changed. The choice is kept only once its QR is drawn, so the
     * selectors and the QR on screen never disagree.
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
        // A drawing in progress still has to be replaced, even by what's already shown
        if (unchanged && !current.isDrawingQr) return
        // What every outcome builds on
        val signed = current.copy(isDrawingQr = false, error = "")
        setStage(signed.copy(isDrawingQr = true))
        work?.cancel()
        work = viewModelScope.launch {
            var tx = signed.finalizedTx
            if (showsFinalized && tx == null) {
                tx = inBackground("Finalizing") {
                    when (val result = wallet.finalizePsbt(signed.signing.signedPsbt)) {
                        is PsbtService.FinalizePsbtResult.Success -> result.txHex
                        is PsbtService.FinalizePsbtResult.Failure -> {
                            AppLog.e(TAG) { "Finalization failed: ${result.message}" }
                            null
                        }
                    }
                }
                if (tx == null) {
                    setStage(signed.copy(error = "Couldn't finalize this transaction. The signed PSBT is still shown."))
                    return@launch
                }
            }
            val content = if (showsFinalized && tx != null) tx else signed.signing.signedPsbt
            val qr = inBackground("Drawing the QR") { drawQr(content, showsFinalized, format, density) }
            if (qr == null) {
                setStage(signed.copy(finalizedTx = tx, error = QR_FAILED))
            } else {
                _uiState.update {
                    it.copy(
                        stage = signed.copy(qr = qr, finalizedTx = tx, showsFinalized = showsFinalized),
                        outputFormat = format,
                        density = density
                    )
                }
            }
        }
    }

    private fun drawQr(content: String, isTransaction: Boolean, format: OutputFormat, density: QRDensity) =
        if (isTransaction) {
            QRCodeUtils.generateRawTxQR(content, format = format, density = density)
        } else {
            QRCodeUtils.generateSmartPSBTQR(content, format = format, density = density)
        }

    // ==================== Helpers ====================

    private fun setStage(stage: Stage) = _uiState.update { it.copy(stage = stage) }

    /**
     * Runs [block] off the main thread. An exception is logged and becomes null, so its text never
     * reaches the screen (release builds rename classes, and it means nothing to the user anyway).
     */
    private suspend fun <T> inBackground(what: String, block: () -> T): T? = try {
        withContext(Dispatchers.Default) { block() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        AppLog.e(TAG, e) { "$what failed" }
        null
    }
}
