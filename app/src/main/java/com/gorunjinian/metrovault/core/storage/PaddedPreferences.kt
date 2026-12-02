package com.gorunjinian.metrovault.core.storage

import android.content.SharedPreferences

/**
 * A vault file as the rest of [SecureStorage] sees it: the filler entries of
 * [VaultPadding] are left out of [getAll], and every write is followed by
 * [onWrite], which re-pads both files.
 *
 * The editor returns itself from every builder call, so a chain such as
 * `edit().putString(…).commit()` reaches [onWrite] too.
 */
internal class PaddedPreferences(
    private val delegate: SharedPreferences,
    private val onWrite: () -> Unit
) : SharedPreferences by delegate {

    override fun getAll(): MutableMap<String, *> =
        delegate.all.filterKeys { !VaultPadding.isFiller(it) }.toMutableMap()

    override fun edit(): SharedPreferences.Editor = Editor(delegate.edit())

    private inner class Editor(private val inner: SharedPreferences.Editor) : SharedPreferences.Editor {

        override fun putString(key: String?, value: String?) = also { inner.putString(key, value) }

        override fun putStringSet(key: String?, values: MutableSet<String>?) =
            also { inner.putStringSet(key, values) }

        override fun putInt(key: String?, value: Int) = also { inner.putInt(key, value) }

        override fun putLong(key: String?, value: Long) = also { inner.putLong(key, value) }

        override fun putFloat(key: String?, value: Float) = also { inner.putFloat(key, value) }

        override fun putBoolean(key: String?, value: Boolean) = also { inner.putBoolean(key, value) }

        override fun remove(key: String?) = also { inner.remove(key) }

        override fun clear() = also { inner.clear() }

        override fun commit(): Boolean = inner.commit().also { onWrite() }

        override fun apply() {
            inner.apply()
            onWrite()
        }
    }
}
