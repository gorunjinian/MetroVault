package com.gorunjinian.metrovault.storage

import com.gorunjinian.metrovault.core.storage.StorageContents
import com.gorunjinian.metrovault.core.storage.StorageKey
import com.gorunjinian.metrovault.core.storage.StorageSection
import com.gorunjinian.metrovault.core.storage.StorageUnavailableException
import com.gorunjinian.metrovault.core.storage.StorageUnavailableException.Problem
import com.gorunjinian.metrovault.core.storage.AppStorage
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.security.KeyStoreException

/**
 * [AppStorage] on a [Phone]: saving, taking over from older releases, and wiping, with the process
 * killed before every step of each.
 */
class AppStorageTest {

    private val phones = ArrayList<Phone>()
    private fun phone() = Phone().also { phones += it }

    @After
    fun close() = phones.forEach { it.close() }

    private val main = mapOf(
        "password_hash" to "salt:hash:600000:2",
        "wallet_ids" to setOf("1", "2"),
        "wallet_meta_1" to """{"name":"Sävings ₿"}""",
        "wallet_key_1" to "x".repeat(700),
        "wallet_secrets_2" to "from before 3.5.0",
        "migration_version" to 2,
        "an entry no release knows" to 5L
    )
    private val decoy = mapOf("decoy_password_hash" to "salt:other:600000:2", "wallet_order" to "[]")
    private val settings = mapOf("theme_mode" to "dark", "biometrics_enabled" to true, "biometric_target" to "decoy")
    private val fillers = mapOf("~fAbCdEfGhI" to "xxxx", "~f_heartbeat" to "random")

    private fun oldRelease() = phone().apply { installOldRelease(main + fillers, decoy + fillers, settings) }

    private fun AppStorage.assertHolds(
        main: Map<String, Any> = this@AppStorageTest.main,
        decoy: Map<String, Any> = this@AppStorageTest.decoy,
        settings: Map<String, Any> = this@AppStorageTest.settings,
        message: String = ""
    ) {
        assertEquals(message, main, this.main.all)
        assertEquals(message, decoy, this.decoy.all)
        assertEquals(message, settings, this.settings.all)
    }

    private fun AppStorage.save(name: String, value: String) = main.edit().putString(name, value).commit()

    private fun assertUnavailable(problem: Problem, storage: AppStorage) {
        assertEquals(problem, assertThrows(StorageUnavailableException::class.java) { storage.open() }.problem)
        // Reads and writes don't pretend it is empty either
        assertThrows(StorageUnavailableException::class.java) { storage.main.contains("password_hash") }
        assertThrows(StorageUnavailableException::class.java) { storage.save("a", "b") }
        assertThrows(StorageUnavailableException::class.java) { storage.hasData() }
    }

    // ==================== Saving ====================

    @Test
    fun `a new install stores nothing until the first save`() {
        val phone = phone()
        val storage = phone.launch()
        storage.open()
        assertFalse(storage.hasData())
        assertNull(phone.storedBytes())
        assertTrue(phone.keystore.isEmpty())

        assertTrue(storage.save("a", "b"))
        assertEquals("b", phone.launch().main.getString("a", null))
    }

    @Test
    fun `the parts are kept apart and survive a restart`() {
        val phone = phone()
        phone.launch().run {
            assertTrue(main.edit().putString("name", "main").putStringSet("set", mutableSetOf("x")).commit())
            assertTrue(decoy.edit().putString("name", "decoy").putLong("long", 5).commit())
            settings.edit().putBoolean("name", true).putFloat("float", 2f).putInt("int", 1).apply()
        }
        phone.launch().assertHolds(
            mapOf("name" to "main", "set" to setOf("x")), mapOf("name" to "decoy", "long" to 5L),
            mapOf("name" to true, "float" to 2f, "int" to 1)
        )
    }

    @Test
    fun `a save that fails reports it and changes nothing`() {
        val phone = phone()
        val storage = phone.launch()
        assertTrue(storage.save("a", "1"))
        val failures = listOf<(Boolean) -> Unit>({ phone.diskFull = it }, { phone.writesGoWrong = it })
        for (fails in failures) {
            fails(true)
            assertFalse(storage.save("a", "2"))
            assertEquals("1", storage.main.getString("a", null))
            fails(false)
            assertEquals("the next launch agrees", "1", phone.launch().main.getString("a", null))
        }
        assertTrue(storage.save("b", "3"))
        phone.launch().assertHolds(mapOf("a" to "1", "b" to "3"), emptyMap(), emptyMap())
    }

    @Test
    fun `apply changes memory at once and flush puts it on disk`() {
        val phone = phone()
        val waiting = ArrayList<Runnable>()
        val storage = phone.launch(waiting::add)
        storage.settings.edit().putInt("a", 1).apply()
        assertEquals(1, storage.settings.getInt("a", 0))
        assertEquals(0, phone.launch().settings.getInt("a", 0))

        storage.flush()
        assertEquals(1, phone.launch().settings.getInt("a", 0))
        val written = phone.storedBytes()
        waiting.forEach { it.run() }
        assertArrayEquals("nothing left to write", written, phone.storedBytes())
    }

    @Test
    fun `a commit takes earlier applied changes along`() {
        val phone = phone()
        val storage = phone.launch { }
        storage.settings.edit().putInt("a", 1).apply()
        assertTrue(storage.save("b", "2"))
        phone.launch().assertHolds(mapOf("b" to "2"), emptyMap(), mapOf("a" to 1))

        // Also when the commit itself changes nothing
        storage.settings.edit().putInt("a", 2).apply()
        assertTrue(storage.save("b", "2"))
        assertEquals(2, phone.launch().settings.getInt("a", 0))
    }

    @Test
    fun `the file has the same size whatever is stored, and nothing of it in the clear`() {
        val phone = phone()
        val storage = phone.launch()
        storage.save("password_hash", "a")
        val size = phone.storedBytes()!!.size
        storage.decoy.edit().putString("decoy_password_hash", "plaintext-marker").commit()
        repeat(40) { storage.save("wallet_meta_$it", "m".repeat(2000)) }
        assertEquals(size, phone.storedBytes()!!.size)
        val text = String(phone.storedBytes()!!, Charsets.ISO_8859_1)
        assertFalse("password_hash" in text || "plaintext-marker" in text)

        storage.save("big", "b".repeat(StorageContents.MIN_SIZE))
        assertEquals(size + StorageContents.MIN_SIZE, phone.storedBytes()!!.size)
        assertEquals(StorageContents.MIN_SIZE, phone.launch().main.getString("big", "")!!.length)
    }

    @Test
    fun `contents of every size and type survive encoding`() {
        for (length in listOf(0, 1, 1000, StorageContents.MIN_SIZE - 40, StorageContents.MIN_SIZE, 1_000_000)) {
            val contents = StorageContents(
                mapOf(StorageSection.MAIN to main + ("x" to "é".repeat(length / 2)), StorageSection.SETTINGS to settings),
                untouchedImport = length % 2 == 0
            )
            assertEquals(contents, StorageContents.decode(contents.encode()))
        }
        assertThrows(IOException::class.java) { StorageContents.decode(ByteArray(100)) }
        assertFalse("never prints what it holds", "Sävings" in StorageContents(mapOf(StorageSection.MAIN to main)).toString())
    }

    @Test
    fun `a crash at any step of a save leaves the old data or the new`() {
        var step = 0
        do {
            val phone = phone()
            phone.launch().save("a", "1")
            val storage = phone.launch().apply { open() }
            phone.crashBefore(++step)
            val crashed = crashes { storage.save("a", "2") }
            phone.noCrash()

            val value = phone.launch().main.getString("a", null)
            assertTrue("step $step gave $value", if (crashed) value == "1" || value == "2" else value == "2")
        } while (crashed)
        assertTrue(step > 1)
    }

    @Test
    fun `a file cut short while it was written is ignored and replaced`() {
        val phone = phone()
        phone.launch().save("a", "1")
        val unfinished = File(phone.directory, "storage.bin.new").apply { writeText("half a file") }
        val storage = phone.launch()
        assertEquals("1", storage.main.getString("a", null))
        assertTrue(storage.save("a", "2"))
        assertFalse(unfinished.exists())
        assertEquals("2", phone.launch().main.getString("a", null))
    }

    // ==================== When it can't be opened ====================

    @Test
    fun `a damaged file or a lost key is reported and nothing is changed`() {
        val damages = listOf<Pair<Problem, (Phone) -> Unit>>(
            Problem.UNREADABLE to { it.damage { bytes -> bytes[bytes.size / 2]++ } },
            Problem.UNREADABLE to { it.damage { bytes -> bytes[0]++ } },
            Problem.UNREADABLE to { File(it.directory, "storage.bin").writeBytes(ByteArray(0)) },
            Problem.UNREADABLE to { File(it.directory, "storage.bin").writeBytes(it.storedBytes()!!.copyOf(1000)) },
            Problem.KEYSTORE to { it.keystore.remove(StorageKey.OWN) },
            Problem.KEYSTORE to { it.keystore[StorageKey.OWN] = Phone.randomBytes(32) },
            Problem.KEYSTORE to { it.brokenKeys += StorageKey.OWN }
        )
        for ((problem, damage) in damages) {
            val phone = phone()
            phone.launch().save("a", "b")
            damage(phone)
            val before = phone.storedBytes()
            assertUnavailable(problem, phone.launch())
            assertArrayEquals(before, phone.storedBytes())
        }
    }

    private fun Phone.damage(change: (ByteArray) -> Unit) =
        File(directory, "storage.bin").writeBytes(storedBytes()!!.also(change))

    @Test
    fun `an unexpected failure is reported like any other`() {
        for (phone in listOf(phone().apply { launch().save("a", "b") }, oldRelease())) {
            phone.keystoreFailure = { IllegalStateException() }
            phone.brokenKeys += StorageKey.entries
            assertUnavailable(Problem.UNREADABLE, phone.launch())
        }
    }

    @Test
    fun `trying again works once the Keystore does`() {
        val phone = phone()
        phone.launch().save("a", "b")
        phone.brokenKeys += StorageKey.OWN
        val storage = phone.launch()
        assertUnavailable(Problem.KEYSTORE, storage)

        phone.brokenKeys.clear()
        storage.open()
        assertEquals("b", storage.main.getString("a", null))
    }

    // ==================== Taking over from older releases ====================

    @Test
    fun `an older release's data is imported whole, without its fillers`() {
        val phone = oldRelease()
        val storage = phone.launch()
        storage.assertHolds()
        assertEquals("the old files stay for now", 3, phone.legacyFiles.size)
        assertEquals(setOf(StorageKey.OWN, StorageKey.LEGACY), phone.wrappedWith())
    }

    @Test
    fun `the next launch deletes the old files and key`() {
        val phone = oldRelease()
        phone.launch().open()

        phone.launch().assertHolds()
        assertTrue(phone.legacyFiles.isEmpty())
        assertEquals(setOf(StorageKey.OWN), phone.keystore.keys)
        assertEquals(setOf(StorageKey.OWN), phone.wrappedWith())
        phone.launch().assertHolds()
    }

    @Test
    fun `the first change deletes the old files and keeps the old key for a launch`() {
        val phone = oldRelease()
        val storage = phone.launch()
        storage.open()
        assertTrue("writing what is there already is no change", storage.save("wallet_key_1", "x".repeat(700)))
        assertEquals(3, phone.legacyFiles.size)

        assertTrue(storage.save("new", "wallet"))
        assertTrue(phone.legacyFiles.isEmpty())
        assertEquals(setOf(StorageKey.OWN, StorageKey.LEGACY), phone.keystore.keys)

        phone.launch().assertHolds(main + ("new" to "wallet"))
        assertEquals(setOf(StorageKey.OWN), phone.keystore.keys)
    }

    @Test
    fun `a new Keystore key that didn't survive the restart costs nothing`() {
        for (change in listOf(false, true)) {
            val phone = oldRelease()
            phone.launch().run { open(); if (change) save("new", "wallet") }
            phone.keystore.remove(StorageKey.OWN)

            val expected = if (change) main + ("new" to "wallet") else main
            phone.launch().assertHolds(expected)
            assertTrue(phone.legacyFiles.isEmpty())
            // The replacement has to prove itself over a restart as well
            assertEquals(setOf(StorageKey.OWN, StorageKey.LEGACY), phone.keystore.keys)
            phone.launch().assertHolds(expected)
            assertEquals(setOf(StorageKey.OWN), phone.keystore.keys)
            phone.launch().assertHolds(expected)
        }
    }

    @Test
    fun `old files that can't be deleted never undo a later change`() {
        for (file in listOf(Phone.MAIN_FILE, Phone.DECOY_FILE, Phone.SETTINGS_FILE)) {
            val phone = oldRelease()
            phone.undeletable += file
            phone.launch().run { open(); assertTrue(save("new", "wallet")) }
            assertTrue(phone.legacyFiles.isNotEmpty())

            phone.launch().assertHolds(main + ("new" to "wallet"))
            phone.undeletable.clear()
            phone.launch().assertHolds(main + ("new" to "wallet"))
            assertTrue(phone.legacyFiles.isEmpty())
        }
    }

    @Test
    fun `an old file that can't be deleted costs neither the decoy vault nor the settings`() {
        for (file in listOf(Phone.MAIN_FILE, Phone.DECOY_FILE, Phone.SETTINGS_FILE)) {
            val phone = oldRelease()
            phone.undeletable += file
            repeat(4) { phone.launch().assertHolds(message = "$file, launch $it") }
            phone.undeletable.clear()
            repeat(2) { phone.launch().assertHolds() }
            assertTrue(phone.legacyFiles.isEmpty())
        }
    }

    @Test
    fun `a changed file that can't be opened for a while isn't replaced by the old ones`() {
        // Failing and working again are the same step here
        val failures = listOf<(Phone) -> Unit>(
            { it.fileUnreadable = !it.fileUnreadable },
            { it.damage { bytes -> bytes[bytes.size / 2] = (bytes[bytes.size / 2].toInt() xor 1).toByte() } }
        )
        for (failOrRecover in failures) {
            val phone = oldRelease()
            phone.undeletable += Phone.MAIN_FILE
            phone.launch().run { open(); assertTrue(save("new", "wallet")) }

            failOrRecover(phone)
            val before = phone.storedBytes()
            assertUnavailable(Problem.UNREADABLE, phone.launch())
            assertArrayEquals(before, phone.storedBytes())

            failOrRecover(phone)
            phone.launch().assertHolds(main + ("new" to "wallet"))
        }
    }

    @Test
    fun `an import that can't be written or read changes nothing and works later`() {
        val failures = listOf<Triple<Problem, (Phone) -> Unit, (Phone) -> Unit>>(
            Triple(Problem.CANNOT_WRITE, { it.diskFull = true }, { it.diskFull = false }),
            Triple(Problem.KEYSTORE, { it.brokenKeys += StorageKey.LEGACY }, { it.brokenKeys.clear() }),
            Triple(Problem.KEYSTORE, { it.brokenKeys += StorageKey.OWN }, { it.brokenKeys.clear() })
        )
        for ((problem, breakIt, repair) in failures) {
            val phone = oldRelease()
            val before = LinkedHashMap(phone.legacyFiles)
            breakIt(phone)
            val storage = phone.launch()
            assertUnavailable(problem, storage)
            assertEquals(before, phone.legacyFiles)

            repair(phone)
            storage.assertHolds()
            assertEquals("a retry is not a later launch", 3, phone.legacyFiles.size)
            assertTrue(StorageKey.LEGACY in phone.keystore)
        }
    }

    @Test
    fun `a new file that can't be opened is imported again while the old files are there`() {
        val phone = oldRelease()
        phone.launch().open()
        phone.damage { it[it.size / 2]++ }
        phone.launch().assertHolds()
        assertEquals(3, phone.legacyFiles.size)
        phone.launch().assertHolds()
        assertTrue(phone.legacyFiles.isEmpty())
    }

    @Test
    fun `a complete import doesn't need the old files any more`() {
        val phone = oldRelease()
        phone.launch().open()
        phone.keystore.remove(StorageKey.LEGACY)
        phone.launch().assertHolds()
    }

    @Test
    fun `entries lost to the old release are left out, but not its password record`() {
        val lost = TinkFile(Phone.MAIN_FILE).apply { put("lost", "x") }.raw(null).filterKeys { !it.startsWith("__androidx") }
        val phone = oldRelease()
        phone.legacyFiles[Phone.MAIN_FILE] = phone.legacyFiles.getValue(Phone.MAIN_FILE) + lost
        phone.launch().assertHolds()

        val withoutRecord = phone().apply { installOldRelease(main - "password_hash", decoy, settings) }
        withoutRecord.legacyFiles[Phone.MAIN_FILE] = withoutRecord.legacyFiles.getValue(Phone.MAIN_FILE) + lost
        assertUnavailable(Problem.UNREADABLE, withoutRecord.launch())
    }

    @Test
    fun `a damaged decoy or settings file doesn't keep the main vault from opening`() {
        val nameKeyset = "__androidx_security_crypto_encrypted_prefs_key_keyset__"
        val damages = listOf<Phone.(String) -> Unit>(
            // Two threads made the keysets at once: the entries need the one that was overwritten
            { file ->
                val entries = legacyFiles.getValue(file).filterKeys { !it.startsWith("__androidx") }
                legacyFiles[file] = entries + TinkFile(file).raw(::wrapKeyset)
            },
            { file -> legacyFiles[file] = legacyFiles.getValue(file) - nameKeyset },
            { file -> legacyFiles[file] = legacyFiles.getValue(file) + (nameKeyset to "not hex") },
            { file ->
                val keyset = legacyFiles.getValue(file).getValue(nameKeyset) as String
                val altered = StringBuilder(keyset).also { it[60] = if (it[60] == '0') '1' else '0' }.toString()
                legacyFiles[file] = legacyFiles.getValue(file) + (nameKeyset to altered)
            },
            { file -> damaged += file }
        )
        for ((index, damage) in damages.withIndex()) {
            for (file in listOf(Phone.DECOY_FILE, Phone.SETTINGS_FILE)) {
                val phone = oldRelease().apply { damage(file) }
                repeat(3) {
                    phone.launch().assertHolds(
                        decoy = if (file == Phone.DECOY_FILE) emptyMap() else decoy,
                        settings = if (file == Phone.SETTINGS_FILE) emptyMap() else settings,
                        message = "damage $index, $file, launch $it"
                    )
                }
                assertTrue(phone.legacyFiles.isEmpty())
            }
            val phone = oldRelease().apply { damage(Phone.MAIN_FILE) }
            val before = LinkedHashMap(phone.legacyFiles)
            assertThrows("damage $index", StorageUnavailableException::class.java) { phone.launch().open() }
            assertEquals(before, phone.legacyFiles)
        }
    }

    @Test
    fun `an old file that can't be read for a while costs nothing`() {
        for (file in listOf(Phone.MAIN_FILE, Phone.DECOY_FILE, Phone.SETTINGS_FILE)) {
            // At the import: it waits, since a file left out would be deleted with the others
            val phone = oldRelease()
            val before = LinkedHashMap(phone.legacyFiles)
            phone.unreadable += file
            val storage = phone.launch()
            assertUnavailable(Problem.UNREADABLE, storage)
            assertEquals(before, phone.legacyFiles)
            assertNull(phone.storedBytes())
            phone.unreadable.clear()
            storage.assertHolds(message = "$file, trying again")

            // At the launch after it: the import was complete
            phone.unreadable += file
            phone.launch().run {
                assertHolds(message = "$file, next launch")
                assertTrue(save("new", "wallet"))
            }
            phone.unreadable.clear()
            phone.launch().assertHolds(main + ("new" to "wallet"), message = "$file, launch after")
            assertTrue(phone.legacyFiles.isEmpty())
        }
    }

    @Test
    fun `a complete import is never replaced by old files that have lost something since`() {
        val lost = TinkFile(Phone.MAIN_FILE).apply { put("lost", "x") }.raw(null).filterKeys { !it.startsWith("__androidx") }
        val losses = listOf<Phone.() -> Unit>(
            { damaged += Phone.DECOY_FILE },
            { damaged += Phone.SETTINGS_FILE },
            { legacyFiles.remove(Phone.DECOY_FILE) },
            { legacyFiles.remove(Phone.SETTINGS_FILE) },
            { // One entry can't be decrypted any more, the password record can
                val file = TinkFile(Phone.MAIN_FILE).apply { putAll(main - "wallet_key_1") }.raw(::wrapKeyset)
                legacyFiles[Phone.MAIN_FILE] = file + lost
            }
        )
        for ((index, lose) in losses.withIndex()) {
            val phone = oldRelease()
            phone.launch().open()
            phone.lose()
            phone.launch().run {
                assertHolds(message = "loss $index")
                assertTrue(save("new", "wallet"))
            }
            repeat(2) { phone.launch().assertHolds(main + ("new" to "wallet"), message = "loss $index, launch $it") }
            assertTrue(phone.legacyFiles.isEmpty())
        }
    }

    @Test
    fun `old files that hold more by the next launch are imported again`() {
        val phone = oldRelease()
        val complete = phone.legacyFiles.getValue(Phone.DECOY_FILE)
        phone.legacyFiles.remove(Phone.DECOY_FILE)
        phone.launch().assertHolds(decoy = emptyMap())
        phone.legacyFiles[Phone.DECOY_FILE] = complete
        repeat(3) { phone.launch().assertHolds() }
        assertTrue(phone.legacyFiles.isEmpty())
    }

    @Test
    fun `an old key that can't be deleted never keeps the app from starting`() {
        for (failure in keystoreFailures) {
            val phone = oldRelease()
            phone.keyDeletionFailure = failure
            repeat(3) { phone.launch().assertHolds() }
            phone.keyDeletionFailure = null
            phone.launch().assertHolds()
            assertEquals(setOf(StorageKey.OWN), phone.keystore.keys)
        }
    }

    // What a Keystore documents, and what some phones' throw as well
    private val keystoreFailures = listOf<() -> Exception>({ KeyStoreException("busy") }, { IllegalStateException("busy") })

    @Test
    fun `an old release that was never set up leaves nothing`() {
        val phone = phone().apply { installOldRelease(emptyMap()) }
        assertFalse(phone.launch().hasData())
    }

    @Test
    fun `an old release without its decoy or settings file is imported`() {
        val phone = oldRelease()
        phone.legacyFiles.remove(Phone.DECOY_FILE)
        phone.legacyFiles.remove(Phone.SETTINGS_FILE)
        repeat(3) { phone.launch().assertHolds(main, emptyMap(), emptyMap()) }
        assertEquals(setOf(StorageKey.OWN), phone.keystore.keys)
    }

    @Test
    fun `leftovers without the main vault's file count as data to wipe`() {
        val phone = oldRelease()
        phone.legacyFiles.remove(Phone.MAIN_FILE)
        assertTrue(phone.launch().hasData())
        assertFalse(phone.launch().main.contains("password_hash"))
    }

    @Test
    fun `a crash at any step of the import, the next launch or the first change loses nothing`() {
        val expected = main + ("new" to "wallet")
        // What the process that dies is doing: importing and then making a change, or the launch after
        val scenarios = listOf<(Phone) -> Unit>(
            { it.launch().run { open(); save("new", "wallet") } },
            { it.launch().open(); it.launch().run { open(); save("new", "wallet") } }
        )
        for ((index, scenario) in scenarios.withIndex()) {
            var step = 0
            do {
                val phone = oldRelease()
                phone.crashBefore(++step)
                val crashed = crashes { scenario(phone) }
                phone.noCrash()

                val where = "scenario $index, step $step"
                val storage = phone.launch()
                val saved = storage.main.contains("new")
                assertTrue(where, crashed || saved)
                storage.assertHolds(if (saved) expected else main, message = where)

                // And it goes on from there: the change is made, and the old release's traces end
                assertTrue(where, storage.save("new", "wallet"))
                phone.launch().assertHolds(expected, message = where)
                phone.launch().assertHolds(expected, message = where)
                assertTrue(where, phone.legacyFiles.isEmpty())
                assertEquals(where, setOf(StorageKey.OWN), phone.keystore.keys)
                assertEquals(where, setOf(StorageKey.OWN), phone.wrappedWith())
            } while (crashed)
            assertTrue("scenario $index has steps", step > 10)
        }
    }

    @Test
    fun `crashing again and again still loses nothing`() {
        for (first in 1..25) for (second in 1..12) {
            val phone = oldRelease()
            phone.crashBefore(first)
            crashes { phone.launch().open() }
            phone.crashBefore(second)
            crashes { phone.launch().open() }
            phone.noCrash()
            phone.launch().assertHolds(message = "crashes before steps $first and $second")
        }
    }

    // ==================== Wiping ====================

    @Test
    fun `a wipe leaves no data, key, old file or marker`() {
        for (opened in listOf(true, false)) {
            val phone = oldRelease()
            val storage = phone.launch()
            if (opened) storage.open()
            var restRan = false
            storage.wipe { restRan = true }

            assertTrue(restRan)
            assertFalse(storage.hasData())
            assertTrue(phone.keystore.isEmpty() && phone.legacyFiles.isEmpty())
            assertEquals(emptyList<String>(), phone.directory.list()!!.toList())

            assertTrue("the app can be set up again", storage.save("password_hash", "new"))
            phone.launch().assertHolds(mapOf("password_hash" to "new"), emptyMap(), emptyMap())
        }
    }

    @Test
    fun `a wipe works on storage that can't be opened and on a full disk`() {
        val phone = phone()
        phone.launch().save("a", "b")
        phone.brokenKeys += StorageKey.OWN
        phone.diskFull = true
        val storage = phone.launch()
        assertUnavailable(Problem.KEYSTORE, storage)
        storage.wipe { }
        assertFalse(storage.hasData())
        assertNull(phone.storedBytes())
    }

    @Test
    fun `a wipe destroys the data whatever the Keystore does, and goes on until the keys are gone`() {
        for (failure in keystoreFailures) for (imported in listOf(true, false)) {
            val phone = oldRelease()
            if (imported) repeat(2) { phone.launch().open() }
            val storage = phone.launch().apply { open() }
            phone.keyDeletionFailure = failure
            var restRan = false
            storage.wipe { restRan = true }

            assertTrue(restRan)
            assertFalse(storage.hasData())
            assertNull(phone.storedBytes())
            assertTrue(phone.legacyFiles.isEmpty())
            assertTrue("the next launch finishes it", phone.launch().run { !hasData() && wipeInterrupted })

            phone.keyDeletionFailure = null
            phone.launch().run { open(); wipe { }; assertFalse(wipeInterrupted) }
            assertTrue(phone.keystore.isEmpty())
        }
    }

    @Test
    fun `what is saved after a wipe never brings the wiped data back`() {
        val phone = phone()
        val storage = phone.launch()
        storage.save("password_hash", "old")
        val copy = phone.storedBytes()!!
        phone.keyDeletionFailure = { IllegalStateException("busy") }
        storage.wipe { }
        phone.keyDeletionFailure = null

        assertTrue(storage.settings.edit().putString("theme_mode", "dark").commit())
        phone.launch().assertHolds(emptyMap(), emptyMap(), mapOf("theme_mode" to "dark"))
        // The key that outlived the wipe is gone as well, and with it any copy of the file
        File(phone.directory, "storage.bin").writeBytes(copy)
        assertUnavailable(Problem.KEYSTORE, phone.launch())
    }

    @Test
    fun `a failed save doesn't end an unfinished wipe`() {
        val phone = phone()
        val storage = phone.launch()
        storage.save("a", "b")
        assertThrows(IllegalStateException::class.java) { storage.wipe { throw IllegalStateException() } }
        phone.writesGoWrong = true
        assertFalse(storage.save("password_hash", "new"))
        assertTrue(phone.launch().wipeInterrupted)
    }

    @Test
    fun `a change waiting to be written doesn't outlive a wipe`() {
        val phone = phone()
        val waiting = ArrayList<Runnable>()
        val storage = phone.launch(waiting::add)
        storage.save("a", "b")
        storage.settings.edit().putInt("x", 1).apply()
        storage.wipe { }
        waiting.forEach { it.run() }
        assertNull(phone.storedBytes())
    }

    @Test
    fun `a wipe cut short at any step never brings data back`() {
        for (imported in listOf(false, true)) {
            var step = 0
            do {
                val phone = oldRelease()
                if (imported) phone.launch().open()
                val storage = phone.launch()
                phone.crashBefore(++step)
                var restRan = false
                val crashed = crashes { storage.wipe { restRan = true } }
                phone.noCrash()

                val where = "imported $imported, step $step"
                val next = phone.launch()
                if (crashed && step == 1) {
                    next.assertHolds(message = "$where: not started, so nothing is lost")
                } else {
                    assertTrue(where, next.main.all.isEmpty() && next.decoy.all.isEmpty() && next.settings.all.isEmpty())
                    assertTrue("$where: the rest ran, or is known to be missing", restRan || next.wipeInterrupted)
                    next.wipe { }
                    assertFalse(where, next.wipeInterrupted)
                    assertTrue(where, phone.keystore.isEmpty() && phone.legacyFiles.isEmpty())

                    // A vault set up afterwards is safe from the wipe
                    assertTrue(where, next.save("password_hash", "new"))
                    phone.launch().assertHolds(mapOf("password_hash" to "new"), emptyMap(), emptyMap(), where)
                }
            } while (crashed)
            assertTrue(step > 5)
        }
    }

    @Test
    fun `a wipe whose rest failed is known to be unfinished until something is saved`() {
        val phone = phone()
        val storage = phone.launch()
        storage.save("a", "b")
        assertThrows(IllegalStateException::class.java) { storage.wipe { throw IllegalStateException() } }
        assertTrue(phone.launch().wipeInterrupted)

        assertTrue(storage.save("password_hash", "new"))
        assertFalse(phone.launch().wipeInterrupted)
        assertEquals("new", phone.launch().main.getString("password_hash", null))
    }

    private fun crashes(block: () -> Unit): Boolean = try {
        block()
        false
    } catch (_: Crash) {
        true
    }
}
