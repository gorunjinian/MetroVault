@file:Suppress("DEPRECATION") // security-crypto, which wrote the files under test

package com.gorunjinian.metrovault.storage

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.gorunjinian.metrovault.core.storage.AndroidStorageKeys
import com.gorunjinian.metrovault.core.storage.AppStorage
import com.gorunjinian.metrovault.core.storage.LegacyStorage
import com.gorunjinian.metrovault.core.storage.PreferenceFiles
import com.gorunjinian.metrovault.core.storage.SecureStorage
import com.gorunjinian.metrovault.core.storage.StorageFile
import com.gorunjinian.metrovault.core.storage.StorageKey
import com.gorunjinian.metrovault.core.storage.StorageUnavailableException
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.security.GeneralSecurityException
import java.security.KeyStore

/**
 * What the JVM tests take on trust: the real Android Keystore, files the real security-crypto
 * library wrote, and Android's file system.
 *
 * DELETES THE APP'S DATA, so it refuses to run on anything but an emulator.
 */
@RunWith(AndroidJUnit4::class)
class StorageOnDeviceTest {

    companion object {
        /** Before the class, not in [clean]: JUnit would still run that one after a failure in it. */
        @BeforeClass
        @JvmStatic
        fun onlyOnAnEmulator() = check(Build.HARDWARE == "ranchu") { "This test deletes the app's wallets" }
    }

    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val preferences = File(context.dataDir, "shared_prefs")

    private val mainEntries = mapOf(
        "password_hash" to "c2FsdA==:aGFzaA==:600000:2", "wallet_ids" to setOf("1", "ü"), "migration_version" to 2,
        "wallet_key_1" to "k".repeat(5000), "wallet_meta_1" to """{"name":"Sävings ₿ 🔑"}""", "empty" to "",
        "long" to Long.MIN_VALUE, "float" to 1.5f, "no" to false
    ) + (1..40).associate { "n".repeat(it) to "v".repeat(it) }
    private val decoyEntries = mapOf("decoy_password_hash" to "record")
    private val settingsEntries = mapOf("theme_mode" to "dark", "biometrics_enabled" to true)

    @Before
    @After
    fun clean() {
        for (name in LegacyStorage.FILES.values) context.deleteSharedPreferences(name)
        context.noBackupFilesDir.listFiles()!!.filter { it.name.startsWith("storage.") }.forEach { it.delete() }
        StorageKey.entries.forEach(AndroidStorageKeys::delete)
    }

    private fun launch() = AppStorage(
        StorageFile { context.noBackupFilesDir }, AndroidStorageKeys, LegacyStorage(PreferenceFiles(context), AndroidStorageKeys)
    )

    private fun oldFile(name: String): SharedPreferences = EncryptedSharedPreferences.create(
        context, name, MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )

    private fun installOldRelease() {
        for ((name, entries) in LegacyStorage.FILES.values.zip(listOf(mainEntries + ("~f_heartbeat" to "x"), decoyEntries, settingsEntries))) {
            val editor = oldFile(name).edit()
            for ((entry, value) in entries) when (value) {
                is String -> editor.putString(entry, value)
                is Set<*> -> editor.putStringSet(entry, value.map { it as String }.toSet())
                is Int -> editor.putInt(entry, value)
                is Long -> editor.putLong(entry, value)
                is Float -> editor.putFloat(entry, value)
                is Boolean -> editor.putBoolean(entry, value)
            }
            assertTrue(editor.commit())
        }
    }

    private fun aliases() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.aliases().toList()
        .filter { alias -> StorageKey.entries.any { it.alias == alias } }

    private fun AppStorage.assertHoldsEverything() {
        assertEquals(mainEntries, main.all)
        assertEquals(decoyEntries, decoy.all)
        assertEquals(settingsEntries, settings.all)
    }

    @Test
    fun filesOfTheRealLibraryAreImported() {
        installOldRelease()
        launch().assertHoldsEverything()
        assertTrue(File(preferences, "${LegacyStorage.MAIN_FILE}.xml").exists())

        launch().assertHoldsEverything()
        assertEquals(emptyList<String>(), preferences.list().orEmpty().filter { it.startsWith("metrovault_") })
        assertEquals(listOf(StorageKey.OWN.alias), aliases())

        val storage = launch().apply { assertHoldsEverything() }
        assertTrue(storage.main.edit().putString("new", "wallet").commit())
        assertEquals("wallet", launch().main.getString("new", null))
    }

    @Test
    fun anInterruptedOldSaveIsImportedFromItsBackup() {
        installOldRelease()
        val file = File(preferences, "${LegacyStorage.MAIN_FILE}.xml")
        val bytes = file.readBytes()
        context.deleteSharedPreferences(LegacyStorage.MAIN_FILE) // or Android answers from memory
        File(preferences, "${file.name}.bak").writeBytes(bytes)
        file.writeText("<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n  <string na")
        launch().assertHoldsEverything()
    }

    @Test
    fun aDamagedOldFileIsNotTakenForAnEmptyOne() {
        installOldRelease()
        val file = File(preferences, "${LegacyStorage.MAIN_FILE}.xml")
        val bytes = file.readBytes()
        context.deleteSharedPreferences(LegacyStorage.MAIN_FILE)
        file.writeBytes(bytes.copyOf(bytes.size / 2))
        assertThrows(StorageUnavailableException::class.java) { launch().open() }
        assertArrayEquals(bytes.copyOf(bytes.size / 2), file.readBytes())
    }

    @Test
    fun aLostKeystoreKeyIsReported() {
        launch().main.edit().putString("a", "b").commit()
        AndroidStorageKeys.delete(StorageKey.OWN)
        assertThrows(StorageUnavailableException::class.java) { launch().open() }
        assertTrue(File(context.noBackupFilesDir, StorageFile.FILE_NAME).exists())
    }

    @Test
    fun theKeystoreKeyBindsWhatItEncrypts() {
        val encrypted = AndroidStorageKeys.encrypt(StorageKey.OWN, ByteArray(32) { 7 }, "one".toByteArray())
        assertArrayEquals(ByteArray(32) { 7 }, AndroidStorageKeys.decrypt(StorageKey.OWN, encrypted, "one".toByteArray()))
        assertThrows(GeneralSecurityException::class.java) {
            AndroidStorageKeys.decrypt(StorageKey.OWN, encrypted, "two".toByteArray())
        }
        assertThrows(GeneralSecurityException::class.java) {
            AndroidStorageKeys.encrypt(StorageKey.LEGACY, ByteArray(1), ByteArray(0))
        }
        assertEquals("only the app's own key is ever made", listOf(StorageKey.OWN.alias), aliases())
    }

    @Test
    fun aDirectoryCanBeSynced() {
        // StorageFile.syncDirectory tolerates a failure; this says whether there is one
        FileChannel.open(context.noBackupFilesDir.toPath(), StandardOpenOption.READ).use { it.force(true) }
    }

    @Test
    fun aWipeFinishesAndLeavesNothing() {
        installOldRelease()
        val storage = launch()
        storage.open()
        SecureStorage(context, { storage }).run {
            assertTrue(hasMainPassword())
            wipeAllData()
            assertFalse(hasMainPassword())
            assertFalse("nothing is left for the next launch", wipeResidueIfUnprovisioned())
        }
        assertEquals(emptyList<String>(), aliases())
        assertEquals(emptyList<String>(), context.noBackupFilesDir.list()!!.toList())
        assertEquals(emptyList<String>(), preferences.list().orEmpty().toList())
    }
}
