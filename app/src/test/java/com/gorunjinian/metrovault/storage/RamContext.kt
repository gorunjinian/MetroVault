package com.gorunjinian.metrovault.storage

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.gorunjinian.metrovault.core.storage.InMemorySharedPreferences
import com.gorunjinian.metrovault.core.storage.MapPreferences
import java.io.File

/**
 * A Context whose SharedPreferences live in RAM, for building a SecureStorage. With a [directory]
 * it also has the app's data directories, in there, and writes the preference files as Android
 * does; it offers nothing else.
 */
internal class RamContext(private val directory: File? = null) : ContextWrapper(null) {
    private val prefs = HashMap<String, SharedPreferences>()
    override fun getApplicationContext(): Context = this
    override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs.getOrPut(name.orEmpty()) {
        if (directory == null) InMemorySharedPreferences() else WrittenPreferences(preferenceFile(name.orEmpty()))
    }

    override fun deleteSharedPreferences(name: String?): Boolean {
        prefs.remove(name.orEmpty())
        return directory == null || preferenceFile(name.orEmpty()).run { delete() || !exists() }
    }

    /**
     * A new process that finds the file [name] unreadable: from now until the next call, Android
     * has it as an empty one, whatever happens to the file.
     */
    fun failToLoad(name: String) {
        prefs[name] = WrittenPreferences(preferenceFile(name))
    }

    fun preferenceFile(name: String) = File(directory!!, "shared_prefs/$name.xml")

    override fun getDataDir(): File = directory!!
    override fun getFilesDir(): File = File(directory!!, "files")
    override fun getCacheDir(): File = File(directory!!, "cache")
    override fun getNoBackupFilesDir(): File = File(directory!!, "no_backup")

    /** Writes [file] with every change, but never reads it. */
    private class WrittenPreferences(private val file: File) : MapPreferences() {
        private var entries: Map<String, Any> = emptyMap()

        override fun entries() = entries

        override fun update(durable: Boolean, change: (Map<String, Any>) -> Map<String, Any>): Boolean {
            entries = change(entries)
            file.parentFile!!.mkdirs()
            file.writeText(PREFERENCE_XML_HEADER + if (entries.isEmpty()) "<map />\n" else entries.entries.joinToString("", "<map>\n", "</map>\n") { [name, value] ->
                when (value) {
                    is String -> "    <string name=\"$name\">$value</string>\n"
                    is Int -> "    <int name=\"$name\" value=\"$value\" />\n"
                    is Long -> "    <long name=\"$name\" value=\"$value\" />\n"
                    else -> throw UnsupportedOperationException("No plain file holds this")
                }
            })
            return true
        }
    }

    companion object {
        const val PREFERENCE_XML_HEADER = "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n"
    }
}
