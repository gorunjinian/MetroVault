package com.gorunjinian.metrovault.core.storage

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

/**
 * Entries as bytes, in the file ([StorageContents]) and inside a vault ([SealedVault]).
 *
 * Values are String, Set of String, Int, Long, Float or Boolean, the types SharedPreferences has.
 * The type codes are written to disk: never reuse or change one.
 */
internal object EntryCodec {
    private const val STRING = 0
    private const val STRING_SET = 1
    private const val INT = 2
    private const val LONG = 3
    private const val FLOAT = 4
    private const val BOOLEAN = 5

    /**
     * What [write] writes, followed by zeros up to [minSize], twice that, and so on. The size
     * then says nothing about ordinary contents, and only a rough total for very large ones.
     */
    fun padded(minSize: Int, write: (DataOutputStream) -> Unit): ByteArray {
        val bytes = WipeableOutput()
        write(DataOutputStream(bytes))
        var size = minSize
        while (size < bytes.size()) size = Math.multiplyExact(size, 2)
        return bytes.paddedTo(size)
    }

    fun write(out: DataOutputStream, entries: Map<String, Any>) {
        out.writeInt(entries.size)
        for ([name, value] in entries) {
            out.writeText(name)
            out.writeValue(value)
        }
    }

    /** @throws IOException when [input] doesn't hold what [write] wrote */
    fun read(input: DataInputStream): Map<String, Any> {
        val entries = HashMap<String, Any>()
        repeat(input.readCount()) {
            val name = input.readText()
            entries[name] = input.readValue()
        }
        return entries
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

    /** Zeroes its buffer once the padded copy is made. */
    private class WipeableOutput : ByteArrayOutputStream() {
        fun paddedTo(size: Int): ByteArray {
            val padded = buf.copyInto(ByteArray(size), endIndex = count)
            buf.fill(0)
            return padded
        }
    }
}
