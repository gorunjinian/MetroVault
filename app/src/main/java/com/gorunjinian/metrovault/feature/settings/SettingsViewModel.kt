package com.gorunjinian.metrovault.feature.settings

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.gorunjinian.metrovault.core.crypto.BiometricPasswordManager
import com.gorunjinian.metrovault.core.logging.AppLog
import com.gorunjinian.metrovault.core.storage.SecureStorage
import com.gorunjinian.metrovault.core.storage.StorageUnavailableException
import com.gorunjinian.metrovault.data.repository.UserPreferencesRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Opens the storage and builds the app-wide [UserPreferencesRepository] off the
 * main thread. MainActivity keeps the splash screen up until it exists, which
 * makes this the one place guaranteed to run before any screen composes - so
 * the import of an older release's data and the startup safety net run here as
 * well. If the storage can't be opened, [storageProblem] says why and no other
 * screen is shown until [openStorage] succeeds.
 */
@Suppress("PrivatePropertyName", "PropertyName")
class SettingsViewModel(application: Application) : AndroidViewModel(application) {

    private val _UserPreferencesRepository = MutableStateFlow<UserPreferencesRepository?>(null)
    val UserPreferencesRepository: StateFlow<UserPreferencesRepository?> = _UserPreferencesRepository.asStateFlow()

    private val _storageProblem = MutableStateFlow<StorageUnavailableException.Problem?>(null)

    /** Why the storage couldn't be opened, or null while that isn't so. */
    val storageProblem: StateFlow<StorageUnavailableException.Problem?> = _storageProblem.asStateFlow()

    private val _isOpening = MutableStateFlow(false)
    val isOpening: StateFlow<Boolean> = _isOpening.asStateFlow()

    init {
        openStorage()
    }

    /** Opens the storage, at startup and again whenever the user asks to retry. */
    fun openStorage() {
        if (_isOpening.value || _UserPreferencesRepository.value != null) return
        _isOpening.value = true
        viewModelScope.launch {
            try {
                _UserPreferencesRepository.value = withContext(Dispatchers.IO) { loadPreferences() }
                _storageProblem.value = null
            } catch (e: StorageUnavailableException) {
                AppLog.e(TAG, e) { "Storage can't be opened: ${e.problem}" }
                _storageProblem.value = e.problem
            } finally {
                _isOpening.value = false
            }
        }
    }

    private fun loadPreferences(): UserPreferencesRepository {
        // Safety net: an unprovisioned app with leftover data on disk
        // (a wipe cut short by a process kill) is wiped before the
        // repository below reads the store, so no reload is needed.
        SecureStorage(getApplication()).wipeResidueIfUnprovisioned()
        val preferences = UserPreferencesRepository(getApplication())
        migrateBiometricSlot(preferences.biometricTarget.value)
        return preferences
    }

    /**
     * Moves a fingerprint setup made by an older release to neutral storage
     * names. Here, before any screen reads it. A failure only means the old
     * names stay for now: the slot keeps working under either, and the next
     * launch tries again.
     */
    private fun migrateBiometricSlot(target: String) {
        try {
            BiometricPasswordManager(getApplication()).migrateLegacySlot(target)
        } catch (e: Exception) {
            AppLog.e(TAG, e) { "Biometric slot migration failed: ${e.message}" }
        }
    }

    private companion object {
        const val TAG = "SettingsViewModel"
    }
}
