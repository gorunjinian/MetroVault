package com.gorunjinian.metrovault.storage

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.gorunjinian.metrovault.core.storage.InMemorySharedPreferences
import java.io.File

/**
 * A Context whose SharedPreferences live in RAM, for building a SecureStorage. With a [directory]
 * it also has the app's data directories, in there; it offers nothing else.
 */
internal class RamContext(private val directory: File? = null) : ContextWrapper(null) {
    private val prefs = HashMap<String, SharedPreferences>()
    override fun getApplicationContext(): Context = this
    override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
        prefs.getOrPut(name.orEmpty()) { InMemorySharedPreferences() }

    override fun deleteSharedPreferences(name: String?): Boolean {
        prefs.remove(name.orEmpty())
        return true
    }

    override fun getDataDir(): File = directory!!
    override fun getFilesDir(): File = File(directory!!, "files")
    override fun getCacheDir(): File = File(directory!!, "cache")
    override fun getNoBackupFilesDir(): File = File(directory!!, "no_backup")
}
