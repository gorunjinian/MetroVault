package com.gorunjinian.metrovault.feature.wallet.create

import android.annotation.SuppressLint
import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.gorunjinian.metrovault.core.logging.AppLog
import com.gorunjinian.metrovault.data.model.CosignerInfo
import com.gorunjinian.metrovault.data.model.MultisigConfig
import com.gorunjinian.metrovault.data.model.Result
import com.gorunjinian.metrovault.domain.MultisigImportWallet
import com.gorunjinian.metrovault.domain.Wallet
import com.gorunjinian.metrovault.domain.manager.LocalCosignerCheck
import com.gorunjinian.metrovault.domain.manager.PassphraseManager
import com.gorunjinian.metrovault.domain.service.multisig.CosignerSeedMatch
import com.gorunjinian.metrovault.domain.service.multisig.CosignerSeedMatcher
import com.gorunjinian.metrovault.domain.service.multisig.MultisigAddressService
import com.gorunjinian.metrovault.domain.service.multisig.MultisigDescriptorParser
import com.gorunjinian.metrovault.domain.service.multisig.MultisigSetupFormat
import com.gorunjinian.metrovault.domain.service.scan.CompletedScan
import com.gorunjinian.metrovault.domain.service.scan.ScannedPayload
import com.gorunjinian.metrovault.feature.scan.mismatchMessage
import kotlinx.coroutines.CoroutineScope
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
 *
 * Tests pass [walletOverride] and [scopeOverride]: the app's [Wallet] needs a Context, and
 * [viewModelScope] the main thread.
 */
class ImportMultisigViewModel internal constructor(
    application: Application,
    walletOverride: MultisigImportWallet?,
    scopeOverride: CoroutineScope?
) : AndroidViewModel(application) {

    constructor(application: Application) : this(application, null, null)

    companion object {
        private const val TAG = "ImportMultisigVM"
    }

    @SuppressLint("StaticFieldLeak")
    private val context = application.applicationContext

    // Dependencies
    private val wallet: MultisigImportWallet by lazy { walletOverride ?: Wallet.getInstance(context) }
    private val scope: CoroutineScope by lazy { scopeOverride ?: viewModelScope }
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
        val seedAwaitingPassphrase: ScannedPayload.Seed? = null,
        /**
         * A saved key with a cosigner's fingerprint whose wallets ask for its passphrase: it is
         * shown as this phone's only once the passphrase proves it gives the key the setup lists.
         */
        val keyAwaitingPassphrase: PassphraseManager.KeyPassphraseInfo? = null,
        val keyPassphraseError: String = ""
    ) {
        /** Cosigners nothing on this phone signs for yet, which a scanned seed may prove. */
        val cosignersToProve: List<CosignerInfo>
            get() = parsedConfig?.cosigners.orEmpty().filter { !it.isLocal && !it.isExternal }

        /** Whether the camera for a cosigner seed should be up (not while a seed is checked). */
        val showsCosignerSeedScanner: Boolean
            get() = isScanningCosignerSeed && !isCheckingCosignerSeed && seedAwaitingPassphrase == null
    }

    private val _uiState = MutableStateFlow(UiState())

    /** Saved keys whose passphrase was entered for this import; dropped if it is refused or cancelled. */
    private val keysUnlockedHere = mutableSetOf<String>()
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
        dropKeysUnlockedHere()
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
            is ScannedPayload.MultisigSetup -> scope.launch {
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
                    // A saved key is shown as this phone's only once it gives the key the setup lists
                    val (config, keyAwaitingPassphrase) = checkSavedKeys(parsed.config) ?: return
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
                            verificationAddress = verificationAddress,
                            keyAwaitingPassphrase = keyAwaitingPassphrase,
                            keyPassphraseError = ""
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

        scope.launch {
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

            } catch (e: Exception) {
                AppLog.e(TAG, e) { "Error importing multisig wallet: ${e.message}" }
                _uiState.update { it.copy(isImporting = false) }
                showError("Import failed: ${e.message}")
            }
        }
    }

    // ========== Keys saved on this phone ==========

    /**
     * [config] with a cosigner local only where a saved key's seed gives the key the setup lists
     * for it ([Wallet.checkLocalCosigners]), and the saved key still to be checked with its
     * passphrase, if any. Null when a saved key gives another key: the setup is refused.
     */
    private suspend fun checkSavedKeys(
        config: MultisigConfig
    ): Pair<MultisigConfig, PassphraseManager.KeyPassphraseInfo?>? =
        when (val check = wallet.checkLocalCosigners(config)) {
            is LocalCosignerCheck.Proven -> check.config to null
            is LocalCosignerCheck.NeedsPassphrase -> check.config to check.key
            is LocalCosignerCheck.WrongKey -> {
                AppLog.w(TAG) { "A saved key's fingerprint is listed with a key it doesn't give" }
                showError(check.message)
                null
            }
        }

    /**
     * The passphrase for [UiState.keyAwaitingPassphrase]. Once it gives the key's fingerprint it is
     * kept as the key's session seed, as when a multisig wallet asks for it on opening, and the
     * setup is checked again with it. Home drops session seeds when it opens, so it lasts through
     * the import and Verify & Register; a refused or cancelled import drops it at once.
     */
    fun enterKeyPassphrase(passphrase: String) {
        scope.launch { applyKeyPassphrase(passphrase) }
    }

    private suspend fun applyKeyPassphrase(passphrase: String) {
        val key = _uiState.value.keyAwaitingPassphrase ?: return
        _uiState.update { it.copy(keyAwaitingPassphrase = null, keyPassphraseError = "") }
        try {
            val fingerprint = withContext(Dispatchers.Default) { wallet.calculateFingerprint(key.mnemonic, passphrase) }
            if (!key.fingerprint.equals(fingerprint, ignoreCase = true)) {
                _uiState.update {
                    it.copy(
                        keyAwaitingPassphrase = key,
                        keyPassphraseError = "With that passphrase, the key's fingerprint is " +
                            "${fingerprint?.uppercase()}, not ${key.fingerprint.uppercase()}."
                    )
                }
                return
            }
            wallet.setSessionKeyPassphrase(key.keyId, passphrase)
            keysUnlockedHere += key.keyId
            val config = _uiState.value.parsedConfig ?: return
            val (checked, next) = checkSavedKeys(config) ?: return
            _uiState.update { it.copy(parsedConfig = checked, keyAwaitingPassphrase = next) }
        } catch (e: Exception) {
            AppLog.e(TAG, e) { "Checking a saved key failed" }
            showError("Couldn't check key ${key.fingerprint.uppercase()}. Scan the setup again.")
        }
    }

    /** Without the passphrase the saved key can't be checked, so the setup isn't imported. */
    fun cancelKeyPassphrase() {
        val key = _uiState.value.keyAwaitingPassphrase ?: return
        showError(
            "This setup lists key ${key.fingerprint.uppercase()}, which is saved on this phone with a " +
                "passphrase. Without the passphrase, this phone can't check that the setup lists this " +
                "key's public key. Scan the setup again and enter it."
        )
    }

    /** The fingerprint the awaiting saved key has with [passphrase], for the dialog's preview. */
    suspend fun keyPassphraseFingerprint(passphrase: String): String? {
        val key = _uiState.value.keyAwaitingPassphrase ?: return null
        return withContext(Dispatchers.Default) { wallet.calculateFingerprint(key.mnemonic, passphrase) }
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
        scope.launch {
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

    /**
     * Ends the import with [message]. Nothing entered for it stays: not the words of a saved key
     * waiting for its passphrase, nor a passphrase entered for one of its keys.
     */
    private fun showError(message: String) {
        dropKeysUnlockedHere()
        _uiState.update {
            it.copy(
                screenState = ScreenState.ERROR,
                errorMessage = message,
                isScanning = false,
                keyAwaitingPassphrase = null,
                keyPassphraseError = ""
            )
        }
    }

    private fun dropKeysUnlockedHere() {
        keysUnlockedHere.forEach(wallet::clearSessionKeyPassphrase)
        keysUnlockedHere.clear()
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