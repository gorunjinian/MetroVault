package com.gorunjinian.metrovault.data.repository

import android.content.SharedPreferences
import androidx.core.content.edit
import com.gorunjinian.metrovault.core.crypto.BiometricPasswordManager.Companion.TARGET_DECOY
import com.gorunjinian.metrovault.core.crypto.BiometricPasswordManager.Companion.TARGET_DURESS
import com.gorunjinian.metrovault.core.crypto.BiometricPasswordManager.Companion.TARGET_MAIN
import com.gorunjinian.metrovault.core.crypto.BiometricPasswordManager.Companion.TARGET_NONE

/**
 * How the biometric target is persisted in the encrypted settings file.
 *
 * Older releases stored the target name itself. EncryptedSharedPreferences
 * hides a value but not its length, so "decoy" and "duress" encrypted to a
 * longer entry than "main" and "none". That was enough to tell from the file
 * that a decoy or duress setup exists. The target is now an Int code, whose
 * encrypted entry is the same size for every target.
 */
internal object BiometricTargetPreference {

    const val KEY_CODE = "biometric_target_code"

    /** The string older releases stored. */
    const val KEY_LEGACY = "biometric_target"

    private val codes = mapOf(TARGET_NONE to 0, TARGET_MAIN to 1, TARGET_DECOY to 2, TARGET_DURESS to 3)

    /**
     * The persisted target, [TARGET_NONE] when unset or unrecognized.
     *
     * A string still present was written by an older release after any code
     * (only [migrate] removes it, and it writes the code in the same commit),
     * so it wins.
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

    /**
     * Replaces an older release's string with the code for the same target, in
     * one commit. Writes nothing when there is no string, so a fresh install
     * stays empty.
     *
     * @return true if it wrote
     */
    fun migrate(prefs: SharedPreferences): Boolean {
        if (!prefs.contains(KEY_LEGACY)) return false
        val target = read(prefs)
        prefs.edit(commit = true) { write(this, target) }
        return true
    }
}
