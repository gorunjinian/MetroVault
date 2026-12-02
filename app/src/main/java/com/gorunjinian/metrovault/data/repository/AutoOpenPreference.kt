package com.gorunjinian.metrovault.data.repository

import android.content.SharedPreferences
import androidx.core.content.edit

/**
 * The two "open the only wallet" settings, one for each vault's sessions.
 *
 * Their entries have the same length once encrypted, and no other setting
 * shares it. Older releases wrote only the one that changed, so two such
 * entries showed that both kinds of session had changed the setting, and so
 * that a decoy vault was in use. Both are now always written together:
 * the file holds neither or both.
 */
internal object AutoOpenPreference {

    const val KEY_MAIN = "auto_open_single_wallet_main"
    const val KEY_DECOY = "auto_open_single_wallet_decoy"

    fun readMain(prefs: SharedPreferences): Boolean = prefs.getBoolean(KEY_MAIN, false)

    fun readDecoy(prefs: SharedPreferences): Boolean = prefs.getBoolean(KEY_DECOY, false)

    fun write(editor: SharedPreferences.Editor, main: Boolean, decoy: Boolean) {
        editor.putBoolean(KEY_MAIN, main)
        editor.putBoolean(KEY_DECOY, decoy)
    }

    /**
     * Completes a pair an older release wrote half of, with the missing
     * setting's current value (an absent setting reads as off, so nothing
     * changes for the user). Writes nothing when the pair is whole or absent.
     */
    fun migrate(prefs: SharedPreferences) {
        if (prefs.contains(KEY_MAIN) == prefs.contains(KEY_DECOY)) return
        val main = readMain(prefs)
        val decoy = readDecoy(prefs)
        prefs.edit(commit = true) { write(this, main, decoy) }
    }
}
