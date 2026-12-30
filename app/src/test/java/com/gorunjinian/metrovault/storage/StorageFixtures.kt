package com.gorunjinian.metrovault.storage

import com.google.crypto.tink.Aead
import com.google.crypto.tink.Configuration
import com.google.crypto.tink.DeterministicAead
import com.google.crypto.tink.InsecureSecretKeyAccess
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.TinkProtoKeysetFormat
import com.google.crypto.tink.aead.AeadConfig
import com.google.crypto.tink.aead.PredefinedAeadParameters
import com.google.crypto.tink.daead.DeterministicAeadConfig
import com.google.crypto.tink.daead.PredefinedDeterministicAeadParameters
import com.gorunjinian.metrovault.core.storage.AppStorage
import com.gorunjinian.metrovault.core.storage.DamagedFileException
import com.gorunjinian.metrovault.core.storage.LegacyFiles
import com.gorunjinian.metrovault.core.storage.LegacyPreferencesDecoder
import com.gorunjinian.metrovault.core.storage.LegacyStorage
import com.gorunjinian.metrovault.core.storage.SealedStorage
import com.gorunjinian.metrovault.core.storage.StorageFile
import com.gorunjinian.metrovault.core.storage.StorageKey
import com.gorunjinian.metrovault.core.storage.StorageKeys
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.InvalidKeyException
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** The process dying. Not an Exception, so no code under test handles it. */
internal class Crash : Error("crash")

/**
 * A phone as storage sees it: disk, Keystore and an older release's files, all of which outlive
 * the app's process. [launch] starts a new process on it.
 *
 * Every operation that reaches any of them is a step. [crashBefore] kills the process when it is
 * about to take that step.
 */
internal class Phone : AutoCloseable {

    /** The app's data directory, and in it the one the storage file is in. */
    val dataDirectory: File = Files.createTempDirectory("metrovault-storage").toFile()
    val directory = File(dataDirectory, "no_backup").apply { mkdirs() }
    val keystore = HashMap<StorageKey, ByteArray>()
    val legacyFiles = LinkedHashMap<String, Map<String, Any>>()

    var steps = 0
        private set
    private var crashAt = Int.MAX_VALUE

    /** Keys the Keystore fails to use, and what else goes wrong. */
    val brokenKeys = HashSet<StorageKey>()
    var keystoreFailure: () -> Exception = { InvalidKeyException("Keystore is broken") }
    var keyDeletionFailure: (() -> Exception)? = null
    var diskFull = false

    /** The storage file can't be read for a while, or what is written comes back altered. */
    var fileUnreadable = false
    var writesGoWrong = false
    var undeletable = HashSet<String>()

    /** An older release's files whose contents are damaged, and those that can't be read for a while. */
    val damaged = HashSet<String>()
    val unreadable = HashSet<String>()

    fun crashBefore(step: Int) {
        steps = 0
        crashAt = step
    }

    fun noCrash() = crashBefore(Int.MAX_VALUE)

    private fun step(whenDying: () -> Unit = {}) {
        if (++steps == crashAt) {
            whenDying()
            throw Crash()
        }
    }

    /** A new process. Changes made with apply() are written at once unless [background] says otherwise. */
    fun launch(background: (Runnable) -> Unit = { it.run() }): AppStorage =
        AppStorage(file, keys, LegacyStorage(files, keys), background)

    val file = object : StorageFile({ directory }) {
        override fun write(storage: SealedStorage) {
            step()
            if (diskFull) throw IOException("No space left on device")
            step(whenDying = { File(directory, UNFINISHED_NAME).writeBytes(storage.toBytes().copyOf(1000)) })
            super.write(storage)
            step()
        }

        override fun readBack(written: File): ByteArray =
            super.readBack(written).also { if (writesGoWrong) it[it.size / 2]++ }

        override fun read(): SealedStorage {
            if (fileUnreadable) throw IOException("I/O error")
            return super.read()
        }

        override fun delete(): Boolean {
            step()
            return super.delete()
        }

        override fun markWipe() {
            step()
            if (diskFull) throw IOException("No space left on device")
            super.markWipe()
        }

        override fun unmarkWipe(): Boolean {
            step()
            return super.unmarkWipe()
        }
    }

    val keys = object : StorageKeys {
        private fun cipher(mode: Int, key: StorageKey, iv: ByteArray, associatedData: ByteArray): Cipher {
            if (key in brokenKeys) throw keystoreFailure()
            val secret = keystore[key] ?: throw InvalidKeyException("No $key key")
            return Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(mode, SecretKeySpec(secret, "AES"), GCMParameterSpec(128, iv))
                updateAAD(associatedData)
            }
        }

        override fun encrypt(key: StorageKey, plaintext: ByteArray, associatedData: ByteArray): ByteArray {
            step()
            if (key == StorageKey.OWN && key !in keystore) keystore[key] = randomBytes(32)
            val iv = randomBytes(12)
            return iv + cipher(Cipher.ENCRYPT_MODE, key, iv, associatedData).doFinal(plaintext)
        }

        override fun decrypt(key: StorageKey, encrypted: ByteArray, associatedData: ByteArray): ByteArray {
            step()
            return cipher(Cipher.DECRYPT_MODE, key, encrypted.copyOf(12), associatedData)
                .doFinal(encrypted, 12, encrypted.size - 12)
        }

        override fun delete(key: StorageKey) {
            step()
            keyDeletionFailure?.let { throw it() }
            keystore.remove(key)
        }
    }

    private val files = object : LegacyFiles {
        override fun exists(name: String) = name in legacyFiles

        override fun read(name: String): Map<String, *> {
            if (name in unreadable) throw IOException("I/O error")
            if (name in damaged) throw DamagedFileException("The preference file is damaged")
            return legacyFiles.getValue(name)
        }

        override fun delete(name: String): Boolean {
            step()
            if (name !in undeletable) legacyFiles.remove(name)
            return name !in legacyFiles
        }
    }

    /** Installs release 4.1.0 or older with these entries in its three files. */
    fun installOldRelease(
        main: Map<String, Any>,
        decoy: Map<String, Any> = emptyMap(),
        settings: Map<String, Any> = emptyMap()
    ) {
        keystore[StorageKey.LEGACY] = randomBytes(32)
        for ((name, entries) in listOf(MAIN_FILE to main, DECOY_FILE to decoy, SETTINGS_FILE to settings)) {
            legacyFiles[name] = TinkFile(name).apply { putAll(entries) }.raw(::wrapKeyset)
        }
    }

    fun wrapKeyset(keyset: ByteArray): ByteArray = keys.encrypt(StorageKey.LEGACY, keyset, ByteArray(0))

    /** A copy of everything the phone holds, to come back to with [restore]. */
    inner class Saved {
        private val stored = storedBytes()
        private val keys = HashMap(keystore)
        private val legacy = LinkedHashMap(legacyFiles)

        fun restore() {
            noCrash()
            directory.listFiles()!!.forEach { it.delete() }
            stored?.let { File(directory, StorageFile.FILE_NAME).writeBytes(it) }
            keystore.clear()
            keystore.putAll(keys)
            legacyFiles.clear()
            legacyFiles.putAll(legacy)
        }
    }

    /** Bytes of the storage file, or null when there is none. */
    fun storedBytes(): ByteArray? = File(directory, StorageFile.FILE_NAME).takeIf { it.exists() }?.readBytes()

    fun wrappedWith(): Set<StorageKey> = SealedStorage.parse(storedBytes()!!).wrappedKeys.keys

    override fun close() {
        dataDirectory.deleteRecursively()
    }

    companion object {
        const val MAIN_FILE = "metrovault_secure_prefs"
        const val DECOY_FILE = "metrovault_decoy_prefs"
        const val SETTINGS_FILE = "metrovault_settings"

        fun randomBytes(size: Int) = ByteArray(size).also { SecureRandom().nextBytes(it) }
    }
}

/**
 * An EncryptedSharedPreferences file as security-crypto 1.1.0 writes it, encrypted by Tink
 * itself. That class needs an Android Keystore, so its few lines of framing are repeated here;
 * the instrumented StorageOnDeviceTest reads files the class itself wrote.
 */
internal class TinkFile(private val name: String) {

    private val nameKeyset = KeysetHandle.generateNew(PredefinedDeterministicAeadParameters.AES256_SIV, tink)
    private val valueKeyset = KeysetHandle.generateNew(PredefinedAeadParameters.AES256_GCM, tink)
    private val entries = LinkedHashMap<String, String>()

    fun putAll(values: Map<String, Any?>) = values.forEach { (name, value) -> put(name, value) }

    fun put(entry: String, value: Any?) {
        val bytes = ByteArrayOutputStream()
        val out = DataOutputStream(bytes)
        fun text(text: String) {
            val utf8 = text.toByteArray()
            out.writeInt(utf8.size)
            out.write(utf8)
        }
        when (value) {
            null -> { out.writeInt(0); text("__NULL__") }
            is String -> { out.writeInt(0); text(value) }
            is Set<*> -> { out.writeInt(1); value.forEach { text(it as String) } }
            is Int -> { out.writeInt(2); out.writeInt(value) }
            is Long -> { out.writeInt(3); out.writeLong(value) }
            is Float -> { out.writeInt(4); out.writeFloat(value) }
            is Boolean -> { out.writeInt(5); out.writeBoolean(value) }
            else -> throw IllegalArgumentException()
        }
        val encryptedName = base64(
            nameKeyset.getPrimitive(tink, DeterministicAead::class.java)
                .encryptDeterministically(entry.toByteArray(), name.toByteArray())
        )
        entries[encryptedName] = base64(
            valueKeyset.getPrimitive(tink, Aead::class.java)
                .encrypt(bytes.toByteArray(), encryptedName.toByteArray())
        )
    }

    /** The file's entries on disk, its keysets encrypted by [wrap], or in the clear without it. */
    fun raw(wrap: ((ByteArray) -> ByteArray)?): Map<String, Any> = entries + mapOf(
        LegacyPreferencesDecoder.NAME_KEYSET to write(nameKeyset, wrap),
        LegacyPreferencesDecoder.VALUE_KEYSET to write(valueKeyset, wrap)
    )

    private fun write(keyset: KeysetHandle, wrap: ((ByteArray) -> ByteArray)?): String {
        val bytes = if (wrap == null) {
            TinkProtoKeysetFormat.serializeKeyset(keyset, InsecureSecretKeyAccess.get(), tink)
        } else {
            TinkProtoKeysetFormat.serializeEncryptedKeyset(keyset, object : Aead {
                override fun encrypt(plaintext: ByteArray, associatedData: ByteArray): ByteArray {
                    require(associatedData.isEmpty())
                    return wrap(plaintext)
                }

                override fun decrypt(ciphertext: ByteArray, associatedData: ByteArray) =
                    throw UnsupportedOperationException("Writing a keyset decrypts nothing")
            }, ByteArray(0), tink)
        }
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun base64(bytes: ByteArray) = Base64.getEncoder().encodeToString(bytes)

    private companion object {
        init {
            AeadConfig.register()
            DeterministicAeadConfig.register()
        }

        val tink: Configuration = RegistryConfiguration.get()
    }
}
