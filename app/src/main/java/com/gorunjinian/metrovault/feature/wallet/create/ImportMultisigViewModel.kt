package com.gorunjinian.metrovault.feature.wallet.create

import android.annotation.SuppressLint
import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.gorunjinian.metrovault.core.logging.AppLog
import com.gorunjinian.metrovault.data.model.CosignerInfo
import com.gorunjinian.metrovault.data.model.MultisigConfig
import com.gorunjinian.metrovault.data.model.Result
import com.gorunjinian.metrovault.domain.Wallet
import com.gorunjinian.metrovault.domain.manager.WalletCreationManager
import com.gorunjinian.metrovault.domain.service.multisig.CosignerSeedMatch
import com.gorunjinian.metrovault.domain.service.multisig.CosignerSeedMatcher
import com.gorunjinian.metrovault.domain.service.multisig.MultisigAddressService
import com.gorunjinian.metrovault.domain.service.multisig.MultisigDescriptorParser
import com.gorunjinian.metrovault.domain.service.multisig.MultisigSetupFormat
import com.gorunjinian.metrovault.domain.service.scan.CompletedScan
import com.gorunjinian.metrovault.domain.service.scan.ScannedPayload
import com.gorunjinian.metrovault.feature.scan.mismatchMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * ViewModel for importing multisig wallets from descriptors.
 */
class ImportMultisigViewModel(application: Application) : AndroidViewModel(application) {

    companion object {
        private const val TAG = "ImportMultisigVM"
    }

    @SuppressLint("StaticFieldLeak")
    private val context = application.applicationContext

    // Dependencies
    private val wallet: Wallet by lazy { Wallet.getInstance(context) }
    private val descriptorParser = MultisigDescriptorParser()
    private val addressService = MultisigAddressService()

    // ========== UI State ==========

    enum class ScreenState {
        INITIAL,    // Show instructions and scan button
        SCANNING,   // Camera active, scanning for QR code
        PARSED,     // Descriptor parsed, showing confirmation
        ERROR       // Error state with retry option
    }

    data class UiState(
        val screenState: ScreenState = ScreenState.INITIAL,
        val isScanning: Boolean = false,
        val parsedConfig: MultisigConfig? = null,
        val walletName: String = "Multisig Wallet",
        val isImporting: Boolean = false,
        val errorMessage: String = "",
        // BSMS address verification
        val isBsmsFormat: Boolean = false,
        val addressVerified: Boolean? = null, // null = not applicable, true/false = result
        val verificationAddress: String? = null,
        // Proving a cosigner whose seed stays off the phone (see CosignerInfo.isExternal)
        val isScanningCosignerSeed: Boolean = false,
        val isCheckingCosignerSeed: Boolean = false,
        val cosignerSeedError: String = "",
        /** A scanned seed that matched no cosigner on its own, waiting for its passphrase. */
        val seedAwaitingPassphrase: ScannedPayload.Seed? = null
    ) {
        /** Cosigners nothing on this phone signs for yet, which a scanned seed may prove. */
        val cosignersToProve: List<CosignerInfo>
            get() = parsedConfig?.cosigners.orEmpty().filter { !it.isLocal && !it.isExternal }

        /** Whether the camera for a cosigner seed should be up (not while a seed is checked). */
        val showsCosignerSeedScanner: Boolean
            get() = isScanningCosignerSeed && !isCheckingCosignerSeed && seedAwaitingPassphrase == null
    }

    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    // ========== Events ==========

    sealed class ImportEvent {
        /** Wallet created (unverified). [walletId] is used to open the verify/register ceremony. */
        data class WalletImported(val walletId: String) : ImportEvent()
        object NavigateBack : ImportEvent()
    }

    private val _events = MutableSharedFlow<ImportEvent>()
    val events: SharedFlow<ImportEvent> = _events.asSharedFlow()

    // ========== Actions ==========

    fun startScanning() {
        _uiState.update {
            it.copy(screenState = ScreenState.SCANNING, isScanning = true, errorMessage = "")
        }
    }

    fun cancelScanning() {
        _uiState.update {
            it.copy(screenState = ScreenState.INITIAL, isScanning = false)
        }
    }

    fun resetToInitial() {
        _uiState.update {
            UiState() // Reset to default state
        }
    }

    fun setWalletName(name: String) {
        _uiState.update { it.copy(walletName = name) }
    }

    /** A finished scan: parse it if it is a multisig setup, otherwise show what it was instead. */
    fun onScan(scan: CompletedScan) {
        when (val payload = scan.payload) {
            is ScannedPayload.MultisigSetup -> viewModelScope.launch {
                processDescriptor(payload.content, payload.walletName)
            }
            else -> showError(payload.mismatchMessage("a multisig setup"))
        }
    }

    /**
     * Process a decoded multisig input string.
     * Supports plain descriptors, BSMS (BIP-0129) records, and ColdCard setup files.
     * When BSMS format is detected, performs address verification.
     *
     * The wallet name field is prefilled from (in priority order): the content's own
     * name (setup file `Name:`), the QR transport's embedded name (UR:OUTPUT-DESCRIPTOR),
     * or a generic "M-of-N Multisig" fallback.
     *
     * @param descriptor The decoded text content
     * @param qrWalletName Wallet name embedded in the QR transport, if any
     */
    private suspend fun processDescriptor(descriptor: String, qrWalletName: String? = null) {
        try {
            AppLog.d(TAG) { "Processing descriptor" }

            _uiState.update { it.copy(isScanning = false) }

            // Get local wallet fingerprints for matching
            val localFingerprints = getLocalWalletFingerprints()
            AppLog.d(TAG) { "Matching against ${localFingerprints.size} local fingerprint(s)" }

            // Parse the input (format detection happens inside the parser)
            val result = withContext(Dispatchers.Default) {
                descriptorParser.parse(descriptor, localFingerprints)
            }

            when (result) {
                is Result.Success -> {
                    val parsed = result.value
                    val config = parsed.config
                    val isBsmsFormat = parsed.sourceFormat == MultisigSetupFormat.BSMS
                    val verificationAddress = parsed.verificationAddress
                    val defaultName = parsed.suggestedName
                        ?: qrWalletName
                        ?: "${config.m}-of-${config.n} Multisig"

                    // Perform BSMS address verification if applicable
                    var addressVerified: Boolean? = null
                    if (isBsmsFormat && verificationAddress != null) {
                        addressVerified = withContext(Dispatchers.Default) {
                            verifyBsmsAddress(config, verificationAddress)
                        }
                        AppLog.d(TAG) { "BSMS address verification result: $addressVerified" }
                    }

                    _uiState.update {
                        it.copy(
                            screenState = ScreenState.PARSED,
                            parsedConfig = config,
                            walletName = defaultName,
                            isBsmsFormat = isBsmsFormat,
                            addressVerified = addressVerified,
                            verificationAddress = verificationAddress
                        )
                    }
                }
                is Result.Error -> {
                    showError(result.error)
                }
            }
        } catch (e: Exception) {
            AppLog.e(TAG, e) { "Error processing descriptor: ${e.message}" }
            showError("Failed to process descriptor: ${e.message}")
        }
    }

    /**
     * Verify that the BSMS verification address matches the expected first receive address.
     *
     * @param config The parsed multisig configuration
     * @param expectedAddress The verification address from BSMS record
     * @return True if address matches, false otherwise
     */
    private fun verifyBsmsAddress(config: MultisigConfig, expectedAddress: String): Boolean {
        return try {
            val isTestnet = config.isTestnet()
            val result = addressService.generateMultisigAddress(
                config = config,
                index = 0,
                isChange = false,
                isTestnet = isTestnet
            )

            when (result) {
                is Result.Success -> {
                    val bitcoinAddress = result.value
                    val generatedAddress = bitcoinAddress.address
                    val matches = generatedAddress == expectedAddress
                    if (!matches) {
                        AppLog.w(TAG) { "BSMS address mismatch between expected and generated" }
                    }
                    matches
                }
                is Result.Error -> {
                    AppLog.e(TAG) { "Failed to generate address for verification: ${result.error}" }
                    false
                }
            }
        } catch (e: Exception) {
            AppLog.e(TAG, e) { "BSMS address verification error: ${e.message}" }
            false
        }
    }

    /**
     * Imports the multisig wallet with the parsed configuration.
     */
    fun importMultisigWallet() {
        val state = _uiState.value
        val config = state.parsedConfig ?: return

        if (state.walletName.isBlank()) {
            showError("Please enter a wallet name")
            return
        }

        _uiState.update { it.copy(isImporting = true) }

        viewModelScope.launch {
            try {
                val walletId = wallet.createMultisigWallet(
                    name = state.walletName.trim(),
                    config = config
                )

                _uiState.update { it.copy(isImporting = false) }

                if (walletId != null) {
                    AppLog.d(TAG) { "Multisig wallet imported successfully" }
                    _events.emit(ImportEvent.WalletImported(walletId))
                } else {
                    showError("Failed to import multisig wallet")
                }

            } catch (e: WalletCreationManager.PassphraseModeConflictException) {
                _uiState.update { it.copy(isImporting = false) }
                showError(e.message.orEmpty())
            } catch (e: Exception) {
                AppLog.e(TAG, e) { "Error importing multisig wallet: ${e.message}" }
                _uiState.update { it.copy(isImporting = false) }
                showError("Import failed: ${e.message}")
            }
        }
    }

    // ========== Cosigners held off the phone ==========

    /**
     * Opens the camera for the seed of a cosigner the user keeps off the phone. The seed only
     * proves which cosigner it is; nothing of it is saved, and the user scans it again to sign.
     */
    fun startCosignerSeedScan() {
        _uiState.update {
            it.copy(isScanningCosignerSeed = true, cosignerSeedError = "", seedAwaitingPassphrase = null)
        }
    }

    fun cancelCosignerSeedScan() {
        _uiState.update {
            it.copy(isScanningCosignerSeed = false, cosignerSeedError = "", seedAwaitingPassphrase = null)
        }
    }

    /** Takes a scanned seed to check; anything else keeps the camera up and says what it was. */
    fun onCosignerSeedScan(scan: CompletedScan): Boolean {
        val seed = scan.payload as? ScannedPayload.Seed
        if (seed == null) {
            _uiState.update { it.copy(cosignerSeedError = scan.payload.mismatchMessage("a seed")) }
            return false
        }
        checkCosignerSeed(seed, passphrase = "")
        return true
    }

    /** The passphrase for [UiState.seedAwaitingPassphrase]. */
    fun enterCosignerPassphrase(passphrase: String) {
        val seed = _uiState.value.seedAwaitingPassphrase ?: return
        checkCosignerSeed(seed, passphrase)
    }

    /** Back to the camera without trying a passphrase. */
    fun cancelCosignerPassphrase() {
        _uiState.update { it.copy(seedAwaitingPassphrase = null, cosignerSeedError = "") }
    }

    /** The master fingerprint the awaiting seed has with [passphrase], for the dialog's preview. */
    suspend fun cosignerSeedFingerprint(passphrase: String): String? {
        val seed = _uiState.value.seedAwaitingPassphrase ?: return null
        return withContext(Dispatchers.Default) { wallet.calculateFingerprint(seed.words, passphrase) }
    }

    private fun checkCosignerSeed(seed: ScannedPayload.Seed, passphrase: String) {
        val candidates = _uiState.value.cosignersToProve
        _uiState.update {
            it.copy(isCheckingCosignerSeed = true, cosignerSeedError = "", seedAwaitingPassphrase = null)
        }
        viewModelScope.launch {
            val match = try {
                withContext(Dispatchers.Default) { CosignerSeedMatcher.match(seed.words, passphrase, candidates) }
            } catch (e: Exception) {
                AppLog.e(TAG, e) { "Checking a cosigner seed failed" }
                null
            }
            _uiState.update { state ->
                when (match) {
                    is CosignerSeedMatch.Found -> state.copy(
                        parsedConfig = state.parsedConfig?.markExternal(match.key.cosigner),
                        isScanningCosignerSeed = false,
                        isCheckingCosignerSeed = false
                    )
                    is CosignerSeedMatch.NotACosigner -> if (passphrase.isEmpty()) {
                        // Without a passphrase the seed may simply need one
                        state.copy(seedAwaitingPassphrase = seed, isCheckingCosignerSeed = false)
                    } else {
                        state.copy(
                            cosignerSeedError = "With that passphrase, the seed's fingerprint is " +
                                "${match.fingerprint.uppercase()}. ${keysLeftToProve(candidates)}",
                            isCheckingCosignerSeed = false
                        )
                    }
                    is CosignerSeedMatch.WrongKey -> state.copy(
                        cosignerSeedError = "That seed is key ${match.cosigner.fingerprint.uppercase()}, but it " +
                            "doesn't give the public key this setup lists for it at " +
                            "m/${match.cosigner.derivationPath.removePrefix("m/")}. Check the setup with your coordinator.",
                        isCheckingCosignerSeed = false
                    )
                    null -> state.copy(
                        cosignerSeedError = "Couldn't read that seed. Try scanning it again.",
                        isCheckingCosignerSeed = false
                    )
                }
            }
        }
    }

    /** The cosigner a scanned seed proved, now marked as held off the phone. */
    private fun MultisigConfig.markExternal(cosigner: CosignerInfo): MultisigConfig =
        copy(cosigners = cosigners.map { if (it == cosigner) it.copy(isExternal = true) else it })

    private fun keysLeftToProve(candidates: List<CosignerInfo>): String {
        val fingerprints = candidates.map { it.fingerprint.uppercase() }
        return if (fingerprints.size == 1) {
            "The key this phone can't sign with yet is ${fingerprints.first()}."
        } else {
            "The keys this phone can't sign with yet are ${fingerprints.joinToString(", ")}."
        }
    }

    // ========== Private Helpers ==========

    private fun showError(message: String) {
        _uiState.update {
            it.copy(
                screenState = ScreenState.ERROR,
                errorMessage = message,
                isScanning = false
            )
        }
    }

    /**
     * Fingerprints of the saved keys: each single-sig wallet's, and each multisig's local keys. A
     * multisig's own fingerprint is left out, as it can be an external cosigner's, which no
     * saved key holds.
     */
    private fun getLocalWalletFingerprints(): List<String> =
        wallet.wallets.value.flatMap { metadata ->
            if (metadata.isMultisig) {
                metadata.multisigConfig?.localKeyFingerprints.orEmpty()
            } else {
                listOf(metadata.masterFingerprint)
            }
        }.map { it.lowercase() }.distinct()
}