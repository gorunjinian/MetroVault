@file:Suppress("DEPRECATION")

package com.gorunjinian.metrovault.data.repository

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Stable
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import androidx.core.content.edit
import com.gorunjinian.metrovault.core.crypto.BiometricPasswordManager
import com.gorunjinian.metrovault.data.model.QuickShortcut

/**
 * Repository for user preferences.
 * Marked as @Stable for Compose: identity doesn't change, prevents unnecessary recomposition.
 * 
 * Note: EncryptedSharedPreferences is deprecated but still functional.
 * Migration to DataStore + Tink is planned for a future release.
 */
@Stable
class UserPreferencesRepository(context: Context) {

    private val masterKey = MasterKey.Builder(context)
        .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
        .build()

    private val prefs: SharedPreferences = EncryptedSharedPreferences.create(
        context,
        PREFS_NAME,
        masterKey,
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )

    // Every preference flow registers its re-reader here so [reload] can
    // refresh all of them without the class having to list its defaults twice.
    private val readers = mutableListOf<() -> Unit>()

    private fun <T> preference(read: SharedPreferences.() -> T): MutableStateFlow<T> {
        val flow = MutableStateFlow(prefs.read())
        readers += { flow.value = prefs.read() }
        return flow
    }

    private val _themeMode = preference { getString(KEY_THEME_MODE, THEME_SYSTEM) ?: THEME_SYSTEM }
    val themeMode: StateFlow<String> = _themeMode.asStateFlow()

    private val _biometricsEnabled = preference { getBoolean(KEY_BIOMETRICS_ENABLED, false) }
    val biometricsEnabled: StateFlow<Boolean> = _biometricsEnabled.asStateFlow()

    private val _autoOpenSingleWalletMain = preference { AutoOpenPreference.readMain(this) }
    val autoOpenSingleWalletMain: StateFlow<Boolean> = _autoOpenSingleWalletMain.asStateFlow()

    private val _autoOpenSingleWalletDecoy = preference { AutoOpenPreference.readDecoy(this) }
    val autoOpenSingleWalletDecoy: StateFlow<Boolean> = _autoOpenSingleWalletDecoy.asStateFlow()

    private val _biometricTarget = preference { BiometricTargetPreference.read(this) }
    val biometricTarget: StateFlow<String> = _biometricTarget.asStateFlow()

    init {
        // Older releases stored the target as a string whose encrypted length gave it away
        BiometricTargetPreference.migrate(prefs)
        // and wrote the two auto-open settings separately
        AutoOpenPreference.migrate(prefs)
    }

    private val _wipeOnFailedAttempts = preference { getBoolean(KEY_WIPE_ON_FAILED_ATTEMPTS, false) }
    val wipeOnFailedAttempts: StateFlow<Boolean> = _wipeOnFailedAttempts.asStateFlow()

    private val _autoExpandSingleWallet = preference { getBoolean(KEY_AUTO_EXPAND_SINGLE_WALLET, false) }
    val autoExpandSingleWallet: StateFlow<Boolean> = _autoExpandSingleWallet.asStateFlow()

    private val _quickShortcuts = preference {
        QuickShortcut.fromStorageString(getString(KEY_QUICK_SHORTCUTS, null))
    }
    val quickShortcuts: StateFlow<List<QuickShortcut>> = _quickShortcuts.asStateFlow()

    private val _differentAccountsEnabled = preference { getBoolean(KEY_DIFFERENT_ACCOUNTS_ENABLED, true) }
    val differentAccountsEnabled: StateFlow<Boolean> = _differentAccountsEnabled.asStateFlow()

    private val _bip85Enabled = preference { getBoolean(KEY_BIP85_ENABLED, true) }
    val bip85Enabled: StateFlow<Boolean> = _bip85Enabled.asStateFlow()

    private val _customUnlockTitle = preference { getBoolean(KEY_CUSTOM_UNLOCK_TITLE, false) }
    val customUnlockTitle: StateFlow<Boolean> = _customUnlockTitle.asStateFlow()

    private val _blackThemeEnabled = preference { getBoolean(KEY_BLACK_THEME_ENABLED, false) }
    val blackThemeEnabled: StateFlow<Boolean> = _blackThemeEnabled.asStateFlow()

    private val _tapToCopyEnabled = preference { getBoolean(KEY_TAP_TO_COPY_ENABLED, false) }
    val tapToCopyEnabled: StateFlow<Boolean> = _tapToCopyEnabled.asStateFlow()

    /**
     * Whether the unlock screen opens the fingerprint prompt by itself instead of waiting for the
     * fingerprint button. Off by default: fingerprint opens only one vault, so the user normally
     * chooses between it and the password field. Never honoured for the duress target.
     */
    private val _biometricAutoPrompt = preference { getBoolean(KEY_BIOMETRIC_AUTO_PROMPT, false) }
    val biometricAutoPrompt: StateFlow<Boolean> = _biometricAutoPrompt.asStateFlow()

    /**
     * Whether BIP-352 silent-payment UI is exposed on regular (non-SP-flagged) wallets.
     *
     * Off by default: a missing key on first read after upgrade behaves as if the user explicitly
     * disabled the feature. Dedicated SP-flagged wallets ignore this flag and always show their SP
     * features — the toggle only gates the discovery surface for regular wallets.
     */
    private val _silentPaymentsEnabled = preference { getBoolean(KEY_SILENT_PAYMENTS_ENABLED, false) }
    val silentPaymentsEnabled: StateFlow<Boolean> = _silentPaymentsEnabled.asStateFlow()

    /**
     * Whether PSBTs may also be opened from and saved to files. Off by default, so QR codes stay
     * the only way in or out until the user decides otherwise.
     *
     * Ask this only before opening the file picker, never to decide whether a PSBT already waiting
     * for an unlock is shown. A duress unlock resets every setting, so the PSBT would go missing in
     * that session alone and give it away.
     */
    private val _psbtFilesEnabled = preference { getBoolean(KEY_PSBT_FILES_ENABLED, false) }
    val psbtFilesEnabled: StateFlow<Boolean> = _psbtFilesEnabled.asStateFlow()

    /**
     * Whether the one-time "multisig now requires verification" explainer has been shown. Used to
     * surface a single dialog to users whose previously-imported multisig wallets became unverified
     * after the registration feature shipped.
     */
    private val _multisigVerificationExplainerShown = preference { getBoolean(KEY_MULTISIG_VERIFICATION_EXPLAINER_SHOWN, false) }
    val multisigVerificationExplainerShown: StateFlow<Boolean> = _multisigVerificationExplainerShown.asStateFlow()

    /**
     * Re-reads every preference from storage, discarding in-memory state.
     *
     * Called after a security wipe: the backing file has been cleared through
     * the shared SharedPreferences instance, but the StateFlows above still
     * hold the pre-wipe values (biometrics enabled, wipe-on-failed-login, ...)
     * and must not outlive the data they described.
     */
    fun reload() {
        readers.forEach { it() }
    }

    fun setThemeMode(mode: String) {
        if (mode in listOf(THEME_LIGHT, THEME_DARK, THEME_SYSTEM)) {
            prefs.edit { putString(KEY_THEME_MODE, mode) }
            _themeMode.value = mode
        }
    }

    fun setBiometricsEnabled(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_BIOMETRICS_ENABLED, enabled) }
        _biometricsEnabled.value = enabled
    }

    fun setBiometricTarget(target: String) {
        if (target in listOf(BIOMETRIC_TARGET_MAIN, BIOMETRIC_TARGET_DECOY, BIOMETRIC_TARGET_DURESS, BIOMETRIC_TARGET_NONE)) {
            prefs.edit { BiometricTargetPreference.write(this, target) }
            _biometricTarget.value = target
        }
    }

    /**
     * Turns biometrics on for [target] once its slot is stored, both settings in one synchronous
     * write (see [BiometricTargetPreference.commitEnabled]). Blocks on storage: call it off the
     * main thread, right after the slot.
     *
     * @return whether the settings were written
     */
    fun enableBiometrics(target: String): Boolean {
        if (target !in listOf(BIOMETRIC_TARGET_MAIN, BIOMETRIC_TARGET_DECOY, BIOMETRIC_TARGET_DURESS)) return false
        if (!BiometricTargetPreference.commitEnabled(prefs, KEY_BIOMETRICS_ENABLED, target)) return false
        _biometricsEnabled.value = true
        _biometricTarget.value = target
        return true
    }

    fun setAutoOpenSingleWalletMain(enabled: Boolean) =
        setAutoOpenSingleWallet(main = enabled, decoy = _autoOpenSingleWalletDecoy.value)

    fun setAutoOpenSingleWalletDecoy(enabled: Boolean) =
        setAutoOpenSingleWallet(main = _autoOpenSingleWalletMain.value, decoy = enabled)

    // Both settings in one write, whichever changed (see AutoOpenPreference)
    private fun setAutoOpenSingleWallet(main: Boolean, decoy: Boolean) {
        prefs.edit { AutoOpenPreference.write(this, main, decoy) }
        _autoOpenSingleWalletMain.value = main
        _autoOpenSingleWalletDecoy.value = decoy
    }

    fun setWipeOnFailedAttempts(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_WIPE_ON_FAILED_ATTEMPTS, enabled) }
        _wipeOnFailedAttempts.value = enabled
    }

    fun setAutoExpandSingleWallet(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_AUTO_EXPAND_SINGLE_WALLET, enabled) }
        _autoExpandSingleWallet.value = enabled
    }

    fun setDifferentAccountsEnabled(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_DIFFERENT_ACCOUNTS_ENABLED, enabled) }
        _differentAccountsEnabled.value = enabled
    }

    /**
     * Sets the quick shortcuts for the expanded wallet card.
     * Must be exactly 3 shortcuts.
     */
    fun setQuickShortcuts(shortcuts: List<QuickShortcut>) {
        if (shortcuts.size != 3) return
        prefs.edit { putString(KEY_QUICK_SHORTCUTS, QuickShortcut.toStorageString(shortcuts)) }
        _quickShortcuts.value = shortcuts
    }

    /**
     * Enable or disable BIP-85 derivation feature.
     * When disabled, auto-replaces BIP85 quick shortcut if assigned.
     */
    fun setBip85Enabled(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_BIP85_ENABLED, enabled) }
        _bip85Enabled.value = enabled
        
        if (!enabled) {
            // Auto-replace BIP85 shortcut if assigned
            val current = _quickShortcuts.value
            if (QuickShortcut.BIP85 in current) {
                val available = QuickShortcut.entries.filter { 
                    it != QuickShortcut.BIP85 && it !in current 
                }
                if (available.isNotEmpty()) {
                    val replacement = available.first()
                    val newList = current.map { 
                        if (it == QuickShortcut.BIP85) replacement else it 
                    }
                    setQuickShortcuts(newList)
                }
            }
        }
    }

    fun setCustomUnlockTitle(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_CUSTOM_UNLOCK_TITLE, enabled) }
        _customUnlockTitle.value = enabled
    }

    fun setBlackThemeEnabled(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_BLACK_THEME_ENABLED, enabled) }
        _blackThemeEnabled.value = enabled
    }

    fun setTapToCopyEnabled(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_TAP_TO_COPY_ENABLED, enabled) }
        _tapToCopyEnabled.value = enabled
    }

    fun setBiometricAutoPrompt(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_BIOMETRIC_AUTO_PROMPT, enabled) }
        _biometricAutoPrompt.value = enabled
    }

    fun setSilentPaymentsEnabled(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_SILENT_PAYMENTS_ENABLED, enabled) }
        _silentPaymentsEnabled.value = enabled
    }

    fun setPsbtFilesEnabled(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_PSBT_FILES_ENABLED, enabled) }
        _psbtFilesEnabled.value = enabled
    }

    fun setMultisigVerificationExplainerShown(shown: Boolean) {
        prefs.edit { putBoolean(KEY_MULTISIG_VERIFICATION_EXPLAINER_SHOWN, shown) }
        _multisigVerificationExplainerShown.value = shown
    }

    companion object {
        /** EncryptedSharedPreferences file name; the security wipe clears it by name. */
        internal const val PREFS_NAME = "metrovault_settings"
        private const val KEY_THEME_MODE = "theme_mode"
        private const val KEY_BIOMETRICS_ENABLED = "biometrics_enabled"
        private const val KEY_WIPE_ON_FAILED_ATTEMPTS = "wipe_on_failed_attempts"
        private const val KEY_AUTO_EXPAND_SINGLE_WALLET = "auto_expand_single_wallet"
        private const val KEY_QUICK_SHORTCUTS = "quick_shortcuts"
        private const val KEY_DIFFERENT_ACCOUNTS_ENABLED = "different_accounts_enabled"
        private const val KEY_BIP85_ENABLED = "bip85_enabled"
        private const val KEY_CUSTOM_UNLOCK_TITLE = "custom_unlock_title"
        private const val KEY_BLACK_THEME_ENABLED = "black_theme_enabled"
        private const val KEY_TAP_TO_COPY_ENABLED = "tap_to_copy_enabled"
        private const val KEY_BIOMETRIC_AUTO_PROMPT = "biometric_auto_prompt"
        private const val KEY_SILENT_PAYMENTS_ENABLED = "silent_payments_enabled"
        private const val KEY_PSBT_FILES_ENABLED = "psbt_files_enabled"
        private const val KEY_MULTISIG_VERIFICATION_EXPLAINER_SHOWN = "multisig_verification_explainer_shown"
        const val THEME_LIGHT = "light"
        const val THEME_DARK = "dark"
        const val THEME_SYSTEM = "system"
        // What a successful fingerprint does on the unlock screen: open a vault,
        // or (duress) destroy everything and open the fake session.
        const val BIOMETRIC_TARGET_MAIN = BiometricPasswordManager.TARGET_MAIN
        const val BIOMETRIC_TARGET_DECOY = BiometricPasswordManager.TARGET_DECOY
        const val BIOMETRIC_TARGET_DURESS = BiometricPasswordManager.TARGET_DURESS
        const val BIOMETRIC_TARGET_NONE = BiometricPasswordManager.TARGET_NONE
    }
}
