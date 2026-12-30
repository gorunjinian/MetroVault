package com.gorunjinian.metrovault.core.storage

import android.content.Context
import com.gorunjinian.metrovault.core.logging.AppLog
import java.io.File
import java.io.IOException
import javax.crypto.AEADBadTagException

/** The preference files of releases up to 4.1.0, still encrypted. Tests use files in memory. */
internal interface LegacyFiles {
    fun exists(name: String): Boolean

    /**
     * The file's entries as they are on disk.
     * @throws IOException when the file is there but can't be read
     */
    fun read(name: String): Map<String, *>

    /** Returns whether the file is gone. */
    fun delete(name: String): Boolean
}

/** [LegacyFiles] in the app's shared_prefs directory. */
internal class PreferenceFiles(private val context: Context) : LegacyFiles {

    private val directory get() = File(context.dataDir, "shared_prefs")

    // Android keeps the previous version as .bak while it writes, and restores it when it finds one
    private fun filesOf(name: String) = listOf(File(directory, "$name.xml"), File(directory, "$name.xml.bak"))

    override fun exists(name: String): Boolean = filesOf(name).any { it.exists() }

    override fun read(name: String): Map<String, *> {
        val entries = context.getSharedPreferences(name, Context.MODE_PRIVATE).all
        // Android reads a damaged file as an empty one. That must not pass for "nothing stored"
        if (entries.isEmpty() && !isEmptyMap(File(directory, "$name.xml"))) {
            throw IOException("The preference file can't be read")
        }
        return entries
    }

    private fun isEmptyMap(file: File): Boolean = file.exists() && file.readText().contains(EMPTY_MAP)

    override fun delete(name: String): Boolean {
        // Safe here, unlike in a wipe (see SecureStorage.wipeAllData): nothing writes these files
        // any more, so no second in-memory copy can come of it
        context.deleteSharedPreferences(name)
        StorageFile.syncDirectory(directory)
        return !exists(name)
    }

    private companion object {
        val EMPTY_MAP = Regex("<map\\s*/>|<map>\\s*</map>")
    }
}

/**
 * What releases up to 4.1.0 stored: three EncryptedSharedPreferences files, one for each
 * [StorageSection]. Only ever read, then deleted once [AppStorage] has taken them over.
 */
internal class LegacyStorage(private val files: LegacyFiles, private val keys: StorageKeys) {

    /**
     * Whether the main vault's file is there. It decides whether there is anything to import:
     * no release used the other files without it, and it is the first to be deleted.
     */
    fun exists(): Boolean = files.exists(MAIN_FILE)

    /** Whether files are left without the main vault's, as after an interrupted wipe or deletion. */
    fun hasLeftovers(): Boolean = !exists() && FILES.values.any { files.exists(it) }

    /**
     * Reads all three files.
     *
     * What the release that wrote it could no longer read either is left out: single entries, and
     * a damaged decoy or settings file. Two threads creating a file's keysets at once, for one,
     * left all entries of one of them unreadable. The main vault's file must be readable though,
     * password record included. It comes first, and shows that the Keystore and this reader work.
     *
     * @throws IOException or GeneralSecurityException when the main vault's file can't be read, or
     *   the Keystore fails
     */
    fun read(): StorageContents {
        var contents = StorageContents()
        for ([section, name] in FILES) {
            if (!files.exists(name)) continue
            val decoded = try {
                LegacyPreferencesDecoder.decode(name, files.read(name)) { encrypted ->
                    keys.decrypt(StorageKey.LEGACY, encrypted, ByteArray(0))
                }
            } catch (e: Exception) {
                val damaged = e is IOException || e is AEADBadTagException
                if (section == StorageSection.MAIN || !damaged) throw e
                AppLog.w(TAG) { "The file of $section is damaged: ${e.message}" }
                continue
            }
            if (decoded.unreadable > 0) {
                AppLog.w(TAG) { "${decoded.unreadable} entries of $section can't be decrypted" }
                // Without its password record the vault would pass for one never set up, and be wiped
                if (section == StorageSection.MAIN && SecureStorage.KEY_PASSWORD_HASH !in decoded.entries) {
                    throw IOException("The main password record may be among the entries that can't be decrypted")
                }
            }
            contents = contents.with(section, decoded.entries.filterKeys { !it.startsWith(FILLER_PREFIX) })
        }
        return contents
    }

    /**
     * Deletes the files, the main vault's first (see [exists]), and stops at one that can't be
     * deleted: the main vault's file without the others would pass for all there is to import.
     * Returns whether all are gone.
     */
    fun delete(): Boolean = FILES.values.all { files.delete(it) }

    /** Deletes every file it can. Returns whether all are gone. */
    fun wipe(): Boolean = FILES.values.map { files.delete(it) }.all { it }

    companion object {
        private const val TAG = "LegacyStorage"

        const val MAIN_FILE = "metrovault_secure_prefs"

        /** In the order they are deleted: the main vault's first. */
        val FILES = linkedMapOf(
            StorageSection.MAIN to MAIN_FILE,
            StorageSection.DECOY to "metrovault_decoy_prefs",
            StorageSection.SETTINGS to "metrovault_settings"
        )

        /**
         * Starts the names of the entries 4.1.0 padded the vault files with. They hold nothing,
         * and no real entry's name starts with it.
         */
        const val FILLER_PREFIX = "~f"
    }
}
