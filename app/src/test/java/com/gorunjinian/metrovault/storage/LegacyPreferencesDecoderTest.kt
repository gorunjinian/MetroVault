package com.gorunjinian.metrovault.storage

import com.gorunjinian.metrovault.core.storage.LegacyPreferencesDecoder
import com.gorunjinian.metrovault.core.storage.LegacyPreferencesDecoder.decode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException
import java.security.GeneralSecurityException
import kotlin.experimental.xor

/** Files of releases up to 4.1.0, encrypted by Tink as those releases did, read without Tink. */
class LegacyPreferencesDecoderTest {

    private val name = "metrovault_secure_prefs"

    // Stands in for the Keystore: reversible, and wrong bytes don't come out as a keyset
    private fun mask(bytes: ByteArray) = ByteArray(bytes.size) { bytes[it] xor 0x5A }
    private val unavailable = { _: ByteArray -> throw GeneralSecurityException("Keystore is broken") }

    private fun file(vararg entries: Pair<String, Any?>) = TinkFile(name).apply { putAll(entries.toMap()) }

    private fun assertReads(expected: Map<String, Any>, raw: Map<String, Any>) {
        val decoded = decode(name, raw, ::mask)
        assertEquals(expected, decoded.entries)
        assertEquals(0, decoded.unreadable)
    }

    @Test
    fun `every type of value is read`() {
        val entries = mapOf(
            "string" to "hello", "empty" to "", "unicode" to "héllo ₿ 🔑\n\u0000",
            "set" to setOf("a", "", "ünï"), "empty set" to emptySet<String>(),
            "int" to -7, "long" to Long.MIN_VALUE, "float" to 1.5f, "yes" to true, "no" to false
        )
        assertReads(entries, file(*entries.toList().toTypedArray()).raw(::mask))
    }

    @Test
    fun `names and values of every length are read`() {
        // Around AES-SIV's and CMAC's 16-byte blocks each length takes its own path
        val entries = (1..70).associate { "n".repeat(it) to "v".repeat(it * 3) } + ("" to "no name") +
            ("long" to "x".repeat(300_000))
        assertReads(entries, file(*entries.toList().toTypedArray()).raw(::mask))
    }

    @Test
    fun `a null string or set is absent, as it read`() {
        assertReads(mapOf("a" to "b"), file("a" to "b", "null" to null, "null set" to setOf("__NULL__")).raw(::mask))
    }

    @Test
    fun `keysets Tink left unencrypted are read`() {
        val raw = file("a" to "b").raw(wrap = null)
        assertReads(mapOf("a" to "b"), raw)
        assertEquals(mapOf("a" to "b"), decode(name, raw, unavailable).entries)
    }

    @Test
    fun `a file with only its keysets needs no key`() {
        assertEquals(emptyMap<String, Any>(), decode(name, file().raw(::mask), unavailable).entries)
        assertEquals(emptyMap<String, Any>(), decode(name, emptyMap<String, Any>(), unavailable).entries)
    }

    @Test
    fun `a Keystore failure is reported, not read as nothing stored`() {
        assertThrows(GeneralSecurityException::class.java) { decode(name, file("a" to "b").raw(::mask), unavailable) }
    }

    @Test
    fun `missing or damaged keysets are reported`() {
        val raw = file("a" to "b").raw(::mask)
        for (keyset in listOf(LegacyPreferencesDecoder.NAME_KEYSET, LegacyPreferencesDecoder.VALUE_KEYSET)) {
            assertThrows(IOException::class.java) { decode(name, raw - keyset, ::mask) }
            assertThrows(IOException::class.java) { decode(name, raw + (keyset to "zz"), ::mask) }
            assertThrows(IOException::class.java) { decode(name, raw + (keyset to ""), ::mask) }
            val cut = (raw.getValue(keyset) as String).dropLast(20)
            assertThrows(IOException::class.java) { decode(name, raw + (keyset to cut), ::mask) }
        }
    }

    @Test
    fun `entries of another file or key are counted, and the rest is read`() {
        val other = file("lost" to "x").raw(::mask).filterKeys { !it.startsWith("__androidx") }
        val decoded = decode(name, file("a" to "b").raw(::mask) + other + ("junk" to "junk") + ("number" to 3), ::mask)
        assertEquals(mapOf("a" to "b"), decoded.entries)
        assertEquals(3, decoded.unreadable)

        // The same entries under another file name don't open
        assertEquals(1, decode("metrovault_decoy_prefs", file("a" to "b").raw(::mask), ::mask).unreadable)
    }

    @Test
    fun `an altered value is not read`() {
        val raw = file("a" to "hello").raw(::mask)
        val (entry, value) = raw.entries.single { !it.key.startsWith("__androidx") }
        val altered = (value as String).let { it.take(30) + (if (it[30] == 'A') 'B' else 'A') + it.drop(31) }
        assertEquals(1, decode(name, raw + (entry to altered), ::mask).unreadable)
    }
}
