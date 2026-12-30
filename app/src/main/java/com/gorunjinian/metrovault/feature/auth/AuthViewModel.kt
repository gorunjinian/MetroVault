package com.gorunjinian.metrovault.feature.auth

import android.annotation.SuppressLint
import android.app.Application
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.gorunjinian.metrovault.core.crypto.BiometricPasswordManager
import com.gorunjinian.metrovault.core.crypto.SessionKeyManager
import com.gorunjinian.metrovault.core.logging.AppLog
import com.gorunjinian.metrovault.core.storage.SecureStorage
import com.gorunjinian.metrovault.core.ui.components.wipe
import com.gorunjinian.metrovault.data.model.DerivationPaths
import com.gorunjinian.metrovault.data.model.WalletCreationResult
import com.gorunjinian.metrovault.data.repository.UserPreferencesRepository
import com.gorunjinian.metrovault.domain.Wallet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.crypto.Cipher

/**
 * ViewModel for authentication screens (UnlockScreen, SetupPasswordScreen).
 * Centralizes auth-related state management and business logic.
 */
class AuthViewModel(application: Application) : AndroidViewModel(application) {

    @SuppressLint("StaticFieldLeak")
    private val context = application.applicationContext

    // Dependencies - in a real app, these would be injected via Hilt/Koin
    private val secureStorage: SecureStorage by lazy { SecureStorage(context) }
    private val wallet: Wallet by lazy { Wallet.getInstance(context) }
    private val userPreferencesRepository: UserPreferencesRepository by lazy {
        UserPreferencesRepository(context)
    }
    private val biometricPasswordManager: BiometricPasswordManager by lazy {
        BiometricPasswordManager(context)
    }

    companion object {
        private const val TAG = "AuthViewModel"

        // The throwaway wallet a duress session shows so Home is not empty.
        private const val DURESS_WALLET_NAME = "My Wallet"
        private const val DURESS_WALLET_WORDS = 12
    }

    // ========== UI State ==========

    data class UnlockUiState(
        val errorMessage: String = "",
        val isAuthenticating: Boolean = false,
        val canUseFingerprint: Boolean = false
    )

    data class SetupUiState(
        val errorMessage: String = "",
        val isProcessing: Boolean = false
    )

    private val _unlockState = MutableStateFlow(UnlockUiState())
    val unlockState: StateFlow<UnlockUiState> = _unlockState.asStateFlow()

    private val _setupState = MutableStateFlow(SetupUiState())
    val setupState: StateFlow<SetupUiState> = _setupState.asStateFlow()

    // What is typed in the password fields. The fields edit these directly, so they are kept out
    // of the UI states: nothing can write an older value back over what the user is typing.
    val unlockPasswordField = TextFieldState()
    val setupPasswordField = TextFieldState()
    val setupConfirmField = TextFieldState()

    // ========== Events ==========

    sealed class AuthEvent {
        data class UnlockSuccess(val autoOpenRequested: Boolean) : AuthEvent()
        object SetupComplete : AuthEvent()
        object DataWiped : AuthEvent()
    }

    private val _events = MutableSharedFlow<AuthEvent>()
    val events: SharedFlow<AuthEvent> = _events.asSharedFlow()

    // ========== Initialization ==========

    init {
        // Typing dismisses the error. A change that leaves a field empty doesn't count: that is
        // also what clearing the password after a failed attempt looks like, and its error has to
        // stay. Watching the length avoids copying the password on every keystroke.
        viewModelScope.launch {
            snapshotFlow { unlockPasswordField.text.length }
                .filter { it > 0 }
                .collect { _unlockState.update { it.copy(errorMessage = "") } }
        }
        viewModelScope.launch {
            snapshotFlow { setupPasswordField.text.length to setupConfirmField.text.length }
                .filter { (password, confirm) -> password > 0 || confirm > 0 }
                .collect { _setupState.update { it.copy(errorMessage = "") } }
        }

        // Observe biometric settings
        viewModelScope.launch {
            userPreferencesRepository.biometricsEnabled.collect { enabled ->
                _unlockState.update { it.copy(canUseFingerprint = enabled && biometricPasswordManager.hasSlot()) }
            }
        }
    }

    // ========== Unlock Screen Actions ==========

    /** Unlock with what is typed in the password field. */
    fun unlockWithPassword() {
        val password = unlockPasswordField.text.toString()
        if (password.isEmpty()) {
            _unlockState.update { it.copy(errorMessage = "Password cannot be empty") }
            return
        }
        unlock(password, fromBiometric = false)
    }

    private fun unlock(password: String, fromBiometric: Boolean) {
        // Read when the user acts, on the main thread: if the app is locked
        // from here on, the unlock starts no session
        val generation = SessionKeyManager.getInstance().currentGeneration()
        viewModelScope.launch {
            _unlockState.update { it.copy(isAuthenticating = true) }

            // Machine-originated attempts (biometric-stored password) must not
            // count toward the lockout/wipe counters - they are not brute force -
            // and must never be able to trigger the duress wipe.
            val result = withContext(Dispatchers.IO) {
                secureStorage.verifyPassword(
                    password,
                    byFingerprint = fromBiometric,
                    generation = generation
                )
            }
            // It may have moved or removed the fingerprint setup
            userPreferencesRepository.reload()

            if (result.isDuress) {
                openDuressSession()
            } else if (result.success) {
                wallet.setSession(result.isDecoy)
                val isDecoy = result.isDecoy
                val loaded = withContext(Dispatchers.IO) {
                    wallet.loadWalletList()
                }

                if (loaded) {
                    val wallets = wallet.wallets.value
                    val autoOpenRequested = wallets.size == 1 && withContext(Dispatchers.IO) {
                        secureStorage.opensSingleWallet(isDecoy)
                    }

                    // Clear password from state
                    unlockPasswordField.wipe()
                    _unlockState.update { it.copy(errorMessage = "") }
                    System.gc()

                    _events.emit(AuthEvent.UnlockSuccess(autoOpenRequested))
                } else if (SessionKeyManager.getInstance().isSessionActive.value) {
                    _unlockState.update {
                        it.copy(isAuthenticating = false, errorMessage = "Failed to load wallets")
                    }
                } else {
                    showUnlockAgain()
                }
            } else if (result.interrupted) {
                showUnlockAgain()
            } else if (fromBiometric && !result.lockedOut) {
                // The biometric-stored password no longer matches any vault -
                // it is stale (e.g. the password was changed without updating
                // biometric unlock). Disable biometrics rather than letting
                // repeated taps feed the failed-attempt counters.
                disableOutdatedBiometrics()
            } else {
                // Check if wipe on failed attempts is enabled
                val wipeEnabled = userPreferencesRepository.wipeOnFailedAttempts.value
                val failedAttempts = secureStorage.getFailedAttemptCount()

                if (!fromBiometric && wipeEnabled && failedAttempts >= 4) {
                    // Wipe all data and navigate to setup
                    withContext(Dispatchers.IO) {
                        secureStorage.wipeAllData()
                    }
                    // The wipe cleared the settings file; drop the stale
                    // in-memory flags too (same as the duress path)
                    userPreferencesRepository.reload()
                    unlockPasswordField.wipe()
                    _unlockState.update { it.copy(isAuthenticating = false, errorMessage = "") }
                    _events.emit(AuthEvent.DataWiped)
                } else {
                    unlockPasswordField.wipe()
                    _unlockState.update {
                        it.copy(
                            isAuthenticating = false,
                            errorMessage = result.errorMessage ?: "Incorrect password"
                        )
                    }
                }
            }
        }
    }

    /**
     * The app was locked before the wallets could be shown: nothing was opened
     * and nothing failed.
     */
    private fun showUnlockAgain() {
        unlockPasswordField.wipe()
        _unlockState.update { it.copy(isAuthenticating = false, errorMessage = "") }
    }

    fun unlockWithBiometrics(cipher: Cipher) {
        viewModelScope.launch {
            when (val decrypted = biometricPasswordManager.decryptPassword(cipher)) {
                BiometricPasswordManager.DecryptResult.Failed -> _unlockState.update {
                    it.copy(errorMessage = "Failed to decrypt password. Please use password to unlock.")
                }
                // Left by a fingerprint setup cut short: neither wipe nor open
                // anything, and ask for the password like any outdated setup.
                BiometricPasswordManager.DecryptResult.TargetMismatch -> disableOutdatedBiometrics()
                is BiometricPasswordManager.DecryptResult.Opened -> when {
                    // The duress slot holds a random token, not a password: a
                    // successful biometric decrypt of it is the trigger. The
                    // target is the one sealed with the token.
                    decrypted.target == BiometricPasswordManager.TARGET_DURESS -> openDuressSession(decrypted.secret)
                    decrypted.secret.isEmpty() -> _unlockState.update { it.copy(errorMessage = "Password cannot be empty") }
                    else -> unlock(decrypted.secret, fromBiometric = true)
                }
            }
        }
    }

    /**
     * Turns biometric unlock off after it produced something unusable (a
     * password that no longer opens the vault it was set up for, or a slot
     * that disagrees with the settings), so the user is asked for the password
     * instead.
     */
    private suspend fun disableOutdatedBiometrics() {
        withContext(Dispatchers.IO) {
            secureStorage.disableFingerprint()
        }
        userPreferencesRepository.reload()
        unlockPasswordField.wipe()
        _unlockState.update {
            it.copy(
                isAuthenticating = false,
                errorMessage = "Saved biometric credentials are outdated. Biometric unlock has been disabled — please use your password."
            )
        }
    }

    /**
     * Duress unlock, by password or by fingerprint: destroy everything, then
     * open the fake session so the screen looks like an ordinary unlock.
     *
     * The session runs in decoy mode (its settings never mention decoy or
     * duress features), with a freshly generated Native SegWit wallet that
     * lives only in RAM (see [SecureStorage.enterDuressSession]). The next
     * lock ends the session, and with no main password left the app then
     * shows first-time setup.
     *
     * @param fingerprintSecret what the duress fingerprint gave, null for the password
     */
    private suspend fun openDuressSession(fingerprintSecret: String? = null) {
        _unlockState.update { it.copy(isAuthenticating = true, errorMessage = "") }

        withContext(Dispatchers.IO) {
            secureStorage.enterDuressSession(fingerprintSecret)
        }
        // The wipe cleared the settings file; drop the stale in-memory flags
        // too (fingerprint unlock, wipe-on-failed-login, ...).
        userPreferencesRepository.reload()

        wallet.setSession(isDecoy = true)
        withContext(Dispatchers.IO) {
            val mnemonic = wallet.generateMnemonic(DURESS_WALLET_WORDS)
            val result = wallet.createWallet(
                name = DURESS_WALLET_NAME,
                mnemonic = mnemonic,
                derivationPath = DerivationPaths.NATIVE_SEGWIT
            )
            if (result !is WalletCreationResult.Success) {
                AppLog.e(TAG) { "Duress wallet creation failed: $result" }
            }
            wallet.loadWalletList()
        }

        unlockPasswordField.wipe()
        _unlockState.update { it.copy(errorMessage = "") }
        System.gc()

        _events.emit(AuthEvent.UnlockSuccess(autoOpenRequested = false))
    }

    fun setBiometricError(error: String) {
        _unlockState.update { it.copy(errorMessage = error) }
    }

    fun getDecryptCipher(): Cipher? {
        return try {
            biometricPasswordManager.getDecryptCipher()
        } catch (_: Exception) {
            null
        }
    }

    /** Whether the fingerprint prompt may open by itself, see [BiometricPasswordManager.mayPromptByItself]. */
    fun mayPromptByItself(): Boolean = biometricPasswordManager.mayPromptByItself()

    // ========== Setup Screen Actions ==========

    fun setupPassword() {
        val password = setupPasswordField.text.toString()

        when {
            password.length < 8 -> {
                _setupState.update { it.copy(errorMessage = "Password must be at least 8 characters") }
            }
            password != setupConfirmField.text.toString() -> {
                _setupState.update { it.copy(errorMessage = "Passwords do not match") }
            }
            else -> {
                // Before the first derivation (setMainPassword's): a lock
                // during either one starts no session
                val generation = SessionKeyManager.getInstance().currentGeneration()
                viewModelScope.launch {
                    _setupState.update { it.copy(isProcessing = true) }

                    val success = withContext(Dispatchers.IO) {
                        secureStorage.setMainPassword(password)
                    }

                    if (success) {
                        withContext(Dispatchers.IO) {
                            secureStorage.verifyPassword(password, generation = generation)
                        }
                        wallet.setSession(isDecoy = false)

                        // Clear passwords from state
                        setupPasswordField.wipe()
                        setupConfirmField.wipe()
                        _setupState.update { it.copy(isProcessing = false) }

                        _events.emit(AuthEvent.SetupComplete)
                    } else {
                        _setupState.update {
                            it.copy(isProcessing = false, errorMessage = "Failed to save password")
                        }
                    }
                }
            }
        }
    }

    override fun onCleared() {
        unlockPasswordField.wipe()
        setupPasswordField.wipe()
        setupConfirmField.wipe()
    }
}
