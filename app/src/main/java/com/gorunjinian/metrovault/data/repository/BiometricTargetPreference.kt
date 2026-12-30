package com.gorunjinian.metrovault.data.repository

import android.content.SharedPreferences
import com.gorunjinian.metrovault.core.crypto.BiometricPasswordManager.Companion.TARGET_DECOY
import com.gorunjinian.metrovault.core.crypto.BiometricPasswordManager.Companion.TARGET_DURESS
import com.gorunjinian.metrovault.core.crypto.BiometricPasswordManager.Companion.TARGET_MAIN
import com.gorunjinian.metrovault.core.crypto.BiometricPasswordManager.Companion.TARGET_NONE

/**
 * How the biometric target is persisted in the settings: as an Int code since
 * 4.1.0, and by its name before. An imported name is still read, and replaced
 * at the next change.
 */
internal object BiometricTargetPreference {

    const val KEY_CODE = "biometric_target_code"

    /** The string older releases stored. */
    const val KEY_LEGACY = "biometric_target"

    private val codes = mapOf(TARGET_NONE to 0, TARGET_MAIN to 1, TARGET_DECOY to 2, TARGET_DURESS to 3)

    /**
     * The persisted target, [TARGET_NONE] when unset or unrecognized.
     *
     * A name still present was written by an older release after any code
     * ([write] removes it), so it wins.
     */
    fun read(prefs: SharedPreferences): String {
        val legacy = prefs.getString(KEY_LEGACY, null)
        if (legacy != null) return legacy.takeIf { it in codes } ?: TARGET_NONE
        val code = prefs.getInt(KEY_CODE, 0)
        return codes.entries.firstOrNull { it.value == code }?.key ?: TARGET_NONE
    }

    /** Stages [target] on [editor], dropping any string an older release left. */
    fun write(editor: SharedPreferences.Editor, target: String) {
        editor.putInt(KEY_CODE, codes[target] ?: 0).remove(KEY_LEGACY)
    }

    /**
     * Turns biometrics on for [target]: the flag under [enabledKey] and the target in one
     * synchronous commit. A fingerprint setup calls this right after it stores the biometric slot,
     * which is sealed to the target. With `apply()` the write could still be pending when the
     * process dies, after the screen has said the setup worked: unlock then finds a slot for
     * another target than the settings name, turns biometrics off as outdated, and a duress
     * fingerprint fails in plain view.
     *
     * @return whether the write reached storage
     */
    fun commitEnabled(prefs: SharedPreferences, enabledKey: String, target: String): Boolean =
        prefs.edit().putBoolean(enabledKey, true).also { write(it, target) }.commit()
}
