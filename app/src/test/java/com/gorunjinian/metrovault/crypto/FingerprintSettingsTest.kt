package com.gorunjinian.metrovault.crypto

import com.gorunjinian.metrovault.core.crypto.BiometricPasswordManager
import com.gorunjinian.metrovault.core.crypto.BiometricPasswordManager.Companion.ALL_TARGETS
import com.gorunjinian.metrovault.core.crypto.BiometricPasswordManager.Companion.TARGET_DECOY
import com.gorunjinian.metrovault.core.crypto.BiometricPasswordManager.Companion.TARGET_DURESS
import com.gorunjinian.metrovault.core.crypto.BiometricPasswordManager.Companion.TARGET_MAIN
import com.gorunjinian.metrovault.core.crypto.BiometricPasswordManager.Companion.TARGET_NONE
import com.gorunjinian.metrovault.core.crypto.BiometricPasswordManager.DecryptResult
import com.gorunjinian.metrovault.core.crypto.FingerprintPayload
import com.gorunjinian.metrovault.core.crypto.FingerprintSettings
import com.gorunjinian.metrovault.core.crypto.FingerprintSlot
import com.gorunjinian.metrovault.core.crypto.SealedSecret
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FingerprintPayloadTest {

    private fun bytes(text: String) = text.toByteArray(Charsets.UTF_8)

    @Test
    fun `every target round-trips with its secret`() {
        for (target in ALL_TARGETS) {
            val payload = FingerprintPayload.encode(target, bytes("correct horse battery"))!!
            val opened = FingerprintPayload.decode(payload)!!
            assertEquals(target, opened.target)
            assertArrayEquals(bytes("correct horse battery"), opened.secret)
        }
    }

    @Test
    fun `a non-ASCII password round-trips byte for byte`() {
        val secret = bytes("pässwörd 密码 🔑")
        val opened = FingerprintPayload.decode(FingerprintPayload.encode(TARGET_MAIN, secret)!!)!!
        assertArrayEquals(secret, opened.secret)
    }

    @Test
    fun `the duress token is the same size as an ordinary password`() {
        // The token is Base64 of 32 random bytes: 44 characters
        val token = bytes("A".repeat(44))
        val sizes = listOf(
            FingerprintPayload.encode(TARGET_DURESS, token)!!.size,
            FingerprintPayload.encode(TARGET_MAIN, bytes("12345678"))!!.size,
            FingerprintPayload.encode(TARGET_DECOY, bytes("a fairly long passphrase of many words"))!!.size,
            FingerprintPayload.encode(TARGET_MAIN, ByteArray(124) { 'x'.code.toByte() })!!.size
        )
        assertEquals(listOf(128, 128, 128, 128), sizes)
    }

    @Test
    fun `longer secrets grow in steps`() {
        assertEquals(192, FingerprintPayload.sizeFor(125))
        assertEquals(192, FingerprintPayload.sizeFor(188))
        assertEquals(256, FingerprintPayload.sizeFor(189))
        val long = ByteArray(300) { 'y'.code.toByte() }
        val opened = FingerprintPayload.decode(FingerprintPayload.encode(TARGET_DECOY, long)!!)!!
        assertArrayEquals(long, opened.secret)
    }

    @Test
    fun `targets without a slot and oversized secrets are refused`() {
        assertNull(FingerprintPayload.encode(TARGET_NONE, bytes("password")))
        assertNull(FingerprintPayload.encode("other", bytes("password")))
        assertNull(FingerprintPayload.encode(TARGET_MAIN, ByteArray(0x10000)))
    }

    @Test
    fun `decode refuses anything encode did not produce`() {
        val good = FingerprintPayload.encode(TARGET_MAIN, bytes("password"))!!

        assertNull(FingerprintPayload.decode(ByteArray(3)))
        assertNull(FingerprintPayload.decode(good.copyOf().also { it[0] = 1 }))
        assertNull(FingerprintPayload.decode(good.copyOf().also { it[1] = 0 }))
        assertNull(FingerprintPayload.decode(good.copyOf().also { it[1] = 4 }))
        // A length running past the end
        assertNull(FingerprintPayload.decode(good.copyOf().also { it[2] = 1 }))
        // An older release's bare password is not a payload
        assertNull(FingerprintPayload.decode(bytes("password")))
    }
}

class FingerprintSettingsTest {

    private val names = FingerprintSettings.LEGACY_NAMES
    private val codes = mapOf(TARGET_MAIN to 1, TARGET_DECOY to 2, TARGET_DURESS to 3)

    /** The slots 4.0.0 and older kept, one for each of [targets]. */
    private fun oldFile(vararg targets: String): Map<String, Any> = targets.flatMap { target ->
        listOf(names.getValue(target).passwordKey to "ct-$target", names.getValue(target).ivKey to "iv-$target")
    }.toMap()

    /** The slot 4.1.0 kept. [version] 1 for one that it had moved from an older release. */
    private fun neutralFile(version: Int = 2): Map<String, Any> =
        mapOf("encrypted_pass" to "ct", "iv" to "iv", "slot_version" to version)

    private fun settings(vararg entries: Pair<String, Any>) = HashMap(mapOf("biometrics_enabled" to true, *entries))

    @Test
    fun `an old slot moves into the settings and opens with the same key`() {
        for (target in ALL_TARGETS) for (named in listOf("biometric_target" to target, "biometric_target_code" to codes.getValue(target))) {
            val settings = settings(named)
            FingerprintSettings.takeOver(oldFile(*ALL_TARGETS.toTypedArray()), settings)
            val slot = FingerprintSettings.read(settings)!!
            assertEquals("ct-$target", slot.ciphertext)
            assertEquals("iv-$target", slot.iv)
            assertEquals("biometric_key_$target", slot.keyAlias)
            assertEquals(target, slot.plainTarget)
            assertFalse(slot.isCurrent)

            FingerprintSettings.takeOver(neutralFile(), settings) // a second time changes nothing
            assertEquals("ct-$target", FingerprintSettings.read(settings)!!.ciphertext)
        }
    }

    @Test
    fun `a 4_1_0 slot moves into the settings`() {
        for (target in ALL_TARGETS) {
            val current = settings("biometric_target_code" to codes.getValue(target))
            FingerprintSettings.takeOver(neutralFile(), current)
            assertEquals("biometric_key", FingerprintSettings.read(current)!!.keyAlias)

            val moved = settings("biometric_target_code" to codes.getValue(target))
            FingerprintSettings.takeOver(neutralFile(version = 1), moved)
            assertEquals("biometric_key_$target", FingerprintSettings.read(moved)!!.keyAlias)
        }
    }

    @Test
    fun `a slot under the old names was written last and wins, and the name of the target too`() {
        val settings = settings("biometric_target" to TARGET_MAIN, "biometric_target_code" to 2)
        FingerprintSettings.takeOver(neutralFile() + oldFile(TARGET_MAIN), settings)
        val slot = FingerprintSettings.read(settings)!!
        assertEquals("ct-main", slot.ciphertext)
        assertEquals(TARGET_MAIN, slot.plainTarget)
    }

    @Test
    fun `nothing is taken without a target or a whole slot`() {
        val cases = listOf(
            oldFile(TARGET_MAIN) to settings(),
            oldFile(TARGET_MAIN) to settings("biometric_target" to TARGET_NONE),
            oldFile(TARGET_MAIN) to settings("biometric_target_code" to 0),
            oldFile(TARGET_MAIN) to settings("biometric_target_code" to 42),
            oldFile(TARGET_MAIN) to settings("biometric_target" to TARGET_DECOY),
            mapOf("encrypted_pass_main" to "ct") to settings("biometric_target" to TARGET_MAIN),
            neutralFile() - "slot_version" to settings("biometric_target" to TARGET_MAIN)
        )
        for ([file, settings] in cases) {
            val before = HashMap(settings)
            FingerprintSettings.takeOver(file, settings)
            assertEquals(before, settings)
            assertNull(FingerprintSettings.read(settings))
        }
        assertNull("an unknown version", FingerprintSettings.read(settings("biometric_target_code" to 1).also {
            FingerprintSettings.takeOver(neutralFile(version = 9), it)
        }))
    }

    @Test
    fun `a new setup looks the same for every target and drops the old names`() {
        val stored = ALL_TARGETS.map { target ->
            settings("biometric_target_code" to 3, "biometric_target" to "main").also {
                FingerprintSettings.takeOver(oldFile(TARGET_MAIN), it)
                FingerprintSettings.write(it, SealedSecret("ct-new", "iv-new"), target, "tag")
            }
        }
        assertEquals(1, stored.distinct().size)
        assertTrue(stored[0].keys.none { "target" in it })
        val slot = FingerprintSettings.read(stored[0])!!
        assertEquals("ct-new", slot.ciphertext)
        assertEquals("biometric_key", slot.keyAlias)
        assertNull(slot.plainTarget)
    }

    @Test
    fun `the prompt never opens by itself for a duress slot`() {
        for (target in ALL_TARGETS) {
            val inTheClear = settings("biometric_auto_prompt" to true, "biometric_target" to target)
            assertFalse("no slot", FingerprintSettings.mayPromptByItself(inTheClear))
            FingerprintSettings.takeOver(oldFile(target), inTheClear)
            assertEquals(target != TARGET_DURESS, FingerprintSettings.mayPromptByItself(inTheClear))

            val sealed = settings("biometric_auto_prompt" to true)
            FingerprintSettings.write(sealed, SealedSecret("ct", "iv"), target, "tag")
            assertEquals(target != TARGET_DURESS, FingerprintSettings.mayPromptByItself(sealed))
        }
        val off = settings()
        FingerprintSettings.write(off, SealedSecret("ct", "iv"), TARGET_MAIN, "tag")
        assertFalse(FingerprintSettings.mayPromptByItself(off))
    }

    @Test
    fun `removing it leaves nothing but the switch`() {
        val settings = settings("biometric_target" to TARGET_DECOY, "theme_mode" to "dark")
        FingerprintSettings.takeOver(oldFile(TARGET_DECOY), settings)
        FingerprintSettings.remove(settings)
        assertEquals(mapOf("biometrics_enabled" to false, "theme_mode" to "dark"), settings.toMap())
    }

    @Test
    fun `a tag belongs to one key and one slot`() {
        val tag = FingerprintSettings.tagOf(ByteArray(32) { 1 }, "ct")
        assertEquals(tag, FingerprintSettings.tagOf(ByteArray(32) { 1 }, "ct"))
        assertNotEquals(tag, FingerprintSettings.tagOf(ByteArray(32) { 2 }, "ct"))
        assertNotEquals(tag, FingerprintSettings.tagOf(ByteArray(32) { 1 }, "ct2"))
        assertEquals(tag.length, FingerprintSettings.randomTag().length)
        assertNotEquals(FingerprintSettings.randomTag(), FingerprintSettings.randomTag())
    }

    // ==================== What a decrypted slot says ====================

    private fun slot(vararg entries: Pair<String, Any>, file: Map<String, Any> = neutralFile()) =
        settings(*entries).let {
            FingerprintSettings.takeOver(file, it)
            FingerprintSettings.read(it)!!
        }

    private fun open(slot: FingerprintSlot, plaintext: ByteArray) =
        BiometricPasswordManager.read(slot, plaintext)

    @Test
    fun `the sealed target is what counts, and one in the clear must agree`() {
        val payload = { FingerprintPayload.encode(TARGET_DURESS, "secret".toByteArray())!! }
        val hidden = settings().also { FingerprintSettings.write(it, SealedSecret("ct", "iv"), TARGET_DURESS, "tag") }
        for (slot in listOf(FingerprintSettings.read(hidden)!!, slot("biometric_target_code" to 3))) {
            val opened = open(slot, payload()) as DecryptResult.Opened
            assertEquals(TARGET_DURESS, opened.target)
            assertEquals("secret", opened.secret)
        }
        assertEquals(DecryptResult.TargetMismatch, open(slot("biometric_target_code" to 1), payload()))
        assertEquals(DecryptResult.Failed, open(slot("biometric_target_code" to 1), "no payload".toByteArray()))
    }

    @Test
    fun `a slot of 4_0_0 or older holds the bare secret`() {
        val slot = slot("biometric_target" to TARGET_DECOY, file = oldFile(TARGET_DECOY))
        val opened = open(slot, "a password".toByteArray()) as DecryptResult.Opened
        assertEquals(TARGET_DECOY, opened.target)
        assertEquals("a password", opened.secret)
    }
}
