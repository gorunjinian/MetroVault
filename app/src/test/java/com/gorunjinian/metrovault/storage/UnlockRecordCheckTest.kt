package com.gorunjinian.metrovault.storage

import com.gorunjinian.metrovault.core.crypto.KeyDerivation
import com.gorunjinian.metrovault.core.storage.PasswordHash
import com.gorunjinian.metrovault.core.storage.UnlockRecordCheck
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

class UnlockRecordCheckTest {

    private val iterations = 600

    /** Total PBKDF2 iterations requested, the work an attempt costs. */
    private val work = AtomicLong()

    /** Stands in for PBKDF2: deterministic, cheap, and counts its iterations. */
    private val derive: (String, ByteArray, Int) -> ByteArray = { password, salt, count ->
        require(count > 0) { "Iteration count must be positive" }
        work.addAndGet(count.toLong())
        fakeKey(password, salt, count)
    }

    private fun fakeKey(password: String, salt: ByteArray, count: Int): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(
            password.toByteArray() + salt + ByteBuffer.allocate(4).putInt(count).array()
        )

    private fun record(password: String, count: Int = iterations, legacy: Boolean = false): PasswordHash {
        val salt = Random.nextBytes(32)
        val masterKey = fakeKey(password, salt, count)
        return if (legacy) {
            PasswordHash(masterKey, salt, count, PasswordHash.VERSION_LEGACY)
        } else {
            PasswordHash(KeyDerivation.deriveVerifier(masterKey), salt, count)
        }
    }

    private fun check(password: String, main: PasswordHash?, decoy: PasswordHash?, duress: PasswordHash?) =
        UnlockRecordCheck.check(password, main, decoy, duress, iterations, derive)

    @Test
    fun `each password matches its own record only`() {
        val main = record("main password")
        val decoy = record("decoy password")
        val duress = record("duress password")

        val mainMatch = check("main password", main, decoy, duress)
        assertArrayEquals(fakeKey("main password", main.salt, iterations), mainMatch.main)
        assertNull(mainMatch.decoy)
        assertNull(mainMatch.duress)

        val decoyMatch = check("decoy password", main, decoy, duress)
        assertNull(decoyMatch.main)
        assertNotNull(decoyMatch.decoy)
        assertNull(decoyMatch.duress)

        val duressMatch = check("duress password", main, decoy, duress)
        assertNull(duressMatch.main)
        assertNull(duressMatch.decoy)
        assertNotNull(duressMatch.duress)

        val wrong = check("something else", main, decoy, duress)
        assertNull(wrong.main)
        assertNull(wrong.decoy)
        assertNull(wrong.duress)
    }

    @Test
    fun `a legacy record still matches`() {
        val main = record("old password", count = 210, legacy = true)
        assertArrayEquals(
            fakeKey("old password", main.salt, 210),
            check("old password", main, null, null).main
        )
    }

    @Test
    fun `every attempt costs the same whatever the setup and outcome`() {
        val setups = listOf(
            Triple(record("m"), null, null),
            Triple(record("m"), record("d"), null),
            Triple(record("m"), null, record("x")),
            Triple(record("m"), record("d"), record("x")),
            // Records from older releases, with fewer iterations
            Triple(record("m", count = 210, legacy = true), record("d", count = 210), null),
            Triple(record("m", count = 100), record("d", count = 599), record("x", count = 1)),
            // No records at all
            Triple(null, null, null)
        )
        for ((main, decoy, duress) in setups) {
            for (password in listOf("m", "d", "x", "wrong")) {
                work.set(0)
                check(password, main, decoy, duress).wipe()
                assertEquals("work for '$password'", 3L * iterations, work.get())
            }
        }
    }

    @Test
    fun `a corrupt record costs the same and matches nothing`() {
        val corrupt = PasswordHash(ByteArray(32), ByteArray(32), 0)
        work.set(0)
        val matches = check("anything", corrupt, null, null)
        assertNull(matches.main)
        assertEquals(3L * iterations, work.get())
    }

    @Test
    fun `the three derivations run at the same time`() {
        val arrived = CountDownLatch(3)
        val allTogether = mutableListOf<Boolean>()
        val waiting: (String, ByteArray, Int) -> ByteArray = { password, salt, count ->
            arrived.countDown()
            val together = arrived.await(5, TimeUnit.SECONDS)
            synchronized(allTogether) { allTogether += together }
            fakeKey(password, salt, count)
        }
        UnlockRecordCheck.check("p", record("m"), null, null, iterations, waiting).wipe()
        assertEquals(listOf(true, true, true), allTogether)
    }

    @Test
    fun `wipe zeroes the matched key`() {
        val main = record("p")
        val matches = check("p", main, null, null)
        val key = matches.main!!
        matches.wipe()
        assertTrue(key.all { it == 0.toByte() })
    }

    @Test
    fun `real PBKDF2 matches a real record`() {
        val salt = Random.nextBytes(32)
        val masterKey = KeyDerivation.pbkdf2("correct horse", salt, 1_000)
        val record = PasswordHash(KeyDerivation.deriveVerifier(masterKey), salt, 1_000)

        val matches = UnlockRecordCheck.check("correct horse", record, null, null, 1_000)
        assertArrayEquals(masterKey, matches.main)
        assertNull(UnlockRecordCheck.check("wrong horse", record, null, null, 1_000).main)
    }
}
