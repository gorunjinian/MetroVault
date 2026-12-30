package com.gorunjinian.metrovault.core.storage

import android.content.Context
import android.content.SharedPreferences
import com.gorunjinian.metrovault.core.logging.AppLog
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * The app's storage exists but can't be opened. Nothing has been changed or deleted, and trying
 * again may work. It must never be taken for an app that isn't set up yet.
 */
class StorageUnavailableException(val problem: Problem, cause: Throwable) :
    IllegalStateException("Storage can't be opened: $problem", cause) {

    enum class Problem {
        /** The phone's Keystore doesn't give the key. */
        KEYSTORE,

        /** A file can't be read, or isn't what was written. */
        UNREADABLE,

        /** The storage of an older release was read, but the new file can't be written. */
        CANNOT_WRITE
    }
}

/**
 * Everything the app keeps, in one encrypted file: both vaults and the settings, each a
 * [SharedPreferences] of its own ([main], [decoy], [settings]).
 *
 * This is the outer of the two encryption layers, the one a copy of the files can't get past
 * without the phone. The vaults carry the password layer inside it ([SealedVault]). Every save
 * writes the whole file anew at one of a few fixed sizes ([StorageContents.encode]), so neither
 * the file nor two copies of it show whether a decoy vault or a duress password exists, or which
 * part a save changed.
 *
 * The contents stay in memory while the app runs. `commit()` returns once a change is on disk, or
 * false with nothing changed. `apply()` changes memory at once and writes in the background;
 * [flush] waits for it.
 *
 * ### Taking over from releases up to 4.1.0
 *
 * They used three EncryptedSharedPreferences files ([LegacyStorage]). [open] imports them, with no
 * password needed since only the outer layer changes. No step can lose data, wherever it stops:
 * 1. The old files are read, written to the new file as an untouched import, and the new file is
 *    read back and compared. Until that is done the old files are all there is, and the next
 *    launch starts over. A file that can't be read stops the import. Only one that is damaged for
 *    good may be left out ([LegacyStorage.read]).
 * 2. The old files stay until the first change or the next launch. If they differ from the new
 *    file by then, they are imported again, unless something it holds has gone missing from them.
 *    A change marks the new file as no longer an untouched import, in the same write, and so as
 *    the only one that counts: from then on it is never replaced by the old files, even when it
 *    can't be opened. The old files are deleted right after it.
 * 3. The data key is encrypted by the old Keystore key as well as the new one, until a later
 *    launch has opened the file with the new one. A key that didn't survive a restart then costs
 *    nothing.
 *
 * ### When it can't be opened
 *
 * [open] throws [StorageUnavailableException] and changes nothing, and so does every read or
 * write before a successful [open]. The app then offers to try again and nothing else.
 */
internal class AppStorage(
    private val file: StorageFile,
    private val keys: StorageKeys,
    private val legacy: LegacyStorage,
    private val background: Executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "app-storage").apply { isDaemon = true }
    }
) {
    private val lock = Any()

    // All below are written under lock; the volatile ones are also read without it

    @Volatile
    private var opened = false

    @Volatile
    private var contents = StorageContents()
    private var dataKey: ByteArray? = null
    private var wrappedKeys: Map<StorageKey, ByteArray> = emptyMap()
    private var openedWithOwnKey = false

    /** Whether this launch has imported, so that only a later one may retire what it came from. */
    private var importedNow = false

    /** Whether [contents] is ahead of the disk. */
    @Volatile
    private var unsaved = false

    /** Whether an older release's files are still there, to be deleted after the next save. */
    private var legacyRemains = false

    val main: MapPreferences = Section(StorageSection.MAIN)
    val decoy: MapPreferences = Section(StorageSection.DECOY)
    val settings: MapPreferences = Section(StorageSection.SETTINGS)

    // ==================== Opening ====================

    /**
     * Opens the storage, importing an older release's files if there are any. Slow the first time
     * (Keystore and disk), free after that. The app calls it at startup, before any screen.
     *
     * @throws StorageUnavailableException when it can't be opened; nothing has been changed then
     */
    fun open() {
        if (opened) return
        synchronized(lock) {
            if (opened) return
            try {
                if (file.isWipeMarked()) {
                    // A wipe was cut short. What it left must not be read again; SecureStorage does the rest
                    destroy()
                } else if (legacy.exists()) {
                    openWithLegacyFiles()
                } else if (file.exists()) {
                    openFile()
                    retireLegacy()
                }
            } catch (e: StorageUnavailableException) {
                throw e
            } catch (e: RuntimeException) {
                // Nothing here should throw one, but if a phone does, the app must say so, not crash
                throw StorageUnavailableException(StorageUnavailableException.Problem.UNREADABLE, e)
            }
            opened = true
        }
    }

    /** Whether a wipe was cut short, so that [wipe] has to run again. */
    val wipeInterrupted: Boolean get() = file.isWipeMarked()

    /** Whether anything is stored, or an older release left files it could no longer use. */
    fun hasData(): Boolean {
        open()
        return !contents.isEmpty || legacy.hasLeftovers()
    }

    private fun openFile() {
        val sealed = try {
            file.read()
        } catch (e: IOException) {
            throw StorageUnavailableException(StorageUnavailableException.Problem.UNREADABLE, e)
        }

        var failure: GeneralSecurityException? = null
        for ([key, wrapped] in sealed.wrappedKeys.entries.sortedBy { it.key.code }) {
            val candidate = try {
                keys.decrypt(key, wrapped, SealedStorage.WRAP_CONTEXT)
            } catch (e: GeneralSecurityException) {
                AppLog.w(TAG) { "The $key key doesn't open the storage: ${e.message}" }
                if (failure == null) failure = e
                continue
            }
            contents = try {
                sealed.open(candidate)
            } catch (e: Exception) {
                candidate.fill(0)
                throw StorageUnavailableException(StorageUnavailableException.Problem.UNREADABLE, e)
            }
            dataKey = candidate
            wrappedKeys = sealed.wrappedKeys
            openedWithOwnKey = key == StorageKey.OWN
            return
        }
        throw StorageUnavailableException(
            StorageUnavailableException.Problem.KEYSTORE,
            failure ?: GeneralSecurityException("The storage names no key")
        )
    }

    /** Opens the storage while an older release's files are there. See the class description. */
    private fun openWithLegacyFiles() {
        val current = if (!file.exists()) null else try {
            openFile()
            contents
        } catch (e: StorageUnavailableException) {
            // The old files may only replace it while they hold the same
            if (!isUntouchedImport()) throw e
            AppLog.w(TAG) { "The new storage can't be opened, importing again: ${e.message}" }
            null
        }

        // Changed since the import: the old files are only still there because deleting them failed
        if (current != null && !current.untouchedImport) {
            retireLegacy()
            return
        }

        val old = try {
            legacy.read()
        } catch (e: Exception) {
            if (e !is IOException && e !is GeneralSecurityException) throw e
            // The import was complete, or it would not open: it doesn't need the old files
            if (current != null) {
                legacyRemains = true
                return
            }
            forget()
            val problem = if (e is IOException) {
                StorageUnavailableException.Problem.UNREADABLE
            } else {
                StorageUnavailableException.Problem.KEYSTORE
            }
            throw StorageUnavailableException(problem, e)
        }

        if (current != null && current.sameEntriesAs(old.contents)) {
            AppLog.d(TAG) { "The new storage holds the same as the old files" }
            retireLegacy()
            return
        }
        if (current != null && old.incomplete.any { current[it].isNotEmpty() }) {
            // The old files have been damaged since. The import still has what they lost
            AppLog.w(TAG) { "The old files hold less than was imported: ${old.incomplete}" }
            legacyRemains = true
            return
        }
        import(old.contents)
    }

    /** What the file says of itself without being opened. No if it can't even be read. */
    private fun isUntouchedImport(): Boolean = try {
        file.read().untouchedImport
    } catch (_: IOException) {
        false
    }

    private fun import(old: StorageContents) {
        AppLog.d(TAG) { "Importing the storage of an older release" }
        val imported = old.asImport()
        forget()
        importedNow = true
        try {
            val key = newDataKey()
            val wrapped = linkedMapOf(StorageKey.OWN to keys.encrypt(StorageKey.OWN, key, SealedStorage.WRAP_CONTEXT))
            try {
                wrapped[StorageKey.LEGACY] = keys.encrypt(StorageKey.LEGACY, key, SealedStorage.WRAP_CONTEXT)
            } catch (e: GeneralSecurityException) {
                // The old files were readable without it, so it can't be needed here either
                AppLog.w(TAG) { "The old Keystore key can't be used: ${e.message}" }
            }
            file.write(SealedStorage.seal(imported, key, wrapped))
            verify(imported, wrapped.keys)

            contents = imported
            dataKey = key
            wrappedKeys = wrapped
            legacyRemains = true
        } catch (e: Exception) {
            if (e !is IOException && e !is GeneralSecurityException) throw e
            forget()
            val problem = if (e is IOException) {
                StorageUnavailableException.Problem.CANNOT_WRITE
            } else {
                StorageUnavailableException.Problem.KEYSTORE
            }
            throw StorageUnavailableException(problem, e)
        }
    }

    /** Checks that what is on disk opens with each of [with] and holds [expected]. */
    private fun verify(expected: StorageContents, with: Set<StorageKey>) {
        val sealed = file.read()
        for (key in with) {
            val candidate = keys.decrypt(key, sealed.wrappedKeys.getValue(key), SealedStorage.WRAP_CONTEXT)
            try {
                if (sealed.open(candidate) != expected) throw IOException("The new storage doesn't hold what was imported")
            } finally {
                candidate.fill(0)
            }
        }
    }

    /**
     * Deletes what is left of an older release, now that a launch after the import has opened the
     * new file: the old files, then the old Keystore key if the app's own key did the opening.
     * Whatever fails is tried again at the next launch, and never keeps this one from starting:
     * the storage is open.
     */
    private fun retireLegacy() {
        if (importedNow) {
            legacyRemains = legacy.exists()
            return
        }
        try {
            if (legacy.exists() || legacy.hasLeftovers()) {
                legacyRemains = !legacy.delete()
                if (legacyRemains) return
            }
            if (!openedWithOwnKey) {
                // The app's own key is gone or broken, and the old one saved the day: make a new one
                val key = dataKey ?: return
                val wrapped = wrappedKeys + (StorageKey.OWN to replaceOwnKey(key))
                file.write(SealedStorage.seal(contents, key, wrapped))
                wrappedKeys = wrapped
                return
            }
            if (StorageKey.LEGACY in wrappedKeys) {
                val wrapped = wrappedKeys - StorageKey.LEGACY
                file.write(SealedStorage.seal(contents, dataKey ?: return, wrapped))
                wrappedKeys = wrapped
            }
            keys.delete(StorageKey.LEGACY)
        } catch (e: Exception) {
            AppLog.w(TAG) { "The older release's traces stay for now: ${e.message}" }
        }
    }

    private fun replaceOwnKey(dataKey: ByteArray): ByteArray {
        keys.delete(StorageKey.OWN)
        return keys.encrypt(StorageKey.OWN, dataKey, SealedStorage.WRAP_CONTEXT)
    }

    // ==================== Saving ====================

    private fun update(section: StorageSection, durable: Boolean, change: (Map<String, Any>) -> Map<String, Any>): Boolean {
        open()
        synchronized(lock) {
            val next = contents.with(section, change(contents[section]))
            if (durable) return commit(next)
            if (next.sameEntriesAs(contents)) return true
            contents = next
            unsaved = true
        }
        background.execute(::flush)
        return true
    }

    /**
     * Changes any of the parts in one write: either all of it reaches the disk, or nothing is
     * changed and the answer is false. If [change] throws, nothing is changed either.
     */
    fun edit(change: StorageEdit.() -> Unit): Boolean {
        open()
        synchronized(lock) {
            return commit(StorageEdit(StorageSection.entries.associateWith { contents[it] }).apply(change).toContents())
        }
    }

    /** Puts [next] on disk, along with what is still waiting to get there. */
    private fun commit(next: StorageContents): Boolean =
        if (next.sameEntriesAs(contents)) !unsaved || save(contents) else save(next)

    /** Writes changes made with `apply()` that aren't on disk yet, and waits for the disk. */
    fun flush() {
        if (!unsaved) return // without waiting for a slow open() or wipe
        synchronized(lock) {
            if (unsaved) save(contents)
        }
    }

    /** Puts [next] on disk and then in memory. On failure both stay as they were. */
    private fun save(next: StorageContents): Boolean {
        val wipeMarked = file.isWipeMarked()
        try {
            // From here on there is data again, which an old wipe marker must not take with it
            if (!file.unmarkWipe()) throw IOException("The wipe marker can't be removed")

            val key = dataKey ?: newDataKey()
            if (wrappedKeys.isEmpty()) {
                // Nothing is stored. If a wipe couldn't delete the key, new data gets another one
                attempt("A wiped storage's key can't be deleted") { keys.delete(StorageKey.OWN) }
                wrappedKeys = mapOf(StorageKey.OWN to keys.encrypt(StorageKey.OWN, key, SealedStorage.WRAP_CONTEXT))
            }
            dataKey = key
            file.write(SealedStorage.seal(next, key, wrappedKeys))
        } catch (e: Exception) {
            if (e !is IOException && e !is GeneralSecurityException) throw e
            AppLog.e(TAG, e) { "Saving failed: ${e.message}" }
            // Nothing new is stored, so the wipe still has to be finished
            if (wipeMarked) attempt("No wipe marker") { file.markWipe() }
            return false
        }
        contents = next
        unsaved = false
        if (legacyRemains) legacyRemains = !legacy.delete()
        return true
    }

    private fun newDataKey() = ByteArray(SealedStorage.DATA_KEY_SIZE).also { SecureRandom().nextBytes(it) }

    // ==================== Wiping ====================

    /**
     * Destroys everything stored, by this release or an older one, then runs [rest] for what the
     * app keeps elsewhere. The Keystore keys go first: without them any copy or remains of the
     * files are unreadable.
     *
     * A marker is on disk meanwhile. If the process dies before the end, the next [open] finds it,
     * reads nothing and has the wipe finished, so wiped data never comes back. The same goes for
     * a Keystore key or file that can't be deleted now. Works on storage that can't be opened too.
     */
    fun wipe(rest: () -> Unit) {
        synchronized(lock) {
            // Can fail on a full disk, for example. The wipe goes on without it
            attempt("No wipe marker") { file.markWipe() }
            val keysGone = destroy()
            opened = true
            rest()
            // If something couldn't be deleted, the marker stays: it keeps a file from being read
            // and has the next launch try again. The next save, which replaces the file, removes it
            if (keysGone && !file.exists() && !legacy.exists() && !legacy.hasLeftovers()) file.unmarkWipe()
        }
    }

    /** Returns whether the Keystore keys are gone. */
    private fun destroy(): Boolean {
        // From memory first: whatever fails below, the data can't be used or saved again
        forget()
        val keysGone = StorageKey.entries.map { key ->
            attempt("The $key key can't be deleted") { keys.delete(key) }
        }.all { it }
        attempt("The storage file can't be deleted") { if (!file.delete()) throw IOException("Still there") }
        attempt("An older release's files can't be deleted") { if (!legacy.wipe()) throw IOException("Still there") }
        return keysGone
    }

    /** Runs [step], and whatever it throws, lets what comes after it run too. Returns whether it worked. */
    private fun attempt(failure: String, step: () -> Unit): Boolean = try {
        step()
        true
    } catch (e: Exception) {
        AppLog.e(TAG) { "$failure: ${e.message}" }
        false
    }

    private fun forget() {
        dataKey?.fill(0)
        dataKey = null
        wrappedKeys = emptyMap()
        openedWithOwnKey = false
        contents = StorageContents()
        unsaved = false
        legacyRemains = false
    }

    private inner class Section(private val section: StorageSection) : MapPreferences() {
        override fun entries(): Map<String, Any> {
            open()
            return contents[section]
        }

        override fun update(durable: Boolean, change: (Map<String, Any>) -> Map<String, Any>): Boolean =
            update(section, durable, change)
    }

    companion object {
        private const val TAG = "AppStorage"

        @Volatile
        private var instance: AppStorage? = null

        /**
         * The app's one storage. There must never be a second one for the same file: each would
         * overwrite what the other saved. Opens nothing yet.
         */
        fun get(context: Context): AppStorage = instance ?: synchronized(this) {
            instance ?: context.applicationContext.let { app ->
                AppStorage(
                    file = StorageFile { app.noBackupFilesDir },
                    keys = AndroidStorageKeys,
                    legacy = LegacyStorage(PreferenceFiles(app), AndroidStorageKeys)
                )
            }.also { instance = it }
        }
    }
}
