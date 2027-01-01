package com.gorunjinian.metrovault.core.storage

import android.content.Context
import com.gorunjinian.metrovault.core.logging.AppLog
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import javax.crypto.AEADBadTagException
import javax.xml.parsers.DocumentBuilderFactory

/** A file can be read, but isn't what an older release wrote. Reading it again gives nothing else. */
internal class DamagedFileException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** The preference files of releases up to 4.1.0, still encrypted. Tests use files in memory. */
internal interface LegacyFiles {
    fun exists(name: String): Boolean

    /**
     * The file's entries as they are on disk.
     * @throws DamagedFileException when they are lost for good
     * @throws IOException when the file can't be read now. A later try may work, so this must
     *   never pass for a file that is damaged or holds nothing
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
        if (entries.isNotEmpty()) return entries
        // Android gives the same for a file it couldn't read or parse, and keeps to it until the
        // process ends. Only the file itself tells why it is empty, and whether it still is
        val file = filesOf(name).lastOrNull { it.exists() } ?: throw IOException("The preference file is gone")
        return parsePreferences(file.readBytes())
    }

    override fun delete(name: String): Boolean {
        // Safe here, unlike in a wipe (see SecureStorage.wipeAllData): nothing writes these files
        // any more, so no second in-memory copy can come of it
        context.deleteSharedPreferences(name)
        StorageFile.syncDirectory(directory)
        return !exists(name)
    }
}

/**
 * The entries of a preference file as Android writes it, from its bytes. Only strings and ints:
 * the old files hold nothing else.
 *
 * @throws DamagedFileException when it isn't such a file, or not all of one
 */
internal fun parsePreferences(xml: ByteArray): Map<String, Any> = try {
    val map = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(ByteArrayInputStream(xml)).documentElement
    require(map.tagName == "map") { "Not a preference file" }
    val nodes = map.childNodes
    (0 until nodes.length).mapNotNull { nodes.item(it) as? Element }.associate { entry ->
        entry.getAttribute("name") to when (entry.tagName) {
            "string" -> entry.textContent
            "int" -> entry.getAttribute("value").toInt()
            else -> throw IllegalArgumentException("Unexpected type ${entry.tagName}")
        }
    }
} catch (e: Exception) {
    throw DamagedFileException("The preference file is damaged", e)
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
     * What [read] found. [incomplete] names the sections that lack something the release may have
     * stored: the file is gone or damaged, or has entries that can't be decrypted.
     */
    class Reading(val contents: StorageContents, val incomplete: Set<StorageSection>)

    /**
     * Reads all three files.
     *
     * What the release that wrote it could no longer read either is left out: single entries, and
     * a damaged decoy or settings file. Two threads creating a file's keysets at once, for one,
     * left all entries of one of them unreadable. The main vault's file must be readable though,
     * password record included. It comes first, and shows that the Keystore and this reader work.
     *
     * A file that only can't be read now is not left out, whichever it is: the import ends in the
     * files being deleted, and a decoy vault would go with them although nothing is wrong with it.
     *
     * @throws IOException or GeneralSecurityException when a file can't be read now, the main
     *   vault's is damaged, or the Keystore fails
     */
    fun read(): Reading {
        var contents = StorageContents()
        val incomplete = HashSet<StorageSection>()
        for ([section, name] in FILES) {
            if (!files.exists(name)) {
                incomplete += section
                continue
            }
            val decoded = try {
                decode(name)
            } catch (e: Exception) {
                val damaged = e is DamagedFileException || e is AEADBadTagException
                if (section == StorageSection.MAIN || !damaged) throw e
                AppLog.w(TAG) { "The file of $section is damaged: ${e.message}" }
                incomplete += section
                continue
            }
            if (decoded.unreadable > 0) {
                AppLog.w(TAG) { "${decoded.unreadable} entries of $section can't be decrypted" }
                incomplete += section
                // Without its password record the vault would pass for one never set up, and be wiped
                if (section == StorageSection.MAIN && SecureStorage.KEY_PASSWORD_HASH !in decoded.entries) {
                    throw IOException("The main password record may be among the entries that can't be decrypted")
                }
            }
            contents = contents.with(section, decoded.entries.filterKeys { !it.startsWith(FILLER_PREFIX) })
        }
        return Reading(contents, incomplete)
    }

    private fun decode(name: String): LegacyPreferencesDecoder.Decoded {
        val raw = files.read(name)
        return try {
            LegacyPreferencesDecoder.decode(name, raw) { keys.decrypt(StorageKey.LEGACY, it, ByteArray(0)) }
        } catch (e: IOException) {
            // From memory, so it is the contents that are wrong
            throw DamagedFileException("The keysets can't be read", e)
        }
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
