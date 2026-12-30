package com.gorunjinian.metrovault.core.storage

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

/** The parts of [AppStorage]. The codes are written to disk: never reuse or change one. */
internal enum class StorageSection(val code: Int) {
    MAIN(1),
    DECOY(2),
    SETTINGS(3)
}

/**
 * Everything the app stores, as it is before encryption. Immutable.
 *
 * Values are String, Set of String, Int, Long, Float or Boolean, the types SharedPreferences has.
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
    fun encode(): ByteArray {
        val bytes = WipeableOutput()
        val out = DataOutputStream(bytes)
        out.writeByte(FORMAT)
        out.writeBoolean(untouchedImport)
        out.writeByte(StorageSection.entries.size)
        for (section in StorageSection.entries) {
            val entries = this[section]
            out.writeByte(section.code)
            out.writeInt(entries.size)
            for ([name, value] in entries) {
                out.writeText(name)
                out.writeValue(value)
            }
        }

        var size = MIN_SIZE
        while (size < bytes.size()) size = Math.multiplyExact(size, 2)
        return bytes.paddedTo(size)
    }

    companion object {
        /** Smallest encoded size, 256 KB: room for over a hundred ordinary wallets. */
        const val MIN_SIZE = 256 * 1024

        private const val FORMAT = 1

        private const val STRING = 0
        private const val STRING_SET = 1
        private const val INT = 2
        private const val LONG = 3
        private const val FLOAT = 4
        private const val BOOLEAN = 5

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
                val entries = HashMap<String, Any>()
                repeat(input.readCount()) {
                    val name = input.readText()
                    entries[name] = input.readValue()
                }
                sections[section] = entries
            }
            return StorageContents(sections, untouchedImport)
        }

        private fun DataOutputStream.writeText(text: String) {
            val bytes = text.toByteArray(Charsets.UTF_8)
            writeInt(bytes.size)
            write(bytes)
        }

        private fun DataOutputStream.writeValue(value: Any) {
            when (value) {
                is String -> { writeByte(STRING); writeText(value) }
                is Set<*> -> {
                    writeByte(STRING_SET)
                    writeInt(value.size)
                    value.forEach { writeText(it as String) }
                }
                is Int -> { writeByte(INT); writeInt(value) }
                is Long -> { writeByte(LONG); writeLong(value) }
                is Float -> { writeByte(FLOAT); writeFloat(value) }
                is Boolean -> { writeByte(BOOLEAN); writeBoolean(value) }
                else -> throw IllegalArgumentException("Unsupported value type")
            }
        }

        private fun DataInputStream.readValue(): Any = when (val type = readUnsignedByte()) {
            STRING -> readText()
            STRING_SET -> HashSet<String>().also { set -> repeat(readCount()) { set += readText() } }
            INT -> readInt()
            LONG -> readLong()
            FLOAT -> readFloat()
            BOOLEAN -> readBoolean()
            else -> throw IOException("Unknown value type $type")
        }

        /** A count or length, which can't exceed the bytes that are left. */
        private fun DataInputStream.readCount(): Int {
            val count = readInt()
            if (count < 0 || count > available()) throw IOException("Impossible length $count")
            return count
        }

        private fun DataInputStream.readText(): String {
            val bytes = ByteArray(readCount())
            readFully(bytes)
            return String(bytes, Charsets.UTF_8)
        }
    }

    /** Never prints what is stored. */
    override fun toString(): String =
        StorageSection.entries.joinToString(prefix = "StorageContents(", postfix = ")") { "$it: ${this[it].size}" }

    /** Zeroes its buffer once the padded copy is made. */
    private class WipeableOutput : ByteArrayOutputStream() {
        fun paddedTo(size: Int): ByteArray {
            val padded = buf.copyInto(ByteArray(size), endIndex = count)
            buf.fill(0)
            return padded
        }
    }
}
