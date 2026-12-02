package com.gorunjinian.metrovault.crypto

import com.gorunjinian.metrovault.core.crypto.BiometricPasswordManager.Companion.ALL_TARGETS
import com.gorunjinian.metrovault.core.crypto.BiometricPasswordManager.Companion.TARGET_DECOY
import com.gorunjinian.metrovault.core.crypto.BiometricPasswordManager.Companion.TARGET_DURESS
import com.gorunjinian.metrovault.core.crypto.BiometricPasswordManager.Companion.TARGET_MAIN
import com.gorunjinian.metrovault.core.crypto.BiometricPasswordManager.Companion.TARGET_NONE
import com.gorunjinian.metrovault.core.crypto.BiometricSlotPayload
import com.gorunjinian.metrovault.core.crypto.BiometricSlotStore
import com.gorunjinian.metrovault.core.crypto.BiometricSlotStore.Slot
import com.gorunjinian.metrovault.core.storage.InMemorySharedPreferences
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BiometricSlotPayloadTest {

    private fun bytes(text: String) = text.toByteArray(Charsets.UTF_8)

    @Test
    fun `every target round-trips with its secret`() {
        for (target in ALL_TARGETS) {
            val payload = BiometricSlotPayload.encode(target, bytes("correct horse battery"))!!
            val opened = BiometricSlotPayload.decode(payload)!!
            assertEquals(target, opened.target)
            assertArrayEquals(bytes("correct horse battery"), opened.secret)
        }
    }

    @Test
    fun `a non-ASCII password round-trips byte for byte`() {
        val secret = bytes("pässwörd 密码 🔑")
        val opened = BiometricSlotPayload.decode(BiometricSlotPayload.encode(TARGET_MAIN, secret)!!)!!
        assertArrayEquals(secret, opened.secret)
    }

    @Test
    fun `the duress token is the same size as an ordinary password`() {
        // The token is Base64 of 32 random bytes: 44 characters
        val token = bytes("A".repeat(44))
        val sizes = listOf(
            BiometricSlotPayload.encode(TARGET_DURESS, token)!!.size,
            BiometricSlotPayload.encode(TARGET_MAIN, bytes("12345678"))!!.size,
            BiometricSlotPayload.encode(TARGET_DECOY, bytes("a fairly long passphrase of many words"))!!.size,
            BiometricSlotPayload.encode(TARGET_MAIN, ByteArray(124) { 'x'.code.toByte() })!!.size
        )
        assertEquals(listOf(128, 128, 128, 128), sizes)
    }

    @Test
    fun `longer secrets grow in steps`() {
        assertEquals(192, BiometricSlotPayload.sizeFor(125))
        assertEquals(192, BiometricSlotPayload.sizeFor(188))
        assertEquals(256, BiometricSlotPayload.sizeFor(189))
        val long = ByteArray(300) { 'y'.code.toByte() }
        val opened = BiometricSlotPayload.decode(BiometricSlotPayload.encode(TARGET_DECOY, long)!!)!!
        assertArrayEquals(long, opened.secret)
    }

    @Test
    fun `targets without a slot and oversized secrets are refused`() {
        assertNull(BiometricSlotPayload.encode(TARGET_NONE, bytes("password")))
        assertNull(BiometricSlotPayload.encode("other", bytes("password")))
        assertNull(BiometricSlotPayload.encode(TARGET_MAIN, ByteArray(0x10000)))
    }

    @Test
    fun `decode refuses anything encode did not produce`() {
        val good = BiometricSlotPayload.encode(TARGET_MAIN, bytes("password"))!!

        assertNull(BiometricSlotPayload.decode(ByteArray(3)))
        assertNull(BiometricSlotPayload.decode(good.copyOf().also { it[0] = 1 }))
        assertNull(BiometricSlotPayload.decode(good.copyOf().also { it[1] = 0 }))
        assertNull(BiometricSlotPayload.decode(good.copyOf().also { it[1] = 4 }))
        // A length running past the end
        assertNull(BiometricSlotPayload.decode(good.copyOf().also { it[2] = 1 }))
        // An older release's bare password is not a payload
        assertNull(BiometricSlotPayload.decode(bytes("password")))
    }
}

class BiometricSlotStoreTest {

    private val names = BiometricSlotStore.LEGACY_NAMES

    /** A file as an older release left it, with a slot for each of [targets]. */
    private fun olderFile(vararg targets: String) = InMemorySharedPreferences().apply {
        val editor = edit()
        for (target in targets) {
            editor.putString(names.getValue(target).passwordKey, "ct-$target")
            editor.putString(names.getValue(target).ivKey, "iv-$target")
        }
        editor.commit()
    }

    private val neutralKeys = setOf(
        BiometricSlotStore.KEY_CIPHERTEXT,
        BiometricSlotStore.KEY_IV,
        BiometricSlotStore.KEY_VERSION
    )

    @Test
    fun `a fresh file stays empty`() {
        val prefs = InMemorySharedPreferences()
        assertFalse(BiometricSlotStore.migrateLegacy(prefs, TARGET_MAIN))
        assertFalse(BiometricSlotStore.migrateLegacy(prefs, TARGET_NONE))
        assertTrue(prefs.all.isEmpty())
    }

    @Test
    fun `an older slot moves to neutral names with its ciphertext unchanged`() {
        for (target in ALL_TARGETS) {
            val prefs = olderFile(target)
            assertTrue(BiometricSlotStore.migrateLegacy(prefs, target))

            assertEquals(neutralKeys, prefs.all.keys)
            assertEquals("ct-$target", prefs.getString(BiometricSlotStore.KEY_CIPHERTEXT, null))
            assertEquals("iv-$target", prefs.getString(BiometricSlotStore.KEY_IV, null))
            assertEquals(BiometricSlotStore.VERSION_LEGACY, prefs.getInt(BiometricSlotStore.KEY_VERSION, 0))

            // Still opens with the same key and ciphertext as before
            val slot = BiometricSlotStore.read(prefs, target) as Slot.Legacy
            assertEquals(target, slot.target)
            assertEquals("biometric_key_$target", slot.keyAlias)
            assertEquals("ct-$target", slot.ciphertext)
            assertEquals("iv-$target", slot.iv)
        }
    }

    @Test
    fun `no stored name mentions a target after migration`() {
        for (target in ALL_TARGETS) {
            val prefs = olderFile(target)
            BiometricSlotStore.migrateLegacy(prefs, target)
            for (key in prefs.all.keys) {
                for (name in ALL_TARGETS) assertFalse("$key names $name", key.contains(name))
            }
        }
    }

    @Test
    fun `migration runs once`() {
        val prefs = olderFile(TARGET_DECOY)
        assertTrue(BiometricSlotStore.migrateLegacy(prefs, TARGET_DECOY))
        val after = prefs.all
        assertFalse(BiometricSlotStore.migrateLegacy(prefs, TARGET_DECOY))
        assertEquals(after, prefs.all)
    }

    @Test
    fun `only the current target's slot is kept`() {
        val prefs = olderFile(TARGET_MAIN, TARGET_DECOY, TARGET_DURESS)
        BiometricSlotStore.migrateLegacy(prefs, TARGET_DECOY)

        assertEquals(neutralKeys, prefs.all.keys)
        assertEquals("ct-decoy", BiometricSlotStore.read(prefs, TARGET_DECOY)!!.ciphertext)
    }

    @Test
    fun `with biometrics off older slots are dropped`() {
        val prefs = olderFile(TARGET_MAIN)
        assertTrue(BiometricSlotStore.migrateLegacy(prefs, TARGET_NONE))
        assertTrue(prefs.all.isEmpty())
    }

    @Test
    fun `an incomplete older slot is dropped, not moved`() {
        val prefs = InMemorySharedPreferences()
        prefs.edit().putString(names.getValue(TARGET_MAIN).passwordKey, "ct-main").commit()

        BiometricSlotStore.migrateLegacy(prefs, TARGET_MAIN)
        assertTrue(prefs.all.isEmpty())
        assertNull(BiometricSlotStore.read(prefs, TARGET_MAIN))
    }

    @Test
    fun `before migration the older names are read directly`() {
        val prefs = olderFile(TARGET_DURESS)
        val slot = BiometricSlotStore.read(prefs, TARGET_DURESS) as Slot.Legacy
        assertEquals("ct-duress", slot.ciphertext)
        assertEquals("biometric_key_duress", slot.keyAlias)
        // Other targets don't see it
        assertNull(BiometricSlotStore.read(prefs, TARGET_MAIN))
    }

    @Test
    fun `older names written after a migration win`() {
        // Migrated, then an older release (after a downgrade) set up main again
        val prefs = InMemorySharedPreferences()
        BiometricSlotStore.write(prefs, "ct-new", "iv-new")
        prefs.edit()
            .putString(names.getValue(TARGET_MAIN).passwordKey, "ct-main")
            .putString(names.getValue(TARGET_MAIN).ivKey, "iv-main")
            .commit()

        assertEquals("ct-main", BiometricSlotStore.read(prefs, TARGET_MAIN)!!.ciphertext)
        BiometricSlotStore.migrateLegacy(prefs, TARGET_MAIN)
        val slot = BiometricSlotStore.read(prefs, TARGET_MAIN) as Slot.Legacy
        assertEquals("ct-main", slot.ciphertext)
        assertEquals(neutralKeys, prefs.all.keys)
    }

    @Test
    fun `a target without a slot never reads one`() {
        val migrated = olderFile(TARGET_MAIN).also { BiometricSlotStore.migrateLegacy(it, TARGET_MAIN) }
        val current = InMemorySharedPreferences().also { BiometricSlotStore.write(it, "ct", "iv") }
        for (prefs in listOf(migrated, current)) {
            assertNull(BiometricSlotStore.read(prefs, TARGET_NONE))
            assertNull(BiometricSlotStore.read(prefs, "other"))
        }
    }

    @Test
    fun `a current slot uses the shared key whatever the target`() {
        val prefs = InMemorySharedPreferences()
        BiometricSlotStore.write(prefs, "ct", "iv")
        for (target in ALL_TARGETS) {
            val slot = BiometricSlotStore.read(prefs, target)
            assertTrue(slot is Slot.Current)
            assertEquals(BiometricSlotStore.SHARED_KEY_ALIAS, slot!!.keyAlias)
        }
    }

    @Test
    fun `an unknown version is not read`() {
        val prefs = InMemorySharedPreferences()
        prefs.edit()
            .putString(BiometricSlotStore.KEY_CIPHERTEXT, "ct")
            .putString(BiometricSlotStore.KEY_IV, "iv")
            .commit()
        assertNull(BiometricSlotStore.read(prefs, TARGET_MAIN))
        prefs.edit().putInt(BiometricSlotStore.KEY_VERSION, 9).commit()
        assertNull(BiometricSlotStore.read(prefs, TARGET_MAIN))
    }

    @Test
    fun `a new setup replaces a migrated slot and its older names`() {
        val prefs = olderFile(TARGET_DECOY)
        BiometricSlotStore.migrateLegacy(prefs, TARGET_DECOY)
        assertTrue(BiometricSlotStore.write(prefs, "ct-new", "iv-new"))

        assertEquals(neutralKeys, prefs.all.keys)
        val slot = BiometricSlotStore.read(prefs, TARGET_MAIN) as Slot.Current
        assertEquals("ct-new", slot.ciphertext)
        assertEquals("iv-new", slot.iv)
    }

    @Test
    fun `a new setup before migration also drops the older names`() {
        val prefs = olderFile(TARGET_MAIN, TARGET_DURESS)
        BiometricSlotStore.write(prefs, "ct-new", "iv-new")
        assertEquals(neutralKeys, prefs.all.keys)
    }

    @Test
    fun `clear removes the slot under every name`() {
        val prefs = olderFile(TARGET_MAIN, TARGET_DECOY)
        BiometricSlotStore.migrateLegacy(prefs, TARGET_MAIN)
        prefs.edit().putString(names.getValue(TARGET_DURESS).passwordKey, "ct").commit()

        BiometricSlotStore.clear(prefs)
        assertTrue(prefs.all.isEmpty())
    }

    @Test
    fun `an invalidated shared key only takes its own slot with it`() {
        val migrated = olderFile(TARGET_MAIN).also { BiometricSlotStore.migrateLegacy(it, TARGET_MAIN) }
        BiometricSlotStore.removeIfCurrent(migrated)
        assertEquals("ct-main", BiometricSlotStore.read(migrated, TARGET_MAIN)!!.ciphertext)

        val current = InMemorySharedPreferences().also { BiometricSlotStore.write(it, "ct", "iv") }
        BiometricSlotStore.removeIfCurrent(current)
        assertTrue(current.all.isEmpty())
    }
}
