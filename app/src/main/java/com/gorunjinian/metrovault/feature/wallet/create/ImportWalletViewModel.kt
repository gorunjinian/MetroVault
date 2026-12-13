package com.gorunjinian.metrovault.feature.wallet.create

import android.annotation.SuppressLint
import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.gorunjinian.metrovault.data.model.DerivationPaths
import com.gorunjinian.metrovault.data.model.WalletCreationResult
import com.gorunjinian.metrovault.domain.Wallet
import com.gorunjinian.metrovault.domain.service.scan.CompletedScan
import com.gorunjinian.metrovault.domain.service.scan.ScannedPayload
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
 * ViewModel for the Import Wallet multi-step wizard.
 * Manages the 3-step flow: Configuration -> Seed Phrase Input -> Passphrase
 */
class ImportWalletViewModel(application: Application) : AndroidViewModel(application) {

    @SuppressLint("StaticFieldLeak")
    private val context = application.applicationContext

    // Dependencies
    private val wallet: Wallet by lazy { Wallet.getInstance(context) }

    // ========== UI State ==========

    data class UiState(
        // Current step (1-3)
        val currentStep: Int = 1,

        // Step 1: Configuration
        val expectedWordCount: Int = 12,
        val selectedDerivationPath: String = DerivationPaths.NATIVE_SEGWIT,
        val accountNumber: Int = 0,
        val isTestnet: Boolean = false,

        // Step 2: Mnemonic input
        val mnemonicWords: List<String> = emptyList(),
        val currentWord: String = "",
        val isKeyboardVisible: Boolean = true,
        // The words were scanned before the wizard opened, so step 1 has no length to choose and
        // going back to it keeps them. False again once they are edited.
        val isSeedHandedOver: Boolean = false,

        // Step 3: Passphrase
        val useBip39Passphrase: Boolean = false,
        val bip39Passphrase: String = "",
        val confirmBip39Passphrase: String = "",
        val savePassphraseLocally: Boolean = false, // true = save to disk, false = session only (default, as in Create)
        val realtimeFingerprint: String = "",
        // The fingerprint the passphrase had in MetroVault before v4.0.0, when that is another
        // one (#111). Import always uses BIP-39; a stateless wallet can open that one
        val preV4Fingerprint: String = "",

        // Common
        val errorMessage: String = "",
        val isImportingWallet: Boolean = false
    ) {
        // Derived properties
        val isMnemonicComplete: Boolean get() = mnemonicWords.size == expectedWordCount
        val isMnemonicValid: Boolean get() = isMnemonicComplete && isValidBip39Mnemonic(mnemonicWords)
    }

    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    // ========== Events ==========

    sealed class ImportWalletEvent {
        object WalletImported : ImportWalletEvent()
        object NavigateBack : ImportWalletEvent()
    }

    private val _events = MutableSharedFlow<ImportWalletEvent>()
    val events: SharedFlow<ImportWalletEvent> = _events.asSharedFlow()

    // ========== Step Navigation ==========

    fun goToNextStep() {
        _uiState.update { it.copy(currentStep = it.currentStep + 1) }
    }

    fun goToPreviousStep() {
        val currentStep = _uiState.value.currentStep
        if (currentStep > 1) {
            _uiState.update { state ->
                // Clear mnemonic when going back from step 2 to step 1
                // (but keep it when going from step 3 to step 2, or when it was handed over)
                if (currentStep == 2 && !state.isSeedHandedOver) {
                    state.copy(
                        currentStep = currentStep - 1,
                        mnemonicWords = emptyList(),
                        currentWord = ""
                    )
                } else {
                    state.copy(currentStep = currentStep - 1)
                }
            }
        } else {
            viewModelScope.launch {
                _events.emit(ImportWalletEvent.NavigateBack)
            }
        }
    }

    // ========== Step 1: Configuration ==========

    fun setWordCount(count: Int) {
        _uiState.update { it.copy(expectedWordCount = count) }
    }

    fun setDerivationPath(path: String) {
        _uiState.update { it.copy(selectedDerivationPath = path) }
    }

    fun setAccountNumber(accountNumber: Int) {
        _uiState.update { it.copy(accountNumber = accountNumber) }
    }

    /**
     * Toggles testnet mode and updates the derivation path accordingly.
     * Preserves the current address type (purpose) when switching.
     */
    fun setTestnetMode(enabled: Boolean) {
        _uiState.update { state ->
            state.copy(
                isTestnet = enabled,
                selectedDerivationPath = DerivationPaths.forNetwork(state.selectedDerivationPath, enabled)
            )
        }
    }

    // ========== Step 2: Mnemonic Input ==========

    fun setCurrentWord(word: String) {
        _uiState.update { it.copy(currentWord = word) }
    }

    fun addWord(word: String) {
        _uiState.update { state ->
            if (state.mnemonicWords.size < state.expectedWordCount) {
                state.copy(
                    mnemonicWords = state.mnemonicWords + word.lowercase().trim(),
                    currentWord = ""
                )
            } else {
                state
            }
        }
    }

    fun clearMnemonic() {
        _uiState.update { it.copy(mnemonicWords = emptyList(), currentWord = "", isSeedHandedOver = false) }
    }

    /**
     * A scan another screen opened the wizard with. Only a seed means anything here; after it the
     * wizard still starts at step 1, for the address type and account.
     */
    fun onScanHandedOver(scan: CompletedScan) {
        val seed = scan.payload as? ScannedPayload.Seed ?: return
        _uiState.update {
            it.copy(
                expectedWordCount = seed.words.size,
                mnemonicWords = seed.words,
                currentWord = "",
                isSeedHandedOver = true
            )
        }
    }

    /**
     * Replaces the mnemonic with a scanned SeedQR. Either supported length is accepted,
     * and the expected word count follows the scan so the step 1 choice never blocks it.
     */
    fun onSeedQrScanned(words: List<String>) {
        _uiState.update {
            it.copy(expectedWordCount = words.size, mnemonicWords = words, currentWord = "")
        }
    }

    fun setKeyboardVisible(visible: Boolean) {
        _uiState.update { it.copy(isKeyboardVisible = visible) }
    }

    // ========== Step 3: Passphrase ==========

    fun setUseBip39Passphrase(use: Boolean) {
        _uiState.update { it.copy(useBip39Passphrase = use) }
    }

    fun setBip39Passphrase(passphrase: String) {
        _uiState.update { it.copy(bip39Passphrase = passphrase) }
    }

    fun setConfirmBip39Passphrase(passphrase: String) {
        _uiState.update { it.copy(confirmBip39Passphrase = passphrase) }
    }

    fun setSavePassphraseLocally(save: Boolean) {
        _uiState.update { it.copy(savePassphraseLocally = save) }
    }

    /**
     * Updates the real-time fingerprint preview based on current mnemonic and passphrase.
     * Should be called when passphrase or mnemonic changes.
     */
    fun updateRealtimeFingerprint() {
        viewModelScope.launch {
            val state = _uiState.value
            if (!state.isMnemonicValid) {
                _uiState.update { it.copy(realtimeFingerprint = "", preV4Fingerprint = "") }
                return@launch
            }

            val passphrase = if (state.useBip39Passphrase) state.bip39Passphrase else ""
            val [fingerprint, preV4Fingerprint] = withContext(Dispatchers.IO) {
                wallet.calculateFingerprint(state.mnemonicWords, passphrase) to
                    wallet.preV4Fingerprint(state.mnemonicWords, passphrase)
            }
            _uiState.update {
                it.copy(realtimeFingerprint = fingerprint ?: "", preV4Fingerprint = preV4Fingerprint ?: "")
            }
        }
    }

    fun importWallet() {
        val state = _uiState.value

        // Validate mnemonic
        if (!state.isMnemonicValid) {
            _uiState.update { it.copy(errorMessage = "Invalid mnemonic phrase") }
            return
        }

        val passphraseError = validateBip39Passphrase(
            state.useBip39Passphrase, state.bip39Passphrase, state.confirmBip39Passphrase
        )
        if (passphraseError != null) {
            _uiState.update { it.copy(errorMessage = passphraseError) }
            return
        }

        _uiState.update { it.copy(errorMessage = "", isImportingWallet = true) }

        val finalPassphrase = if (state.useBip39Passphrase) state.bip39Passphrase else ""

        viewModelScope.launch {
            val result = wallet.createWallet(
                name = "Imported Wallet",
                mnemonic = state.mnemonicWords,
                derivationPath = state.selectedDerivationPath,
                passphrase = finalPassphrase,
                savePassphraseLocally = state.savePassphraseLocally,
                accountNumber = state.accountNumber
            )

            _uiState.update { it.copy(isImportingWallet = false) }

            when (result) {
                is WalletCreationResult.Success -> {
                    // Clear sensitive data
                    _uiState.update {
                        it.copy(
                            mnemonicWords = emptyList(),
                            currentWord = "",
                            bip39Passphrase = "",
                            confirmBip39Passphrase = "",
                            preV4Fingerprint = ""
                        )
                    }
                    _events.emit(ImportWalletEvent.WalletImported)
                }
                is WalletCreationResult.Error -> {
                    _uiState.update { it.copy(errorMessage = result.reason.message) }
                }
            }
        }
    }

    /**
     * Clears all sensitive data when the ViewModel is destroyed.
     */
    override fun onCleared() {
        super.onCleared()
        _uiState.update {
            it.copy(
                mnemonicWords = emptyList(),
                currentWord = "",
                bip39Passphrase = "",
                confirmBip39Passphrase = ""
            )
        }
    }
}
