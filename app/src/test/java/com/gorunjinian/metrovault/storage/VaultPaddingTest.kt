package com.gorunjinian.metrovault.storage

import android.content.SharedPreferences
import com.gorunjinian.metrovault.core.storage.InMemorySharedPreferences
import com.gorunjinian.metrovault.core.storage.PaddedPreferences
import com.gorunjinian.metrovault.core.storage.PasswordHash
import com.gorunjinian.metrovault.core.storage.VaultPadding
import com.gorunjinian.metrovault.core.storage.VaultPadding.Changes
import com.gorunjinian.metrovault.core.storage.VaultPadding.Shape
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import java.util.UUID
import kotlin.random.Random

class VaultPaddingTest {

    // Key names as SecureStorage writes them
    private val mainRecordKey = "password_hash"
    private val decoyRecordKey = "decoy_password_hash"
    private val duressRecordKey = "duress_password_hash"

    private val baseline = listOf(mainRecordKey, decoyRecordKey, duressRecordKey)
        .map { VaultPadding.shapeOf(it, record()) }

    private fun record() = PasswordHash(Random.nextBytes(32), Random.nextBytes(32), 600_000).toStorageString()

    private fun file(vararg entries: Pair<String, Any>) = InMemorySharedPreferences().apply {
        val editor = edit()
        for ((key, value) in entries) {
            @Suppress("UNCHECKED_CAST")
            when (value) {
                is String -> editor.putString(key, value)
                is Int -> editor.putInt(key, value)
                is Boolean -> editor.putBoolean(key, value)
                is Set<*> -> editor.putStringSet(key, value as Set<String>)
            }
        }
        editor.commit()
    }

    /** A vault's entries with [count] wallets, the way SecureStorage lays them out. */
    private fun wallets(count: Int, nameLength: Int = 10): Array<Pair<String, Any>> {
        val ids = List(count) { UUID.randomUUID().toString() }
        val keyIds = List(count) { UUID.randomUUID().toString() }
        val entries = mutableListOf<Pair<String, Any>>(
            "wallet_ids" to ids.toSet(),
            "wallet_key_ids" to keyIds.toSet(),
            "wallet_order" to ids.joinToString(",", "[", "]") { "\"$it\"" },
            "migration_version" to 2
        )
        ids.forEach { entries += "wallet_meta_$it" to """{"id":"$it","name":"${"w".repeat(nameLength)}"}""" }
        keyIds.forEach { entries += "wallet_key_$it" to Base64.getEncoder().encodeToString(Random.nextBytes(180)) }
        return entries.toTypedArray()
    }

    /** What an observer of the encrypted file sees: one shape per entry, fillers included. */
    private fun shapes(prefs: SharedPreferences): Map<Shape, Int> =
        prefs.all.map { (name, value) -> VaultPadding.shapeOf(name, value) }.groupingBy { it }.eachCount()

    private fun pad(main: SharedPreferences, decoy: SharedPreferences) {
        val plan = VaultPadding.plan(main.all, decoy.all, baseline)
        VaultPadding.apply(main, plan.main)
        VaultPadding.apply(decoy, plan.decoy)
    }

    private fun fillerNames(prefs: SharedPreferences) =
        prefs.all.keys.filter { VaultPadding.isFiller(it) && it != VaultPadding.HEARTBEAT }.toSet()

    private fun withoutHeartbeat(prefs: SharedPreferences) = prefs.all.filterKeys { it != VaultPadding.HEARTBEAT }

    @Test
    fun `encrypted lengths follow the library's layout`() {
        // Padded, unwrapped Base64, as Tink's Base64.encode produces
        for (length in 0..200) {
            assertEquals(Base64.getEncoder().encodeToString(ByteArray(21 + length)).length, VaultPadding.rawNameLength(length))
            assertEquals(Base64.getEncoder().encodeToString(ByteArray(33 + length)).length, VaultPadding.rawValueLength(length))
        }
        assertEquals(8 + 5, VaultPadding.encodedLength("hello"))
        assertEquals(8 + 2, VaultPadding.encodedLength("é"))
        assertEquals(4 + (4 + 3) + (4 + 1), VaultPadding.encodedLength(setOf("abc", "d")))
        assertEquals(4, VaultPadding.encodedLength(emptySet<String>()))
        assertEquals(8, VaultPadding.encodedLength(7))
        assertEquals(12, VaultPadding.encodedLength(7L))
        assertEquals(5, VaultPadding.encodedLength(true))
    }

    @Test
    fun `both files end up with the same shape`() {
        val setups = listOf(
            file(mainRecordKey to record()) to file(),
            file(mainRecordKey to record(), *wallets(3)) to file(decoyRecordKey to record()),
            file(mainRecordKey to record(), *wallets(1)) to file(decoyRecordKey to record(), *wallets(4, nameLength = 30)),
            file(mainRecordKey to record(), duressRecordKey to record(), *wallets(2)) to file(decoyRecordKey to record(), *wallets(2))
        )
        for ((main, decoy) in setups) {
            pad(main, decoy)
            assertEquals(shapes(main), shapes(decoy))
            assertEquals(main.all.size, decoy.all.size)
        }
    }

    @Test
    fun `without wallets every setup looks the same`() {
        val withNeither = file(mainRecordKey to record()) to file()
        val withDecoy = file(mainRecordKey to record()) to file(decoyRecordKey to record())
        val withDuress = file(mainRecordKey to record(), duressRecordKey to record()) to file()
        val withBoth = file(mainRecordKey to record(), duressRecordKey to record()) to file(decoyRecordKey to record())

        val looks = listOf(withNeither, withDecoy, withDuress, withBoth).map { (main, decoy) ->
            pad(main, decoy)
            shapes(main) to shapes(decoy)
        }
        assertEquals(1, looks.toSet().size)
        // Three record-shaped entries and the heartbeat
        assertEquals(4, looks.first().first.values.sum())
    }

    @Test
    fun `the main vault's wallets look the same with or without a decoy password`() {
        val mainEntries = wallets(2)
        val withoutDecoy = file(mainRecordKey to record(), *mainEntries) to file()
        val withDecoy = file(mainRecordKey to record(), *mainEntries) to file(decoyRecordKey to record())
        pad(withoutDecoy.first, withoutDecoy.second)
        pad(withDecoy.first, withDecoy.second)
        assertEquals(shapes(withoutDecoy.first), shapes(withDecoy.first))
        assertEquals(shapes(withoutDecoy.second), shapes(withDecoy.second))
    }

    @Test
    fun `real entries are never changed`() {
        val main = file(mainRecordKey to record(), duressRecordKey to record(), *wallets(2))
        val decoy = file(decoyRecordKey to record(), *wallets(1))
        val mainBefore = main.all
        val decoyBefore = decoy.all

        pad(main, decoy)
        pad(main, decoy)

        assertEquals(mainBefore, main.all.filterKeys { !VaultPadding.isFiller(it) })
        assertEquals(decoyBefore, decoy.all.filterKeys { !VaultPadding.isFiller(it) })
    }

    @Test
    fun `a pass with nothing written in between changes only the heartbeats`() {
        // A launch pads without a password: copies of the files taken before
        // and after one must not show which entries are real
        val main = file(mainRecordKey to record(), duressRecordKey to record(), *wallets(2))
        val decoy = file(decoyRecordKey to record(), *wallets(3))
        pad(main, decoy)
        val mainBefore = withoutHeartbeat(main)
        val decoyBefore = withoutHeartbeat(decoy)
        val heartbeats = main.getString(VaultPadding.HEARTBEAT, null) to decoy.getString(VaultPadding.HEARTBEAT, null)

        pad(main, decoy)

        assertEquals(mainBefore, withoutHeartbeat(main))
        assertEquals(decoyBefore, withoutHeartbeat(decoy))
        assertNotEquals(heartbeats.first, main.getString(VaultPadding.HEARTBEAT, null))
        assertNotEquals(heartbeats.second, decoy.getString(VaultPadding.HEARTBEAT, null))
    }

    @Test
    fun `both files always carry a heartbeat of the same shape`() {
        val main = file(mainRecordKey to record())
        val decoy = file()
        val plan = VaultPadding.plan(main.all, decoy.all, baseline)
        val mainBeat = plan.main.put.getValue(VaultPadding.HEARTBEAT)
        val decoyBeat = plan.decoy.put.getValue(VaultPadding.HEARTBEAT)
        assertEquals(
            VaultPadding.shapeOf(VaultPadding.HEARTBEAT, mainBeat),
            VaultPadding.shapeOf(VaultPadding.HEARTBEAT, decoyBeat)
        )
        assertTrue(VaultPadding.isFiller(VaultPadding.HEARTBEAT))
    }

    @Test
    fun `a new entry changes only the fillers its shape needs`() {
        val main = file(mainRecordKey to record(), *wallets(2))
        val decoy = file(decoyRecordKey to record(), *wallets(2))
        pad(main, decoy)
        val mainFillers = fillerNames(main)
        val decoyFillers = fillerNames(decoy)

        // A wallet with a longer name than any other: a shape nobody had
        main.edit().putString("wallet_meta_${UUID.randomUUID()}", "w".repeat(300)).commit()
        val plan = VaultPadding.plan(main.all, decoy.all, baseline)
        assertTrue(plan.main.remove.isEmpty())
        assertEquals(setOf(VaultPadding.HEARTBEAT), plan.main.put.keys)
        assertTrue(plan.decoy.remove.isEmpty())
        assertEquals(2, plan.decoy.put.size)

        VaultPadding.apply(main, plan.main)
        VaultPadding.apply(decoy, plan.decoy)
        assertEquals(mainFillers, fillerNames(main))
        assertTrue(fillerNames(decoy).containsAll(decoyFillers))
        assertEquals(shapes(main), shapes(decoy))
    }

    @Test
    fun `a filler the shapes no longer need is removed`() {
        val main = file(mainRecordKey to record())
        val decoy = file("${VaultPadding.FILLER_PREFIX}stale0000" to "x".repeat(500), "${VaultPadding.FILLER_PREFIX}count0000" to 7)
        val plan = VaultPadding.plan(main.all, decoy.all, baseline)
        assertEquals(setOf("${VaultPadding.FILLER_PREFIX}stale0000", "${VaultPadding.FILLER_PREFIX}count0000"), plan.decoy.remove)
        pad(main, decoy)
        assertEquals(shapes(main), shapes(decoy))
    }

    @Test
    fun `fillers follow when real entries go away`() {
        val main = file(mainRecordKey to record(), *wallets(3))
        val decoy = file()
        pad(main, decoy)

        // Every wallet deleted: only the password record is left
        val walletKeys = main.all.keys.filter { it != mainRecordKey && !VaultPadding.isFiller(it) }
        main.edit().apply { walletKeys.forEach { remove(it) } }.commit()
        pad(main, decoy)

        assertEquals(shapes(main), shapes(decoy))
        // The record, two record-shaped fillers and the heartbeat
        assertEquals(4, main.all.size)
    }

    @Test
    fun `entries of every type get a filler of the same shape`() {
        val main = file(
            mainRecordKey to record(),
            "flag_entry" to true,
            "empty_set_entry" to emptySet<String>(),
            "count_entry" to 42,
            "short_entry" to ""
        )
        val decoy = file()
        pad(main, decoy)
        assertEquals(shapes(main), shapes(decoy))
    }

    @Test
    fun `filler names stay unique and recognizable`() {
        val main = file(mainRecordKey to record(), *wallets(20))
        val decoy = file()
        val plan = VaultPadding.plan(main.all, decoy.all, baseline)
        assertTrue(plan.decoy.put.keys.all(VaultPadding::isFiller))
        // The heartbeat, one for each of the main file's 45 entries, and the two other record shapes
        assertEquals(1 + 45 + 2, plan.decoy.put.size)
        assertEquals(plan.decoy.put.size, plan.decoy.put.keys.toSet().size)
        assertFalse(VaultPadding.isFiller("wallet_meta_x"))
        assertFalse(VaultPadding.isFiller(mainRecordKey))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `apply refuses to write a real key`() {
        VaultPadding.apply(file(), Changes(emptySet(), mapOf(mainRecordKey to "x")))
    }

    @Test
    fun `apply refuses to remove a real key`() {
        val file = file(mainRecordKey to record())
        val result = runCatching { VaultPadding.apply(file, Changes(setOf(mainRecordKey), emptyMap())) }
        assertTrue(result.exceptionOrNull() is IllegalArgumentException)
        assertTrue(file.contains(mainRecordKey))
    }

    @Test
    fun `the vault view hides fillers and reports every write`() {
        val file = file(mainRecordKey to record())
        VaultPadding.apply(file, Changes(emptySet(), mapOf("${VaultPadding.FILLER_PREFIX}abcdefgh" to "x")))
        var writes = 0
        val vault = PaddedPreferences(file) { writes++ }

        assertEquals(setOf(mainRecordKey), vault.all.keys)

        vault.edit().putString("a", "1").remove("b").commit()
        vault.edit().putInt("c", 2).apply()
        assertEquals(2, writes)
        assertEquals("1", vault.getString("a", null))
        assertEquals(setOf(mainRecordKey, "a", "c"), vault.all.keys)
    }
}
