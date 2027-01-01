package com.gorunjinian.metrovault.storage

import android.content.Context
import com.gorunjinian.metrovault.core.crypto.SessionKeyManager
import com.gorunjinian.metrovault.core.storage.SecureStorage
import com.gorunjinian.metrovault.core.storage.StorageKey
import com.gorunjinian.metrovault.core.storage.StorageUnavailableException
import com.gorunjinian.metrovault.data.model.DerivationPaths
import com.gorunjinian.metrovault.data.model.WalletKeys
import com.gorunjinian.metrovault.data.model.WalletMetadata
import com.gorunjinian.metrovault.feature.auth.storageProblemMessage
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/**
 * What [SecureStorage] wipes at startup, and above all what it doesn't. The JVM has no Android
 * Keystore, so the fingerprint keys can't be deleted here and every wipe ends as an unfinished one.
 */
class SecureStorageWipeTest {

    private val phone = Phone()
    private val context = RamContext(phone.dataDirectory)

    @After
    fun close() = phone.close()

    private fun launch() = SecureStorage(context, { phone.launch() })

    private fun plain(name: String) = context.getSharedPreferences(name, Context.MODE_PRIVATE)

    @Test
    fun `a new install is left alone`() {
        assertFalse(launch().wipeResidueIfUnprovisioned())
        assertEquals(emptyList<String>(), phone.directory.list()!!.toList())
    }

    @Test
    fun `an older release's vault is taken over, not wiped`() {
        phone.installOldRelease(mapOf("password_hash" to "record"), settings = mapOf("theme_mode" to "dark"))
        repeat(3) {
            val storage = launch()
            assertFalse(storage.wipeResidueIfUnprovisioned())
            assertTrue(storage.hasMainPassword())
        }
    }

    @Test
    fun `storage that can't be opened is never wiped`() {
        phone.installOldRelease(mapOf("password_hash" to "record"))
        plain("login_attempts").edit().putInt("failed_attempts", 1).commit()
        fun assertKept() {
            assertThrows(StorageUnavailableException::class.java) { launch().wipeResidueIfUnprovisioned() }
            assertThrows(StorageUnavailableException::class.java) { launch().hasMainPassword() }
            phone.brokenKeys.clear()
            assertTrue(launch().hasMainPassword())
            assertEquals(1, plain("login_attempts").getInt("failed_attempts", 0))
        }
        phone.brokenKeys += StorageKey.LEGACY
        assertKept()

        repeat(2) { launch().hasMainPassword() } // now only the new file is left
        assertTrue(phone.legacyFiles.isEmpty())
        phone.brokenKeys += StorageKey.OWN
        assertKept()
    }

    @Test
    fun `data without a main password is wiped`() {
        val leftovers = listOf<() -> Unit>(
            { phone.launch().settings.edit().putString("theme_mode", "dark").commit() },
            { phone.launch().decoy.edit().putString("decoy_password_hash", "record").commit() },
            { plain("biometric_prefs").edit().putString("slot", "x").commit() },
            { plain("login_attempts").edit().putInt("failed_attempts", 1).commit() }
        )
        for (leave in leftovers) {
            leave()
            assertTrue(launch().wipeResidueIfUnprovisioned())
            assertFalse(phone.launch().hasData())
            assertTrue(plain("biometric_prefs").all.isEmpty() && plain("login_attempts").all.isEmpty())
        }
    }

    @Test
    fun `a wipe deletes every file, and stays marked until all of it succeeded`() {
        phone.installOldRelease(mapOf("password_hash" to "record"))
        val storage = launch().apply { hasMainPassword() }
        val files = listOf("shared_prefs/a.xml", "shared_prefs/a.xml.bak", "files/b", "cache/c/d", "no_backup/e")
            .map { File(phone.dataDirectory, it).apply { parentFile!!.mkdirs(); writeText("x") } }
        storage.wipeAllData()

        assertFalse(storage.hasMainPassword())
        assertEquals(emptyList<File>(), files.filter { it.exists() })
        assertEquals(listOf("storage.wipe"), phone.directory.list()!!.toList())
        assertTrue(phone.keystore.isEmpty())
        assertTrue("the next launch finishes it", launch().wipeResidueIfUnprovisioned())
    }

    @Test
    fun `a duress unlock destroys the vaults and its session leaves nothing on disk`() {
        val storage = launch()
        assertTrue(storage.setMainPassword("main password"))
        assertTrue(storage.verifyPassword("main password").success)
        assertTrue(storage.setDuressPassword("duress password").first)
        assertTrue(phone.launch().main.contains("password_hash"))
        assertTrue(storage.verifyPassword("duress password").isDuress)

        storage.enterDuressSession()
        try {
            assertTrue(phone.keystore.isEmpty())
            assertFalse(phone.launch().hasData())
            assertTrue("the password just typed still works", storage.verifyPassword("duress password").success)
            assertFalse(storage.verifyPassword("main password").success)
            assertEquals(null, phone.storedBytes())
        } finally {
            storage.clearSession()
        }
        assertFalse(storage.hasMainPassword())
        assertFalse(launch().hasDecoyPassword())
    }

    @Test
    fun `a duress unlock destroys the vaults even when the Keystore fails in an unknown way`() {
        val storage = launch()
        assertTrue(storage.setMainPassword("main password"))
        assertTrue(storage.verifyPassword("main password").success)
        assertTrue(storage.setDuressPassword("duress password").first)
        phone.keyDeletionFailure = { IllegalStateException("busy") }
        storage.enterDuressSession()
        try {
            assertEquals(null, phone.storedBytes())
        } finally {
            storage.clearSession()
        }
        assertFalse(storage.hasMainPassword())
        assertFalse(storage.verifyPassword("main password").success)
        assertFalse(launch().hasMainPassword())
    }

    @Test
    fun `wallets and keys saved or deleted at the same moment all count`() {
        val app = phone.launch()
        val storages = List(2) { SecureStorage(context, { app }) } // the app has several as well
        assertTrue(storages[0].setMainPassword("main password"))
        assertTrue(storages[0].verifyPassword("main password").success)
        val pool = Executors.newFixedThreadPool(2)
        fun atOnce(change: (SecureStorage, String) -> Boolean) = pool
            .invokeAll(listOf("a", "b").mapIndexed { i, id -> Callable { change(storages[i], id) } })
            .forEach { assertTrue(it.get()) }
        fun wallet(id: String) = WalletMetadata(id, id, DerivationPaths.NATIVE_SEGWIT, "00000000", false, 1L)
        try {
            repeat(5) {
                atOnce { storage, id ->
                    storage.saveWalletMetadata(wallet(id), false) &&
                        storage.saveWalletKey(WalletKeys(id, "words", "seed", "00000000"), false)
                }
                assertEquals(setOf("a", "b"), storages[0].getWalletIds(false))
                assertEquals(setOf("a", "b"), storages[0].loadAllWalletKeys(false).map { it.keyId }.toSet())

                atOnce { storage, id -> storage.deleteWallet(id, false) && storage.deleteWalletKey(id, false) }
                assertEquals(emptySet<String>(), storages[0].getWalletIds(false))
                assertEquals(emptyList<WalletKeys>(), storages[0].loadAllWalletKeys(false))
            }
        } finally {
            pool.shutdown()
            SessionKeyManager.getInstance().clearSession()
        }
    }

    @Test
    fun `a key saved after the lock is reported as not saved`() {
        SessionKeyManager.getInstance().clearSession()
        assertFalse(launch().saveWalletKey(WalletKeys("a", "words", "seed", "00000000"), false))
        assertEquals(null, phone.storedBytes())
    }

    @Test
    fun `every storage problem has its own message`() {
        val messages = StorageUnavailableException.Problem.entries.map(::storageProblemMessage)
        assertEquals(messages.size, messages.distinct().size)
    }
}
