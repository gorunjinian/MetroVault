package com.gorunjinian.metrovault.core.storage

import com.gorunjinian.metrovault.core.logging.AppLog
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The encrypted file as it is on disk.
 *
 * ```
 * header:  "MVST", version (1 byte),
 *          number of wrapped keys (1 byte), plus 128 while the contents are an untouched import,
 *          then for each key: StorageKey code (1 byte), length (2 bytes), the wrapped data key
 * body:    IV (12 bytes), AES-256-GCM ciphertext and tag of StorageContents.encode()
 * ```
 *
 * The random data key encrypts the body, so the slow Keystore is asked once per launch and not
 * once per save. Each wrapped copy of it is encrypted by one [StorageKey]. The body is bound to
 * the header, so neither can be swapped for another file's.
 *
 * @property untouchedImport [StorageContents.untouchedImport], readable without any key: when the
 *   file can't be opened, it tells whether an older release's files still hold the same
 */
internal class SealedStorage private constructor(
    val wrappedKeys: Map<StorageKey, ByteArray>,
    val untouchedImport: Boolean,
    private val body: ByteArray
) {

    fun toBytes(): ByteArray = header(wrappedKeys, untouchedImport) + body

    /** @throws GeneralSecurityException when [dataKey] isn't the right one or the file was altered */
    fun open(dataKey: ByteArray): StorageContents {
        if (body.size <= IV_SIZE) throw IOException("Storage file is cut short")
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(dataKey, "AES"), GCMParameterSpec(TAG_BITS, body, 0, IV_SIZE))
        cipher.updateAAD(header(wrappedKeys, untouchedImport))
        val plaintext = cipher.doFinal(body, IV_SIZE, body.size - IV_SIZE)
        try {
            return StorageContents.decode(plaintext)
        } finally {
            plaintext.fill(0)
        }
    }

    companion object {
        const val DATA_KEY_SIZE = 32

        /** What a wrapped data key is bound to, so that no other use of a Keystore key makes one. */
        val WRAP_CONTEXT = "metrovault-storage-key-v1".toByteArray()

        private val MAGIC = "MVST".toByteArray()
        private const val VERSION = 1
        private const val UNTOUCHED_IMPORT = 0x80
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_SIZE = 12
        private const val TAG_BITS = 128

        fun seal(contents: StorageContents, dataKey: ByteArray, wrappedKeys: Map<StorageKey, ByteArray>): SealedStorage {
            require(wrappedKeys.isNotEmpty()) { "Nothing could open this storage again" }
            val plaintext = contents.encode()
            try {
                val iv = ByteArray(IV_SIZE).also { SecureRandom().nextBytes(it) }
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(dataKey, "AES"), GCMParameterSpec(TAG_BITS, iv))
                cipher.updateAAD(header(wrappedKeys, contents.untouchedImport))
                return SealedStorage(wrappedKeys, contents.untouchedImport, iv + cipher.doFinal(plaintext))
            } finally {
                plaintext.fill(0)
            }
        }

        /** @throws IOException when [bytes] is not a storage file, or one of a newer version */
        fun parse(bytes: ByteArray): SealedStorage {
            val input = DataInputStream(ByteArrayInputStream(bytes))
            val magic = ByteArray(MAGIC.size).also { input.readFully(it) }
            if (!magic.contentEquals(MAGIC)) throw IOException("Not a storage file")
            val version = input.readUnsignedByte()
            if (version != VERSION) throw IOException("Unknown storage file version $version")

            val wrappedKeys = LinkedHashMap<StorageKey, ByteArray>()
            val count = input.readUnsignedByte()
            repeat(count and UNTOUCHED_IMPORT.inv()) {
                val code = input.readUnsignedByte()
                val key = StorageKey.entries.find { it.code == code } ?: throw IOException("Unknown storage key $code")
                wrappedKeys[key] = ByteArray(input.readUnsignedShort()).also { input.readFully(it) }
            }
            return SealedStorage(wrappedKeys, count and UNTOUCHED_IMPORT != 0, input.readBytes())
        }

        private fun header(wrappedKeys: Map<StorageKey, ByteArray>, untouchedImport: Boolean): ByteArray {
            val count = wrappedKeys.size or if (untouchedImport) UNTOUCHED_IMPORT else 0
            val buffer = ByteBuffer.allocate(MAGIC.size + 2 + wrappedKeys.values.sumOf { 3 + it.size })
            buffer.put(MAGIC).put(VERSION.toByte()).put(count.toByte())
            for ([key, wrapped] in wrappedKeys) {
                buffer.put(key.code.toByte()).putShort(wrapped.size.toShort()).put(wrapped)
            }
            return buffer.array()
        }
    }
}

/**
 * Reads and replaces the storage file. A new file is written next to the old one and moved into
 * its place in one step, so a crash leaves either the old file or the new one, never half of one.
 *
 * Android's AtomicFile does the same but only logs a failed sync or move, and a save must not be
 * reported as done then.
 *
 * Not thread-safe: [AppStorage] calls it under its lock. Open so that tests can stop it midway.
 */
internal open class StorageFile(directory: () -> File) {

    private val directory by lazy(directory)
    private val file by lazy { File(this.directory, FILE_NAME) }
    private val unfinished by lazy { File(this.directory, UNFINISHED_NAME) }
    private val wipeMarker by lazy { File(this.directory, WIPE_MARKER) }

    open fun exists(): Boolean = file.exists()

    open fun read(): SealedStorage = SealedStorage.parse(file.readBytes())

    /**
     * Replaces the file, and returns only once the new one is on disk. It is read back before it
     * takes the old one's place, so a save that fails never changes what the next launch reads.
     *
     * @throws IOException when that failed. The old file is still in place then.
     */
    open fun write(storage: SealedStorage) {
        val bytes = storage.toBytes()
        directory.mkdirs()
        try {
            FileOutputStream(unfinished).use { stream ->
                stream.write(bytes)
                stream.fd.sync()
            }
            if (!readBack(unfinished).contentEquals(bytes)) throw IOException("The new file isn't what was written")
            Files.move(unfinished.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (e: IOException) {
            unfinished.delete()
            throw e
        }
        syncDirectory(directory)
    }

    protected open fun readBack(written: File): ByteArray = written.readBytes()

    /** Deletes the file and anything an interrupted write left. Returns whether it is gone. */
    open fun delete(): Boolean {
        file.delete()
        unfinished.delete()
        syncDirectory(directory)
        return !file.exists() && !unfinished.exists()
    }

    // ==================== Wipe marker ====================

    /** Whether a wipe was started and not finished. */
    open fun isWipeMarked(): Boolean = wipeMarker.exists()

    /** Records on disk that a wipe has started. */
    open fun markWipe() {
        directory.mkdirs()
        if (wipeMarker.createNewFile()) syncDirectory(directory)
    }

    /** Returns whether the marker is gone. */
    open fun unmarkWipe(): Boolean {
        if (!wipeMarker.exists()) return true
        wipeMarker.delete()
        syncDirectory(directory)
        return !wipeMarker.exists()
    }

    companion object {
        const val FILE_NAME = "storage.bin"

        /** Name of a new file until it is complete. Never read, and replaced by the next save. */
        const val UNFINISHED_NAME = "storage.bin.new"

        /** Name of the wipe marker. The wipe itself must leave this file alone. */
        const val WIPE_MARKER = "storage.wipe"

        private const val TAG = "StorageFile"

        /**
         * Makes a rename or deletion in [directory] itself survive a power cut. Not every file
         * system allows it; then the change still gets there, only some seconds later.
         */
        fun syncDirectory(directory: File) {
            try {
                FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { it.force(true) }
            } catch (e: IOException) {
                AppLog.d(TAG) { "Could not sync the directory: ${e.message}" }
            }
        }
    }
}
