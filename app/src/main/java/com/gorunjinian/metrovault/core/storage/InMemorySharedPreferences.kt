package com.gorunjinian.metrovault.core.storage

import android.content.SharedPreferences

/**
 * A [SharedPreferences] that lives entirely in RAM and never touches disk.
 *
 * Used as the stand-in for the two vaults during a duress session (see [DuressSession]): every
 * wallet the fake session shows or creates is written here and vanishes with [wipe]. `commit()`
 * and `apply()` are both synchronous.
 */
class InMemorySharedPreferences : MapPreferences() {

    private val lock = Any()

    @Volatile
    private var entries: Map<String, Any> = emptyMap()

    override fun entries(): Map<String, Any> = entries

    override fun update(durable: Boolean, change: (Map<String, Any>) -> Map<String, Any>): Boolean {
        synchronized(lock) { entries = change(entries) }
        return true
    }

    /** Drops every entry. */
    fun wipe() {
        synchronized(lock) { entries = emptyMap() }
    }
}
