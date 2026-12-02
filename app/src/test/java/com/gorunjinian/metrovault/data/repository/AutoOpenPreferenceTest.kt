package com.gorunjinian.metrovault.data.repository

import com.gorunjinian.metrovault.core.storage.InMemorySharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoOpenPreferenceTest {

    private fun prefs(vararg entries: Pair<String, Boolean>) = InMemorySharedPreferences().apply {
        val editor = edit()
        entries.forEach { (key, value) -> editor.putBoolean(key, value) }
        editor.commit()
    }

    @Test
    fun `a change writes both settings`() {
        val prefs = prefs()
        prefs.edit().also { AutoOpenPreference.write(it, main = false, decoy = true) }.commit()
        assertEquals(setOf(AutoOpenPreference.KEY_MAIN, AutoOpenPreference.KEY_DECOY), prefs.all.keys)
        assertFalse(AutoOpenPreference.readMain(prefs))
        assertTrue(AutoOpenPreference.readDecoy(prefs))
    }

    @Test
    fun `unset settings read as off`() {
        val prefs = prefs()
        assertFalse(AutoOpenPreference.readMain(prefs))
        assertFalse(AutoOpenPreference.readDecoy(prefs))
    }

    @Test
    fun `migration completes a half pair without changing either setting`() {
        for ((key, value) in listOf(
            AutoOpenPreference.KEY_MAIN to true,
            AutoOpenPreference.KEY_MAIN to false,
            AutoOpenPreference.KEY_DECOY to true
        )) {
            val prefs = prefs(key to value)
            val main = AutoOpenPreference.readMain(prefs)
            val decoy = AutoOpenPreference.readDecoy(prefs)

            AutoOpenPreference.migrate(prefs)

            assertEquals(setOf(AutoOpenPreference.KEY_MAIN, AutoOpenPreference.KEY_DECOY), prefs.all.keys)
            assertEquals(main, AutoOpenPreference.readMain(prefs))
            assertEquals(decoy, AutoOpenPreference.readDecoy(prefs))
        }
    }

    @Test
    fun `migration leaves a whole or absent pair alone`() {
        val empty = prefs()
        AutoOpenPreference.migrate(empty)
        assertTrue(empty.all.isEmpty())

        val whole = prefs(AutoOpenPreference.KEY_MAIN to true, AutoOpenPreference.KEY_DECOY to false)
        AutoOpenPreference.migrate(whole)
        assertEquals(mapOf(AutoOpenPreference.KEY_MAIN to true, AutoOpenPreference.KEY_DECOY to false), whole.all)
    }
}
