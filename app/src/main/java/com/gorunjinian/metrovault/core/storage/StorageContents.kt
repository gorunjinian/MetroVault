package com.gorunjinian.metrovault.core.storage

import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.IOException

/** The parts of [AppStorage]. The codes are written to disk: never reuse or change one. */
internal enum class StorageSection(val code: Int) {
    MAIN(1),
    DECOY(2),
    SETTINGS(3)
}

/**
 * Everything the app stores, as it is before encryption. Immutable. [EntryCodec] says what an
 * entry can hold.
 *
 * @property untouchedImport true from the import of an older release's files until the first
 *   change after it. As long as it is set, those files hold the same data (see [AppStorage]).
 */
internal class StorageContents(
    sections: Map<StorageSection, Map<String, Any>> = emptyMap(),
    val untouchedImport: Boolean = false
) {
    // Always every section, so that one left out is the same as an empty one
    private val sections = StorageSection.entries.associateWith { sections[it].orEmpty() }

    operator fun get(section: StorageSection): Map<String, Any> = sections.getValue(section)

    /** These contents after a change: [section] now holds [entries]. */
    fun with(section: StorageSection, entries: Map<String, Any>) =
        StorageContents(sections + (section to entries), untouchedImport = false)

    /** These contents as an untouched import. */
    fun asImport() = StorageContents(sections, untouchedImport = true)

    val isEmpty: Boolean get() = sections.values.all { it.isEmpty() }

    /** Whether every section holds the same entries as in [other]. */
    fun sameEntriesAs(other: StorageContents): Boolean = sections == other.sections

    override fun equals(other: Any?): Boolean =
        other is StorageContents && sameEntriesAs(other) && untouchedImport == other.untouchedImport

    override fun hashCode(): Int = 31 * sections.hashCode() + untouchedImport.hashCode()

    /**
     * The contents as bytes, padded to one of a few sizes: [MIN_SIZE], then twice that, and so
     * on. The size of the file then says nothing about ordinary vaults, and only their rough
     * total for very large ones.
     */
    fun encode(): ByteArray = EntryCodec.padded(MIN_SIZE) { out ->
        out.writeByte(FORMAT)
        out.writeBoolean(untouchedImport)
        out.writeByte(StorageSection.entries.size)
        for (section in StorageSection.entries) {
            out.writeByte(section.code)
            EntryCodec.write(out, this[section])
        }
    }

    companion object {
        /** Smallest encoded size, 256 KB: room for both vaults at their smallest size and the settings. */
        const val MIN_SIZE = 256 * 1024

        private const val FORMAT = 1

        /** @throws IOException when [bytes] is not something [encode] wrote */
        fun decode(bytes: ByteArray): StorageContents {
            val input = DataInputStream(ByteArrayInputStream(bytes))
            val format = input.readUnsignedByte()
            if (format != FORMAT) throw IOException("Unknown storage format $format")
            val untouchedImport = input.readBoolean()

            val sections = HashMap<StorageSection, Map<String, Any>>()
            repeat(input.readUnsignedByte()) {
                val code = input.readUnsignedByte()
                val section = StorageSection.entries.find { it.code == code }
                    ?: throw IOException("Unknown storage section $code")
                sections[section] = EntryCodec.read(input)
            }
            return StorageContents(sections, untouchedImport)
        }
    }

    /** Never prints what is stored. */
    override fun toString(): String =
        StorageSection.entries.joinToString(prefix = "StorageContents(", postfix = ")") { "$it: ${this[it].size}" }
}

/**
 * The parts of [AppStorage] while they are being changed together (see [AppStorage.edit]): what is
 * put in them is saved as one.
 *
 * @property inDuressSession whether these are the stand-ins a [DuressSession] keeps in memory,
 *   which have no [settings]
 */
internal class StorageEdit(sections: Map<StorageSection, Map<String, Any>>, val inDuressSession: Boolean = false) {
    private val sections = StorageSection.entries.associateWith { HashMap(sections[it].orEmpty()) }

    operator fun get(section: StorageSection): MutableMap<String, Any> = sections.getValue(section)

    val main get() = this[StorageSection.MAIN]
    val decoy get() = this[StorageSection.DECOY]
    val settings get() = this[StorageSection.SETTINGS]

    fun toContents() = StorageContents(sections)
}
