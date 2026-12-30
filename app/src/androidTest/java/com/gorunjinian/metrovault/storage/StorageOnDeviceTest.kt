@file:Suppress("DEPRECATION") // security-crypto, which wrote the files under test

package com.gorunjinian.metrovault.storage

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.gorunjinian.metrovault.core.crypto.FingerprintSettings
import com.gorunjinian.metrovault.core.crypto.KeyDerivation
import com.gorunjinian.metrovault.core.storage.AndroidStorageKeys
import com.gorunjinian.metrovault.core.storage.AppStorage
import com.gorunjinian.metrovault.core.storage.DamagedFileException
import com.gorunjinian.metrovault.core.storage.LegacyStorage
import com.gorunjinian.metrovault.core.storage.PasswordHash
import com.gorunjinian.metrovault.core.storage.PreferenceFiles
import com.gorunjinian.metrovault.core.storage.SecureStorage
import com.gorunjinian.metrovault.core.storage.StorageFile
import com.gorunjinian.metrovault.core.storage.StorageKey
import com.gorunjinian.metrovault.core.storage.StorageUnavailableException
import com.gorunjinian.metrovault.core.storage.parsePreferences
import com.gorunjinian.metrovault.data.model.WalletMetadata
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
import javax.crypto.KeyGenerator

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
        for (name in LegacyStorage.FILES.values + "biometric_prefs") context.deleteSharedPreferences(name)
        fingerprintKeys().forEach { keystore().deleteEntry(it) }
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

    private fun keystore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun aliases() = keystore().aliases().toList().filter { alias -> StorageKey.entries.any { it.alias == alias } }

    private fun fingerprintKeys() = keystore().aliases().toList().filter { it.startsWith("biometric_key") }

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
    fun anOldFileThatFailedToLoadIsReadOnceItCanBe() {
        for (name in LegacyStorage.FILES.values) {
            installOldRelease()
            val file = File(preferences, "$name.xml")
            val bytes = file.readBytes()
            context.deleteSharedPreferences(name)
            assertTrue(file.mkdir()) // reading it fails, and Android keeps an empty map for it
            val storage = launch()
            repeat(2) { assertThrows(name, StorageUnavailableException::class.java) { storage.open() } }
            assertFalse(File(context.noBackupFilesDir, StorageFile.FILE_NAME).exists())

            assertTrue(file.delete())
            file.writeBytes(bytes)
            storage.assertHoldsEverything() // "Try again", in the same process
            clean()
        }
    }

    @Test
    fun aPreferenceFileIsReadAsAndroidReadsItOrNotAtAll() {
        installOldRelease()
        context.getSharedPreferences("biometric_prefs", Context.MODE_PRIVATE).edit()
            .putString("encrypted_pass", "a&b<c>\"d\"\nü").putInt("slot_version", 2).commit()
        for (name in LegacyStorage.FILES.values + "biometric_prefs") {
            val bytes = File(preferences, "$name.xml").readBytes()
            assertEquals(context.getSharedPreferences(name, Context.MODE_PRIVATE).all, parsePreferences(bytes))
            val end = String(bytes, Charsets.ISO_8859_1).indexOf("</map>") + "</map>".length
            for (cut in (0 until end).filter { it < 150 || it > end - 150 || it % 499 == 0 }) {
                assertThrows("$name cut at $cut", DamagedFileException::class.java) { parsePreferences(bytes.copyOf(cut)) }
            }
        }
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
    fun theOldFingerprintSlotMovesAndItsUnusedKeysGo() {
        // Without asking for a fingerprint, which the emulator may not have
        for (alias in listOf("biometric_key_main", "biometric_key_decoy", "biometric_key")) {
            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
                init(
                    KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .build()
                )
            }.generateKey()
        }
        launch().settings.edit().putString("biometric_target", "decoy").putBoolean("biometrics_enabled", true).commit()
        context.getSharedPreferences("biometric_prefs", Context.MODE_PRIVATE).edit()
            .putString("encrypted_pass_decoy", "ciphertext").putString("iv_decoy", "iv").commit()

        val storage = launch()
        SecureStorage(context, { storage }).takeOverFingerprintSlot()
        val slot = FingerprintSettings.read(launch().settings.all)!!
        assertEquals("ciphertext", slot.ciphertext)
        assertEquals("biometric_key_decoy", slot.keyAlias)
        assertEquals(listOf("biometric_key_decoy"), fingerprintKeys())
        assertFalse(File(preferences, "biometric_prefs.xml").exists())
    }

    @Test
    fun aVaultIsSealedAtItsFirstUnlock() {
        val password = "a password"
        val salt = ByteArray(32) { 5 }
        val masterKey = KeyDerivation.pbkdf2(password, salt, 600_000)
        val record = PasswordHash(KeyDerivation.deriveVerifier(masterKey), salt, 600_000).toStorageString()
        launch().main.edit().putString("password_hash", record).putStringSet("wallet_ids", setOf("1"))
            .putString("wallet_meta_1", WalletMetadata("1", "Savings", "m/84'/0'/0'", "00c0ffee", false, 1L).toJson()).commit()

        val app = launch()
        val storage = SecureStorage(context, { app })
        try {
            assertTrue(storage.verifyPassword(password).success)
            assertEquals(listOf("Savings"), storage.loadAllWalletMetadata(false).map { it.name })
        } finally {
            storage.clearSession()
        }
        val stored = launch()
        assertEquals(setOf("password_hash", "duress_password_hash", "vault"), stored.main.all.keys)
        assertEquals(setOf("decoy_password_hash", "vault"), stored.decoy.all.keys)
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
