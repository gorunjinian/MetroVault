package com.gorunjinian.metrovault.feature.wallet.details

import android.annotation.SuppressLint
import android.app.Application
import android.graphics.Bitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.gorunjinian.metrovault.core.logging.AppLog
import com.gorunjinian.metrovault.core.qr.OutputFormat
import com.gorunjinian.metrovault.core.qr.QRCodeUtils
import com.gorunjinian.metrovault.core.qr.QRDensity
import com.gorunjinian.metrovault.core.qr.QrDrawing
import com.gorunjinian.metrovault.core.qr.givesWayTo
import com.gorunjinian.metrovault.core.qr.keptQrMessage
import com.gorunjinian.metrovault.data.model.PsbtNetworkMismatch
import com.gorunjinian.metrovault.domain.service.file.PsbtFileExport
import com.gorunjinian.metrovault.domain.Wallet
import com.gorunjinian.metrovault.domain.service.bitcoin.SignMessageRequest
import com.gorunjinian.metrovault.domain.service.bitcoin.WalletMessageSigner
import com.gorunjinian.metrovault.domain.service.psbt.PsbtUtils
import com.gorunjinian.metrovault.domain.service.scan.CompletedScan
import com.gorunjinian.metrovault.domain.service.scan.SignatureEncoding
import com.gorunjinian.metrovault.feature.transaction.SWITCH_FAILED
import com.gorunjinian.vaultovich.MessageSigning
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

private const val TAG = "SignMessageViewModel"

/**
 * ViewModel for the Sign/Verify Message screen.
 * Owns the sign/verify/staged-PSBT flow and the signed-PSBT QR presentation state;
 * all wallet and protocol logic lives in [WalletMessageSigner], and what a scan means for the
 * form in [MessageScanInput].
 */
class SignMessageViewModel(application: Application) : AndroidViewModel(application) {

    @SuppressLint("StaticFieldLeak")
    private val context = application.applicationContext

    // Dependencies
    private val wallet: Wallet by lazy { Wallet.getInstance(context) }

    // ========== UI State ==========

    data class UiState(
        val addressInput: String = "",
        val messageInput: String = "",
        val signatureInput: String = "",

        val isProcessing: Boolean = false,
        val errorMessage: String = "",
        val successMessage: String = "",

        // Scanner
        val isScanning: Boolean = false,
        val scanTarget: MessageScanTarget = MessageScanTarget.ADDRESS,

        // SP receive addresses are one-off taproot keys: only BIP-322 binds a signature to them,
        // so the ECDSA formats are disabled for silent-payment wallets.
        val isSilentPayment: Boolean = false,
        val signatureFormat: MessageSigning.SignatureFormat = MessageSigning.SignatureFormat.ELECTRUM,

        // Bare signature QR dialog
        val signatureQRBitmap: Bitmap? = null,
        val showSignatureQR: Boolean = false,

        // A scanned-but-not-yet-signed BIP-322 message PSBT: signing waits for the Sign button.
        // Cleared when the user edits the request fields (the PSBT commits to the scanned values).
        val pendingMessagePsbt: Psbt? = null,
        // The file pendingMessagePsbt was read from, for the review; shown only while it is pending
        val pendingFileName: String? = null,

        // A message PSBT for the network the wallet isn't on, shown in place of the form
        val wrongNetwork: WrongNetworkRequest? = null,

        // A scanned text request (signmessage / Coinkite JSON): signing uses the key at its path
        // rather than searching the active account for the address. Cleared when the address
        // changes, since the address shown is the one derived from that path.
        val pendingSignRequest: SignMessageRequest? = null,

        // Set with either pending request: why its key, which isn't the wallet's own, needs an extra
        // confirmation; null for one of the wallet's. Read it through [keyWarning].
        val stagedKeyWarning: String? = null,
        // Asking for that confirmation
        val confirmingKey: Boolean = false,

        // The signed message PSBT, displayed via SignedPSBTDisplay (which plays its frames) for
        // the watching wallet to scan.
        val signedMessagePsbt: String? = null,
        val signedDrawing: QrDrawing? = null,
        val showSignedPsbtDisplay: Boolean = false,
        val selectedOutputFormat: OutputFormat = OutputFormat.UR_LEGACY,
        val selectedDensity: QRDensity = QRDensity.HIGH,
        val isRegeneratingQR: Boolean = false,
        /** Why another format or density wasn't taken. */
        val signedQrError: String = ""
    ) {
        // Sign if address+message only, Verify if all three
        val canSign: Boolean
            get() = addressInput.isNotBlank() && messageInput.isNotBlank() && signatureInput.isBlank()
        val canVerify: Boolean
            get() = addressInput.isNotBlank() && messageInput.isNotBlank() && signatureInput.isNotBlank()

        /** A scanned request fills the form: its address and message are for reading, not editing. */
        val holdsRequest: Boolean
            get() = pendingMessagePsbt != null || pendingSignRequest != null

        /** Why the request waiting to be signed needs an extra confirmation, if it does. */
        val keyWarning: String?
            get() = stagedKeyWarning.takeIf { holdsRequest }

        /** What Save to File saves: the signed message PSBT. Parses, so call it off the main thread. */
        fun fileToSave(): PsbtFileExport? = signedMessagePsbt?.let(PsbtFileExport::signedPsbt)
    }

    /**
     * A message PSBT that needs the wallet on another network. It stays unread until then: its
     * address would be written for the wrong one.
     *
     * @property fileName The file it was read from, if it was
     * @property error Why switching the wallet failed
     */
    data class WrongNetworkRequest(
        val psbt: Psbt,
        val fileName: String?,
        val mismatch: PsbtNetworkMismatch,
        val isSwitching: Boolean = false,
        val error: String = ""
    )

    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    private var prefillApplied = false

    // Opened with no wallet (a signature scanned on Home): only verifying is possible
    private var verifyOnly = false

    /** The active wallet's kind comes from storage — resolve it off the main thread. */
    private val walletKindLookup = viewModelScope.launch {
        val isSilentPayment = withContext(Dispatchers.IO) { wallet.isActiveSilentPayment() }
        if (isSilentPayment) {
            _uiState.update {
                it.copy(
                    isSilentPayment = true,
                    signatureFormat = MessageSigning.SignatureFormat.BIP322
                )
            }
        }
    }

    /** Applies the navigation-supplied address once; recompositions and rotations are no-ops. */
    fun applyPrefilledAddress(address: String?) {
        if (prefillApplied) return
        prefillApplied = true
        if (!address.isNullOrBlank()) {
            _uiState.update { it.copy(addressInput = address) }
        }
    }

    /** Set before anything is scanned or signed, when the screen opens with no wallet. */
    fun setVerifyOnly(value: Boolean) {
        verifyOnly = value
    }

    // ========== Input fields ==========

    fun setAddressInput(value: String) {
        _uiState.update {
            it.copy(
                // The field wraps a long address, and so takes line breaks, which no address has
                addressInput = value.filterNot { c -> c == '\n' || c == '\r' },
                pendingMessagePsbt = null,
                pendingSignRequest = null,
                errorMessage = "",
                successMessage = ""
            )
        }
    }

    fun setMessageInput(value: String) {
        _uiState.update {
            it.copy(messageInput = value, pendingMessagePsbt = null, errorMessage = "", successMessage = "")
        }
    }

    fun setSignatureInput(value: String) {
        _uiState.update { it.copy(signatureInput = value, errorMessage = "", successMessage = "") }
    }

    fun setSignatureFormat(format: MessageSigning.SignatureFormat) {
        _uiState.update { it.copy(signatureFormat = format) }
    }

    fun clearAll() {
        _uiState.update {
            it.copy(
                addressInput = "",
                messageInput = "",
                signatureInput = "",
                pendingMessagePsbt = null,
                pendingSignRequest = null,
                // Verifying a scanned ECDSA signature leaves a format this wallet can't sign in
                signatureFormat = if (it.isSilentPayment) MessageSigning.SignatureFormat.BIP322 else it.signatureFormat,
                errorMessage = "",
                successMessage = ""
            )
        }
    }

    // ========== Scanning ==========

    /** Shows the scanner; [target] is the field a plain address or message fills in. */
    fun startScanning(target: MessageScanTarget) {
        _uiState.update { it.copy(isScanning = true, scanTarget = target) }
    }

    fun stopScanning() {
        _uiState.update { it.copy(isScanning = false) }
    }

    /** A finished scan: closes the scanner and fills in the form, or stages a signing request. */
    fun onScan(scan: CompletedScan) {
        _uiState.update { it.copy(isScanning = false) }
        fillIn(MessageScanInput.from(scan, _uiState.value.scanTarget))
    }

    /** A scan another screen opened this one with. */
    fun onScanHandedOver(scan: CompletedScan) {
        viewModelScope.launch {
            // Arrives as the screen opens, and what a request may do depends on the wallet's kind
            walletKindLookup.join()
            fillIn(MessageScanInput.fromHandoff(scan.payload), scan.fileName)
        }
    }

    /** @param fileName The file [input] was read from, if it was */
    private fun fillIn(input: MessageScanInput, fileName: String? = null) {
        when (input) {
            is MessageScanInput.MessagePsbt -> if (verifyOnly) refuseSigning() else stageMessagePsbt(fileName) { PsbtUtils.parsePsbt(input.base64) }
            is MessageScanInput.Request -> if (verifyOnly) refuseSigning() else stageSignRequest(input.request)
            is MessageScanInput.Address -> _uiState.update {
                it.copy(
                    addressInput = input.address,
                    pendingMessagePsbt = null,
                    pendingSignRequest = null,
                    errorMessage = "",
                    successMessage = ""
                )
            }
            is MessageScanInput.Message -> _uiState.update {
                it.copy(messageInput = input.message, pendingMessagePsbt = null, errorMessage = "", successMessage = "")
            }
            is MessageScanInput.Signature -> _uiState.update {
                it.copy(
                    addressInput = input.address,
                    messageInput = input.message,
                    signatureInput = input.signature,
                    // Verifying tries only the selected protocol, so it has to be the signature's
                    signatureFormat = when (input.encoding) {
                        SignatureEncoding.BIP322_SIMPLE -> MessageSigning.SignatureFormat.BIP322
                        SignatureEncoding.RECOVERABLE_ECDSA -> MessageSigning.SignatureFormat.ELECTRUM
                        null -> it.signatureFormat
                    },
                    pendingMessagePsbt = null,
                    pendingSignRequest = null,
                    errorMessage = "",
                    successMessage = ""
                )
            }
            is MessageScanInput.Unusable -> _uiState.update {
                it.copy(errorMessage = input.reason, successMessage = "")
            }
        }
    }

    /** A signing request scanned with no wallet open. */
    private fun refuseSigning() {
        _uiState.update {
            it.copy(
                errorMessage = "This QR code holds a message-signing request. Signing needs a wallet: " +
                    "scan it from inside the wallet it's for.",
                successMessage = ""
            )
        }
    }

    /** A scanned BIP-322 message-signing PSBT: validate and fill the request, don't sign yet. */
    private fun stageMessagePsbt(fileName: String?, read: () -> Psbt?) {
        viewModelScope.launch {
            _uiState.update { it.copy(isProcessing = true, errorMessage = "", successMessage = "") }
            try {
                val psbt = withContext(Dispatchers.Default) { read() }
                if (psbt == null) {
                    _uiState.update { it.copy(errorMessage = "Could not parse the scanned PSBT") }
                    return@launch
                }
                val mismatch = withContext(Dispatchers.Default) { wallet.psbtNetworkMismatch(psbt, messageSigning = true) }
                if (mismatch != null) {
                    _uiState.update { it.copy(wrongNetwork = WrongNetworkRequest(psbt, fileName, mismatch)) }
                    return@launch
                }
                val (result, keyWarning) = withContext(Dispatchers.Default) {
                    val request = WalletMessageSigner.messagePsbtRequest(wallet, psbt)
                    request to if (request.isSuccess) WalletMessageSigner.messagePsbtKeyWarning(wallet, psbt) else null
                }
                // Refused, rather than shown, when its message isn't signed (WalletMessageSigner.refusal)
                result.fold(
                    onSuccess = { request ->
                        _uiState.update {
                            it.copy(
                                addressInput = request.address,
                                messageInput = request.message,
                                signatureInput = "",
                                signatureFormat = MessageSigning.SignatureFormat.BIP322,
                                pendingMessagePsbt = psbt,
                                pendingFileName = fileName,
                                pendingSignRequest = null,
                                stagedKeyWarning = keyWarning
                            )
                        }
                    },
                    onFailure = { error ->
                        _uiState.update {
                            it.copy(errorMessage = error.message ?: "Could not read the message-signing PSBT")
                        }
                    }
                )
            } finally {
                _uiState.update { it.copy(isProcessing = false) }
            }
        }
    }

    /**
     * Switches the wallet to the waiting request's network, once the user has confirmed it, and
     * stages the request. The wallet stays on that network.
     */
    fun switchNetwork() {
        val waiting = _uiState.value.wrongNetwork ?: return
        if (waiting.isSwitching || !waiting.mismatch.canSwitch) return
        _uiState.update { it.copy(wrongNetwork = waiting.copy(isSwitching = true, error = "")) }
        viewModelScope.launch {
            val switched = try {
                wallet.switchActiveWalletNetwork(waiting.mismatch.isTestnet)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.e(TAG, e) { "Switching the network failed" }
                false
            }
            if (switched) {
                _uiState.update { it.copy(wrongNetwork = null) }
                stageMessagePsbt(waiting.fileName) { waiting.psbt }
            } else {
                _uiState.update { it.copy(wrongNetwork = waiting.copy(isSwitching = false, error = SWITCH_FAILED)) }
            }
        }
    }

    /** Back to the form, without the request. */
    fun dismissWrongNetwork() {
        if (_uiState.value.wrongNetwork?.isSwitching == true) return
        _uiState.update { it.copy(wrongNetwork = null) }
    }

    /**
     * Fill in a scanned text signing request: the address (derived from its path) and the message.
     * Like the message-PSBT flow, nothing is signed until the user presses Sign.
     */
    private fun stageSignRequest(request: SignMessageRequest) {
        if (_uiState.value.isSilentPayment) {
            _uiState.update {
                it.copy(
                    errorMessage = "Silent payment wallets sign messages only from the watching " +
                        "wallet's message-signing PSBT QR.",
                    successMessage = ""
                )
            }
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(isProcessing = true, errorMessage = "", successMessage = "") }
            try {
                // Before it is shown, as for a message PSBT
                val refusal = withContext(Dispatchers.Default) { WalletMessageSigner.refusal(request.message) }
                if (refusal != null) {
                    _uiState.update { it.copy(errorMessage = refusal) }
                    return@launch
                }
                val requested = withContext(Dispatchers.Default) {
                    WalletMessageSigner.requestedKey(wallet, request)
                }
                if (requested == null) {
                    _uiState.update {
                        it.copy(errorMessage = "This wallet has no key to sign with at ${request.displayPath}")
                    }
                    return@launch
                }
                _uiState.update {
                    it.copy(
                        addressInput = requested.address,
                        messageInput = request.message,
                        signatureInput = "",
                        pendingMessagePsbt = null,
                        pendingSignRequest = request,
                        stagedKeyWarning = requested.keyWarning,
                        // These requests expect a classic recoverable signature.
                        signatureFormat = if (it.signatureFormat == MessageSigning.SignatureFormat.BIP322) {
                            MessageSigning.SignatureFormat.ELECTRUM
                        } else {
                            it.signatureFormat
                        }
                    )
                }
            } finally {
                _uiState.update { it.copy(isProcessing = false) }
            }
        }
    }

    // ========== Sign / Verify ==========

    /**
     * Signs or verifies what the form holds. A scanned request for a key that isn't the wallet's own
     * asks the user first; [keyConfirmed] is their answer ([confirmKey]).
     */
    fun signOrVerify(keyConfirmed: Boolean = false) {
        val current = _uiState.value
        if (current.canSign && !verifyOnly && current.keyWarning != null && !keyConfirmed) {
            _uiState.update { it.copy(confirmingKey = true, errorMessage = "", successMessage = "") }
            return
        }
        viewModelScope.launch {
            val state = _uiState.value
            _uiState.update { it.copy(isProcessing = true, errorMessage = "", successMessage = "") }
            try {
                if (state.canSign && !verifyOnly) {
                    // Each WalletMessageSigner call below refuses a message that holds a secret or is
                    // too long to read, however it got into the field (WalletMessageSigner.refusal)
                    val pending = state.pendingMessagePsbt
                    if (pending != null) {
                        // A scanned message-signing PSBT: sign it and show the signed PSBT QR.
                        val result = withContext(Dispatchers.Default) {
                            WalletMessageSigner.signMessagePsbt(wallet, pending)
                        }
                        result.fold(
                            onSuccess = { signed ->
                                // One still drawing an earlier signed PSBT must not replace this one
                                redrawing?.cancel()
                                val drawing = QrDrawing.psbt(
                                    signed.signedPsbtBase64, state.selectedOutputFormat, state.selectedDensity
                                )
                                _uiState.update {
                                    it.copy(
                                        signatureInput = signed.signature,
                                        successMessage = "Message signed successfully",
                                        signedMessagePsbt = signed.signedPsbtBase64,
                                        signedDrawing = drawing,
                                        isRegeneratingQR = false,
                                        signedQrError = "",
                                        showSignedPsbtDisplay = true
                                    )
                                }
                            },
                            onFailure = { error ->
                                _uiState.update {
                                    it.copy(errorMessage = error.message ?: "Failed to sign the message PSBT")
                                }
                            }
                        )
                    } else if (state.pendingSignRequest != null) {
                        // A scanned text request: sign with the key at its path, then show the
                        // signature QR straight away for the requesting wallet to scan back.
                        val result = withContext(Dispatchers.Default) {
                            WalletMessageSigner.signRequest(
                                wallet, state.pendingSignRequest, state.messageInput, state.signatureFormat
                            )
                        }
                        result.fold(
                            onSuccess = { signature ->
                                val bitmap = withContext(Dispatchers.Default) {
                                    QRCodeUtils.generateQRCode(signature)
                                }
                                _uiState.update {
                                    it.copy(
                                        signatureInput = signature,
                                        successMessage = "Message signed successfully",
                                        signatureQRBitmap = bitmap,
                                        showSignatureQR = bitmap != null
                                    )
                                }
                            },
                            onFailure = { error ->
                                _uiState.update { it.copy(errorMessage = error.message ?: "Failed to sign message") }
                            }
                        )
                    } else {
                        val result = withContext(Dispatchers.Default) {
                            WalletMessageSigner.signWithAddress(
                                wallet, state.addressInput, state.messageInput,
                                state.signatureFormat, state.isSilentPayment
                            )
                        }
                        result.fold(
                            onSuccess = { signature ->
                                _uiState.update {
                                    it.copy(signatureInput = signature, successMessage = "Message signed successfully")
                                }
                            },
                            onFailure = { error ->
                                _uiState.update { it.copy(errorMessage = error.message ?: "Failed to sign message") }
                            }
                        )
                    }
                } else if (state.canVerify) {
                    val outcome = withContext(Dispatchers.Default) {
                        WalletMessageSigner.verify(
                            state.addressInput, state.messageInput, state.signatureInput, state.signatureFormat
                        )
                    }
                    if (outcome.isValid) {
                        val formatName = outcome.detectedFormat?.displayName ?: "Unknown"
                        _uiState.update {
                            it.copy(
                                successMessage = "Signature is valid (Format: $formatName)",
                                signatureFormat = outcome.detectedFormat ?: it.signatureFormat
                            )
                        }
                    } else {
                        _uiState.update { it.copy(errorMessage = "Signature is invalid") }
                    }
                }
            } catch (e: Exception) {
                _uiState.update { it.copy(errorMessage = e.message ?: "An error occurred") }
            } finally {
                _uiState.update { it.copy(isProcessing = false) }
            }
        }
    }

    /** The user agreed to sign with a key that isn't the wallet's own. */
    fun confirmKey() {
        _uiState.update { it.copy(confirmingKey = false) }
        signOrVerify(keyConfirmed = true)
    }

    fun cancelKeyConfirmation() {
        _uiState.update { it.copy(confirmingKey = false) }
    }

    // ========== Signed-PSBT QR presentation ==========

    /** Drawing in progress; replaced by the next one, cancelled when the signed PSBT is left. */
    private var redrawing: Job? = null

    fun setOutputFormat(format: OutputFormat) = redraw(format, _uiState.value.selectedDensity)

    fun setDensity(density: QRDensity) = redraw(_uiState.value.selectedOutputFormat, density)

    /**
     * Draws the signed PSBT with [format] and [density]. The choice is kept only once its QR is
     * drawn, so the selectors and the QR on screen never disagree ([givesWayTo]).
     */
    private fun redraw(format: OutputFormat, density: QRDensity) {
        val psbt = _uiState.value.signedMessagePsbt ?: return
        _uiState.update { it.copy(isRegeneratingQR = true, signedQrError = "") }
        redrawing?.cancel()
        redrawing = viewModelScope.launch {
            val next = QrDrawing.psbt(psbt, format, density)
            _uiState.update {
                if (it.signedDrawing?.givesWayTo(next, sameContent = true) == false) {
                    it.copy(isRegeneratingQR = false, signedQrError = keptQrMessage(next).orEmpty())
                } else {
                    it.copy(
                        signedDrawing = next,
                        selectedOutputFormat = format,
                        selectedDensity = density,
                        isRegeneratingQR = false
                    )
                }
            }
        }
    }

    fun setShowSignedPsbtDisplay(show: Boolean) {
        _uiState.update { it.copy(showSignedPsbtDisplay = show) }
    }

    /** Leaves the signed-PSBT display, clears the request and opens the scanner for the next one. */
    fun scanAnother() {
        redrawing?.cancel()
        _uiState.update {
            it.copy(
                showSignedPsbtDisplay = false,
                signedMessagePsbt = null,
                signedDrawing = null,
                isRegeneratingQR = false,
                signedQrError = ""
            )
        }
        clearAll()
        startScanning(_uiState.value.scanTarget)
    }

    // ========== Bare signature QR dialog ==========

    fun showSignatureQr() {
        viewModelScope.launch {
            val bitmap = withContext(Dispatchers.Default) {
                QRCodeUtils.generateQRCode(_uiState.value.signatureInput)
            }
            _uiState.update { it.copy(signatureQRBitmap = bitmap, showSignatureQR = true) }
        }
    }

    fun dismissSignatureQr() {
        _uiState.update { it.copy(showSignatureQR = false) }
    }
}
