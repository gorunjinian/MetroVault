package com.gorunjinian.metrovault.core.storage

import android.content.SharedPreferences
import java.util.concurrent.CopyOnWriteArraySet

/**
 * A [SharedPreferences] over an immutable map held in memory. Where the map lives, and whether
 * a change also goes to disk, is up to the subclass: [InMemorySharedPreferences] for a duress
 * session, a section of [AppStorage] for everything else.
 *
 * Semantics follow Android's own implementation: `clear()` applies before the editor's puts and
 * removes, `putString(key, null)` removes, and string sets are copied both ways. A value read as
 * another type than it was stored as gives the default instead of throwing.
 */
abstract class MapPreferences : SharedPreferences {

    private val listeners = CopyOnWriteArraySet<SharedPreferences.OnSharedPreferenceChangeListener>()

    /** The current entries. Never changed in place. */
    protected abstract fun entries(): Map<String, Any>

    /**
     * Replaces the entries with [change] applied to them, as one step.
     *
     * @param durable whether to wait until the change is on disk, as commit() does
     * @return whether the change was made, and with [durable] whether it is on disk
     */
    protected abstract fun update(durable: Boolean, change: (Map<String, Any>) -> Map<String, Any>): Boolean

    override fun getAll(): MutableMap<String, Any> =
        entries().mapValuesTo(HashMap<String, Any>()) { [_, value] -> if (value is Set<*>) HashSet(value) else value }

    override fun getString(key: String?, defValue: String?): String? = entries()[key] as? String ?: defValue

    override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? {
        @Suppress("UNCHECKED_CAST")
        val stored = entries()[key] as? Set<String> ?: return defValues
        return HashSet(stored)
    }

    override fun getInt(key: String?, defValue: Int): Int = entries()[key] as? Int ?: defValue

    override fun getLong(key: String?, defValue: Long): Long = entries()[key] as? Long ?: defValue

    override fun getFloat(key: String?, defValue: Float): Float = entries()[key] as? Float ?: defValue

    override fun getBoolean(key: String?, defValue: Boolean): Boolean = entries()[key] as? Boolean ?: defValue

    override fun contains(key: String?): Boolean = entries().containsKey(key)

    override fun edit(): SharedPreferences.Editor = Editor()

    override fun registerOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?
    ) {
        if (listener != null) listeners.add(listener)
    }

    override fun unregisterOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?
    ) {
        listeners.remove(listener)
    }

    private inner class Editor : SharedPreferences.Editor {
        // Insertion-ordered; a null value marks a removal. Last write per key wins.
        private val pending = LinkedHashMap<String, Any?>()
        private var clearRequested = false

        private fun stage(key: String?, value: Any?): SharedPreferences.Editor {
            if (key != null) pending[key] = value
            return this
        }

        override fun putString(key: String?, value: String?) = stage(key, value)

        override fun putStringSet(key: String?, values: MutableSet<String>?) =
            stage(key, values?.let { HashSet(it) })

        override fun putInt(key: String?, value: Int) = stage(key, value)

        override fun putLong(key: String?, value: Long) = stage(key, value)

        override fun putFloat(key: String?, value: Float) = stage(key, value)

        override fun putBoolean(key: String?, value: Boolean) = stage(key, value)

        override fun remove(key: String?) = stage(key, null)

        override fun clear(): SharedPreferences.Editor {
            clearRequested = true
            return this
        }

        override fun commit(): Boolean = write(durable = true)

        override fun apply() {
            write(durable = false)
        }

        private fun write(durable: Boolean): Boolean {
            val clear = clearRequested
            val changes = LinkedHashMap(pending)
            clearRequested = false
            pending.clear()

            val written = update(durable) { current ->
                val next = if (clear) HashMap() else HashMap(current)
                for ([key, value] in changes) {
                    if (value == null) next.remove(key) else next[key] = value
                }
                next
            }
            if (written) {
                for (listener in listeners) {
                    for (key in changes.keys) listener.onSharedPreferenceChanged(this@MapPreferences, key)
                }
            }
            return written
        }
    }
}
