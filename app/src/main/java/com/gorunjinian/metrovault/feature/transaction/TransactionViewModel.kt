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
import com.gorunjinian.metrovault.data.model.WalletKind
import com.gorunjinian.metrovault.domain.Wallet
import com.gorunjinian.metrovault.domain.service.bitcoin.TransactionDecoder
import com.gorunjinian.metrovault.domain.service.bitcoin.TransactionDetails
import com.gorunjinian.metrovault.domain.service.scan.CompletedScan
import com.gorunjinian.metrovault.domain.service.scan.ScannedPayload
import com.gorunjinian.metrovault.domain.service.util.BitcoinUtils
import com.gorunjinian.metrovault.feature.scan.mismatchMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "TransactionViewModel"

/**
 * A scanned raw transaction, decoded for reading and shown again as a QR on request. Read-only:
 * nothing here signs, stores or broadcasts it. Shared by [TransactionViewScreen] and the
 * [TransactionQrScreen] opened on top of it, and scoped to the first, so the QR outlives a trip
 * back to the details.
 */
class TransactionViewModel(application: Application) : AndroidViewModel(application) {

    @SuppressLint("StaticFieldLeak")
    private val context = application.applicationContext

    private val wallet: Wallet by lazy { Wallet.getInstance(context) }

    sealed interface Stage {
        /** Until the screen hands over its scan. */
        data object Starting : Stage

        data class Failed(val message: String) : Stage

        /**
         * @property isTestnet The network its addresses are written for
         * @property walletNote Why the open wallet's outputs can't be marked: it's a silent payment wallet
         * @property qr The transaction as a QR code, drawn when the QR screen first opens
         * @property qrError Why the last drawing failed
         */
        data class Showing(
            val hex: String,
            val details: TransactionDetails,
            val isTestnet: Boolean,
            val walletNote: String?,
            val qr: AnimatedQRResult? = null,
            val isDrawingQr: Boolean = false,
            val qrError: String = ""
        ) : Stage
    }

    data class UiState(
        val stage: Stage = Stage.Starting,
        val outputFormat: OutputFormat = OutputFormat.UR_LEGACY,
        val density: QRDensity = QRDensity.HIGH
    )

    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    /** Decoding or drawing in progress; replaced by the next one. */
    private var work: Job? = null

    /**
     * Decodes the transaction [scan] holds. Only the first call counts.
     *
     * @param testnet The network the user picked on Home; null to use the open wallet's, whose
     *   outputs are then marked
     */
    fun begin(scan: CompletedScan?, testnet: Boolean?) {
        if (_uiState.value.stage != Stage.Starting) return
        val payload = scan?.payload
        val transaction = payload as? ScannedPayload.RawTransaction
        if (transaction == null) {
            setStage(
                Stage.Failed(
                    payload?.mismatchMessage("a finished transaction")
                        ?: "There's no transaction to show. Scan one from the Scan button."
                )
            )
            return
        }
        work = viewModelScope.launch {
            // Marking the wallet's outputs derives its addresses up to the gap limit
            val shown = inBackground("Decoding the transaction") { decode(transaction.hex, testnet) }
            setStage(shown ?: Stage.Failed("Couldn't read this transaction."))
        }
    }

    private fun decode(hex: String, testnet: Boolean?): Stage.Showing? {
        if (testnet != null) {
            val details = TransactionDecoder.decode(hex, BitcoinUtils.getChainHash(testnet)) ?: return null
            return Stage.Showing(hex, details, testnet, walletNote = null)
        }
        val isSilentPayment = wallet.getActiveWalletProfile()?.kind == WalletKind.SILENT_PAYMENT
        val details = wallet.getTransactionDetails(hex) ?: return null
        val note = if (isSilentPayment) SILENT_PAYMENT_NOTE else null
        return Stage.Showing(hex, details, wallet.isActiveWalletTestnet(), walletNote = note)
    }

    /**
     * For the QR screen as it opens: draws the QR the first time, and drops the error a failed
     * format change left behind on a later visit.
     */
    fun ensureQr() {
        val showing = _uiState.value.stage as? Stage.Showing ?: return
        when {
            // A drawing from a previous visit is still on its way
            showing.isDrawingQr -> return
            showing.qr == null -> redraw(_uiState.value.outputFormat, _uiState.value.density, force = true)
            showing.qrError.isNotEmpty() -> setStage(showing.copy(qrError = ""))
        }
    }

    fun setOutputFormat(format: OutputFormat) = redraw(format, _uiState.value.density)

    fun setDensity(density: QRDensity) = redraw(_uiState.value.outputFormat, density)

    /**
     * Draws the QR with [format] and [density]. The choice is kept only once its QR is drawn, so
     * the selectors and the QR on screen never disagree.
     *
     * @param force Draw even though nothing changed: the first drawing
     */
    private fun redraw(format: OutputFormat, density: QRDensity, force: Boolean = false) {
        val state = _uiState.value
        val current = state.stage as? Stage.Showing ?: return
        val unchanged = format == state.outputFormat && density == state.density
        // A drawing in progress still has to be replaced, even by what's already shown
        if (!force && current.qr != null && unchanged && !current.isDrawingQr) return
        val showing = current.copy(isDrawingQr = false, qrError = "")
        setStage(showing.copy(isDrawingQr = true))
        work?.cancel()
        work = viewModelScope.launch {
            val qr = inBackground("Drawing the transaction QR") {
                QRCodeUtils.generateRawTxQR(showing.hex, format = format, density = density)
            }
            if (qr == null) {
                val error = if (showing.qr == null) {
                    "Couldn't draw this transaction as a QR code."
                } else {
                    "Couldn't draw that QR code. The previous one is still shown."
                }
                setStage(showing.copy(qrError = error))
                return@launch
            }
            _uiState.update { it.copy(stage = showing.copy(qr = qr), outputFormat = format, density = density) }
        }
    }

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

    private companion object {
        const val SILENT_PAYMENT_NOTE =
            "A silent payment wallet can't tell from the transaction alone which outputs pay it."
    }
}
