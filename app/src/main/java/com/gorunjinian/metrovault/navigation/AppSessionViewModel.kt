package com.gorunjinian.metrovault.navigation

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.gorunjinian.metrovault.core.crypto.SessionKeyManager
import com.gorunjinian.metrovault.core.logging.AppLog
import com.gorunjinian.metrovault.core.storage.SecureStorage
import com.gorunjinian.metrovault.data.model.WalletMetadata
import com.gorunjinian.metrovault.domain.Wallet
import com.gorunjinian.metrovault.domain.service.file.PsbtFileTransfers
import com.gorunjinian.metrovault.domain.service.file.PsbtFileTransfers.ImportState
import com.gorunjinian.metrovault.navigation.AppSessionViewModel.NavigationEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * App-level session orchestration: the post-unlock auto-open use case and what
 * follows the end of a session.
 *
 * Post-unlock decisions are emitted as [NavigationEvent]s; AppNavigation collects
 * them and drives the NavController. Running the wallet load in [viewModelScope]
 * keeps it alive across recomposition and configuration changes, so no screen
 * disposal can cancel it mid-flight.
 */
class AppSessionViewModel(application: Application) : AndroidViewModel(application) {

    private val wallet: Wallet by lazy { Wallet.getInstance(application.applicationContext) }
    private val secureStorage: SecureStorage by lazy { SecureStorage(application.applicationContext) }
    private val sessionKeyManager = SessionKeyManager.getInstance()

    sealed interface NavigationEvent {
        /** Normal unlock: land on Home, clearing the unlock screen. */
        data object ToHome : NavigationEvent

        /** Auto-open unlock: Home then WalletDetails, so back returns to Home. */
        data object ToHomeThenWalletDetails : NavigationEvent

        /** A PSBT picked before the unlock is waiting: Home, then that PSBT, so back returns to Home. */
        data object ToHomeThenPsbt : NavigationEvent

        /** The file picked before the unlock gave no PSBT, for [reason]; the unlock goes on. */
        data class FileNotOpened(val reason: ImportState) : NavigationEvent
    }

    private val _navigationEvents = Channel<NavigationEvent>(Channel.BUFFERED)
    val navigationEvents = _navigationEvents.receiveAsFlow()

    /**
     * Whether a session is open. It turns false the moment one ends, inside
     * MainActivity.onPause among other places; AppNavigation's session gate reads it.
     */
    val isSessionActive: StateFlow<Boolean> = sessionKeyManager.isSessionActive

    // Guard against re-entry while a wallet load is in flight
    private var isProcessingAutoOpen = false

    /**
     * Where the app goes while no session is open: Unlock, or setup when no main
     * password exists any more (a duress session has just ended, and the app is a
     * fresh install now). AppNavigation asks whenever a session ends, a lock from
     * inside the app included, and whenever its session gate closes, in whatever
     * lifecycle state the app is in; any screen that needs a session has already
     * left the composition by then.
     */
    suspend fun routeAfterSessionEnd(): String {
        AppLog.d(TAG) { "No session - choosing between unlock and setup" }
        // Wipe stateless wallet on session lock
        wallet.wipeStatelessWallet()
        val provisioned = withContext(Dispatchers.IO) {
            if (secureStorage.hasMainPassword()) {
                true
            } else {
                // A duress session just ended. Anything it wrote to
                // disk (settings, biometric material) must not leak
                // into the vault about to be set up.
                secureStorage.wipeResidueIfUnprovisioned()
                false
            }
        }
        return if (provisioned) Screen.Unlock.route else Screen.SetupPassword.route
    }

    /**
     * Post-unlock: a PSBT picked from a file comes first, since it's what the
     * user unlocked for. Otherwise, with auto-open requested and exactly one
     * wallet that needs no passphrase entered, load it before navigating so
     * WalletDetails opens ready; else go to Home.
     *
     * Asks nothing about which password was used: the PSBT must come up the
     * same way whichever it was (see [PsbtFileTransfers]).
     */
    fun onUnlockSuccess(autoOpenRequested: Boolean, psbtFiles: PsbtFileTransfers) {
        if (isProcessingAutoOpen) {
            AppLog.d(TAG) { "Already processing auto-open, skipping" }
            return
        }
        isProcessingAutoOpen = true
        // Said on the unlock screen, and over once past it: a later lock must not bring it back
        psbtFiles.forgetSaveResult()
        viewModelScope.launch {
            try {
                val fileEvent = eventForPickedFile(psbtFiles) { isSessionActive.value }
                if (fileEvent != null) {
                    _navigationEvents.send(fileEvent)
                    if (fileEvent !is NavigationEvent.FileNotOpened) return@launch
                }
                if (autoOpenRequested) {
                    val wallets = wallet.wallets.value
                    AppLog.d(TAG) { "Checking wallets: size=${wallets.size}" }
                    if (wallets.size == 1) {
                        val only = wallets.first()
                        val loaded = withContext(Dispatchers.IO) {
                            // One that needs its passphrase is left on Home, where opening it asks
                            !needsPassphrase(only) && wallet.openWallet(only.id, showLoading = false)
                        }
                        AppLog.d(TAG) { "Wallet loaded: $loaded" }
                        if (loaded) {
                            _navigationEvents.send(NavigationEvent.ToHomeThenWalletDetails)
                            return@launch
                        }
                    }
                }
                _navigationEvents.send(NavigationEvent.ToHome)
            } finally {
                isProcessingAutoOpen = false
            }
        }
    }

    /** Whether [metadata]'s wallet needs a passphrase entered before it opens. */
    private suspend fun needsPassphrase(metadata: WalletMetadata): Boolean =
        if (metadata.isMultisig) {
            wallet.getKeysNeedingPassphrase(metadata.id).isNotEmpty()
        } else {
            wallet.needsPassphraseInput(metadata.id)
        }

    /** Wipe loaded wallet keys from memory when returning to Home (security). */
    fun onHomeOpened() {
        wallet.unloadAllWalletKeys()
    }

    private companion object {
        private const val TAG = "AppSessionViewModel"
    }
}

/**
 * What a file picked before the unlock changes about where the unlock leads, once the file is read;
 * null for nothing. After [NavigationEvent.FileNotOpened] the unlock goes on as usual, after any
 * other event it is done.
 */
internal suspend fun eventForPickedFile(
    files: PsbtFileTransfers,
    isSessionActive: () -> Boolean
): NavigationEvent? {
    val outcome = files.awaitImport()
    return when {
        // Locked while the file was being read. The session gate answers Home with a new Unlock
        // screen; the old one would go on showing that it's authenticating. A PSBT that is still
        // there (the lock was a rotation) waits for the next unlock.
        !isSessionActive() -> NavigationEvent.ToHome
        outcome == ImportState.Waiting -> NavigationEvent.ToHomeThenPsbt
        outcome == ImportState.None -> null
        else -> {
            // Told here even if the unlock screen has shown it: it may have come while the password
            // was being checked, and Home opening instead of a PSBT needs a reason
            files.dropImport()
            NavigationEvent.FileNotOpened(outcome)
        }
    }
}
