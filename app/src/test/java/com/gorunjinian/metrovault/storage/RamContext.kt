package com.gorunjinian.metrovault.storage

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.gorunjinian.metrovault.core.storage.InMemorySharedPreferences

/** A Context whose SharedPreferences live in RAM, for building a SecureStorage; it offers nothing else. */
internal class RamContext : ContextWrapper(null) {
    private val prefs = HashMap<String, SharedPreferences>()
    override fun getApplicationContext(): Context = this
    override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
        prefs.getOrPut(name.orEmpty()) { InMemorySharedPreferences() }
}
