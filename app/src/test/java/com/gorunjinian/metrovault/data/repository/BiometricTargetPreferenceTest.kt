package com.gorunjinian.metrovault.data.repository

import android.content.SharedPreferences
import com.gorunjinian.metrovault.core.crypto.BiometricPasswordManager.Companion.ALL_TARGETS
import com.gorunjinian.metrovault.core.crypto.BiometricPasswordManager.Companion.TARGET_MAIN
import com.gorunjinian.metrovault.core.crypto.BiometricPasswordManager.Companion.TARGET_NONE
import com.gorunjinian.metrovault.core.storage.InMemorySharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BiometricTargetPreferenceTest {

    private val everyTarget = ALL_TARGETS + TARGET_NONE

    private fun olderFile(target: String) = InMemorySharedPreferences().apply {
        edit().putString(BiometricTargetPreference.KEY_LEGACY, target).commit()
    }

    @Test
    fun `a fresh file reads none and stays empty`() {
        val prefs = InMemorySharedPreferences()
        assertEquals(TARGET_NONE, BiometricTargetPreference.read(prefs))
        assertFalse(BiometricTargetPreference.migrate(prefs))
        assertTrue(prefs.all.isEmpty())
    }

    @Test
    fun `an older release's target is kept through the migration`() {
        for (target in everyTarget) {
            val prefs = olderFile(target)
            assertEquals(target, BiometricTargetPreference.read(prefs))

            assertTrue(BiometricTargetPreference.migrate(prefs))
            assertEquals(setOf(BiometricTargetPreference.KEY_CODE), prefs.all.keys)
            assertEquals(target, BiometricTargetPreference.read(prefs))
            assertFalse(BiometricTargetPreference.migrate(prefs))
        }
    }

    @Test
    fun `every target is stored as an Int`() {
        // Same type, so the same encrypted size: nothing in the file tells them apart
        for (target in everyTarget) {
            val prefs = InMemorySharedPreferences()
            prefs.edit().also { BiometricTargetPreference.write(it, target) }.commit()
            assertTrue(prefs.all.getValue(BiometricTargetPreference.KEY_CODE) is Int)
            assertEquals(target, BiometricTargetPreference.read(prefs))
        }
    }

    @Test
    fun `codes are distinct`() {
        val codes = everyTarget.map { target ->
            val prefs = InMemorySharedPreferences()
            prefs.edit().also { BiometricTargetPreference.write(it, target) }.commit()
            prefs.getInt(BiometricTargetPreference.KEY_CODE, -1)
        }
        assertEquals(everyTarget.size, codes.toSet().size)
    }

    @Test
    fun `unrecognized values read as none`() {
        assertEquals(TARGET_NONE, BiometricTargetPreference.read(olderFile("other")))
        val prefs = InMemorySharedPreferences()
        prefs.edit().putInt(BiometricTargetPreference.KEY_CODE, 42).commit()
        assertEquals(TARGET_NONE, BiometricTargetPreference.read(prefs))
    }

    @Test
    fun `a string written after the code wins`() {
        // An older release (after a downgrade) set the target again
        val prefs = InMemorySharedPreferences()
        prefs.edit().also { BiometricTargetPreference.write(it, "decoy") }.commit()
        prefs.edit().putString(BiometricTargetPreference.KEY_LEGACY, TARGET_MAIN).commit()

        assertEquals(TARGET_MAIN, BiometricTargetPreference.read(prefs))
        BiometricTargetPreference.migrate(prefs)
        assertEquals(TARGET_MAIN, BiometricTargetPreference.read(prefs))
    }

    @Test
    fun `writing drops the older string`() {
        val prefs = olderFile("duress")
        prefs.edit().also { BiometricTargetPreference.write(it, TARGET_NONE) }.commit()
        assertEquals(setOf(BiometricTargetPreference.KEY_CODE), prefs.all.keys)
        assertEquals(TARGET_NONE, BiometricTargetPreference.read(prefs))
    }

    @Test
    fun `enabling commits the flag and the target together`() {
        // An interrupted fingerprint setup must not leave the stored slot and these settings
        // naming different targets, so the write is one synchronous commit, never apply()
        for (target in ALL_TARGETS) {
            val prefs = WriteCountingPreferences(olderFile(TARGET_MAIN))
            assertTrue(BiometricTargetPreference.commitEnabled(prefs, "biometrics_enabled", target))

            assertEquals(1, prefs.commits)
            assertEquals(0, prefs.applies)
            assertTrue(prefs.getBoolean("biometrics_enabled", false))
            assertEquals(target, BiometricTargetPreference.read(prefs))
            assertFalse(prefs.contains(BiometricTargetPreference.KEY_LEGACY))
        }
    }

    /** Counts how edits reach [inner]: by commit() or by apply(). */
    private class WriteCountingPreferences(
        private val inner: InMemorySharedPreferences
    ) : SharedPreferences by inner {
        var commits = 0
        var applies = 0

        override fun edit(): SharedPreferences.Editor = CountingEditor(inner.edit())

        private inner class CountingEditor(private val staged: SharedPreferences.Editor) : SharedPreferences.Editor by staged {
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor {
                staged.putBoolean(key, value)
                return this
            }

            override fun putInt(key: String?, value: Int): SharedPreferences.Editor {
                staged.putInt(key, value)
                return this
            }

            override fun remove(key: String?): SharedPreferences.Editor {
                staged.remove(key)
                return this
            }

            override fun commit(): Boolean {
                commits++
                return staged.commit()
            }

            override fun apply() {
                applies++
                staged.apply()
            }
        }
    }
}
