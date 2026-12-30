package com.gorunjinian.metrovault.core.storage

import android.annotation.SuppressLint
import java.io.IOException
import java.nio.BufferUnderflowException
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.experimental.and
import kotlin.experimental.xor

/**
 * Reads the format of androidx.security-crypto's EncryptedSharedPreferences, which stored
 * everything up to release 4.1.0. The library is deprecated for good, so the app reads its
 * files without it. It can't write them.
 *
 * A file holds two Tink keysets, each encrypted by a Keystore key, and then the entries:
 * - a name is Base64 of AES-256-SIV over the name, bound to the file's name;
 * - a value is Base64 of AES-256-GCM over a type tag and the value, bound to the encrypted name.
 *
 * Both start with Tink's 5-byte prefix, a 1 and the ID of the key used. LegacyPreferencesDecoderTest
 * checks this against files Tink itself encrypted.
 */
internal object LegacyPreferencesDecoder {

    const val NAME_KEYSET = "__androidx_security_crypto_encrypted_prefs_key_keyset__"
    const val VALUE_KEYSET = "__androidx_security_crypto_encrypted_prefs_value_keyset__"

    private const val NAME_KEY_TYPE = "type.googleapis.com/google.crypto.tink.AesSivKey"
    private const val VALUE_KEY_TYPE = "type.googleapis.com/google.crypto.tink.AesGcmKey"

    /** How the library stores a null string, or a null set as its only element. */
    private const val NULL_VALUE = "__NULL__"

    private const val PREFIX_SIZE = 5

    /** The decoded [entries], and how many more there were that no key of the file decrypts. */
    class Decoded(val entries: Map<String, Any>, val unreadable: Int)

    /**
     * Decodes the file [fileName] from its [raw] entries.
     *
     * @param decryptKeyset decrypts a keyset with the Keystore key that encrypted it
     * @throws GeneralSecurityException or IOException when the keysets can't be read
     */
    fun decode(fileName: String, raw: Map<String, *>, decryptKeyset: (ByteArray) -> ByteArray): Decoded {
        val stored = raw.filterKeys { it != NAME_KEYSET && it != VALUE_KEYSET }
        // A file that only holds its keysets, like an unused decoy vault's, needs no key
        if (stored.isEmpty()) return Decoded(emptyMap(), 0)

        val nameKeys = readKeyset(raw[NAME_KEYSET], NAME_KEY_TYPE, keyField = 2, keySize = 64, decryptKeyset)
        val valueKeys = readKeyset(raw[VALUE_KEYSET], VALUE_KEY_TYPE, keyField = 3, keySize = 32, decryptKeyset)
        try {
            val entries = HashMap<String, Any>()
            var unreadable = 0
            for ([encryptedName, encryptedValue] in stored) {
                try {
                    val name = decryptName(encryptedName, fileName, nameKeys)
                    val value = decryptValue(encryptedValue as String, encryptedName, valueKeys)
                    if (value != null) entries[name] = value
                } catch (_: GeneralSecurityException) {
                    unreadable++
                } catch (_: IOException) {
                    unreadable++
                } catch (_: IllegalArgumentException) { // not Base64
                    unreadable++
                } catch (_: ClassCastException) { // not a string
                    unreadable++
                }
            }
            return Decoded(entries, unreadable)
        } finally {
            (nameKeys.values + valueKeys.values).forEach { it.fill(0) }
        }
    }

    // ==================== Entries ====================

    private fun decryptName(encryptedName: String, fileName: String, keys: Map<Int, ByteArray>): String {
        val [key, ciphertext] = keyAndCiphertext(encryptedName, keys)
        return String(decryptAesSiv(key, ciphertext, fileName.toByteArray()), Charsets.UTF_8)
    }

    private fun decryptValue(encryptedValue: String, encryptedName: String, keys: Map<Int, ByteArray>): Any? {
        val [key, ciphertext] = keyAndCiphertext(encryptedValue, keys)
        if (ciphertext.size < 12 + 16) throw IOException("Value too short")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, ciphertext, 0, 12))
        cipher.updateAAD(encryptedName.toByteArray(Charsets.UTF_8))
        val plaintext = cipher.doFinal(ciphertext, 12, ciphertext.size - 12)
        try {
            return decodeValue(ByteBuffer.wrap(plaintext))
        } catch (e: BufferUnderflowException) {
            throw IOException("Value cut short", e)
        } finally {
            plaintext.fill(0)
        }
    }

    private fun keyAndCiphertext(encoded: String, keys: Map<Int, ByteArray>): Pair<ByteArray, ByteArray> {
        val bytes = Base64.getDecoder().decode(encoded)
        if (bytes.size < PREFIX_SIZE || bytes[0] != 1.toByte()) throw IOException("No Tink prefix")
        val keyId = ByteBuffer.wrap(bytes, 1, 4).getInt()
        val key = keys[keyId] ?: throw GeneralSecurityException("Encrypted with a key the file doesn't hold")
        return key to bytes.copyOfRange(PREFIX_SIZE, bytes.size)
    }

    private fun decodeValue(buffer: ByteBuffer): Any? = when (val type = buffer.getInt()) {
        0 -> buffer.text().takeUnless { it == NULL_VALUE }
        1 -> {
            val set = HashSet<String>()
            while (buffer.hasRemaining()) set += buffer.text()
            set.takeUnless { it == setOf(NULL_VALUE) }
        }
        2 -> buffer.getInt()
        3 -> buffer.getLong()
        4 -> buffer.getFloat()
        5 -> buffer.get() != 0.toByte()
        else -> throw IOException("Unknown value type $type")
    }

    private fun ByteBuffer.text(): String {
        val length = getInt()
        if (length < 0 || length > remaining()) throw IOException("Impossible length $length")
        return String(ByteArray(length).also { get(it) }, Charsets.UTF_8)
    }

    // ==================== Keysets ====================

    /**
     * The keys of a keyset by ID. Tink stores a keyset in the clear when the Keystore fails while
     * it creates one, so one the Keystore key doesn't open is tried as it is.
     */
    private fun readKeyset(
        stored: Any?,
        keyType: String,
        keyField: Int,
        keySize: Int,
        decryptKeyset: (ByteArray) -> ByteArray
    ): Map<Int, ByteArray> {
        val bytes = parseHex(stored as? String ?: throw IOException("The file has no keyset"))
        val encrypted = ProtoMessage.parse(bytes).bytes(2) ?: throw IOException("Not a keyset")
        return try {
            val keyset = decryptKeyset(encrypted)
            try {
                parseKeyset(keyset, keyType, keyField, keySize)
            } finally {
                keyset.fill(0)
            }
        } catch (e: Exception) {
            try {
                parseKeyset(bytes, keyType, keyField, keySize)
            } catch (_: IOException) {
                throw e
            }
        }
    }

    /**
     * Tink's `Keyset`: field 2 repeats `Key`, whose field 1 is `KeyData` (1 type URL, 2 key), 3 the
     * key ID and 4 the prefix type.
     */
    private fun parseKeyset(bytes: ByteArray, keyType: String, keyField: Int, keySize: Int): Map<Int, ByteArray> {
        val keys = HashMap<Int, ByteArray>()
        for (keyBytes in ProtoMessage.parse(bytes).allBytes(2)) {
            val key = ProtoMessage.parse(keyBytes)
            val data = ProtoMessage.parse(key.bytes(1) ?: throw IOException("Keyset entry without a key"))
            if (data.bytes(1)?.let { String(it, Charsets.UTF_8) } != keyType) throw IOException("Unexpected key type")
            if (key.number(4) != 1L) throw IOException("Unexpected prefix type")
            val value = ProtoMessage.parse(data.bytes(2) ?: throw IOException("Key without a value")).bytes(keyField)
            if (value?.size != keySize) throw IOException("Unexpected key size")
            keys[key.number(3).toInt()] = value
        }
        if (keys.isEmpty()) throw IOException("Empty keyset")
        return keys
    }

    private fun parseHex(text: String): ByteArray {
        if (text.length % 2 != 0) throw IOException("Keyset is not hex")
        return ByteArray(text.length / 2) { i ->
            val high = Character.digit(text[2 * i], 16)
            val low = Character.digit(text[2 * i + 1], 16)
            if (high < 0 || low < 0) throw IOException("Keyset is not hex")
            (high * 16 + low).toByte()
        }
    }

    /** The fields of a protocol buffer message, as far as Tink's keysets use the format. */
    private class ProtoMessage(private val fields: List<Pair<Int, Any>>) {

        fun allBytes(field: Int): List<ByteArray> = fields.filter { it.first == field }.mapNotNull { it.second as? ByteArray }

        fun bytes(field: Int): ByteArray? = allBytes(field).lastOrNull()

        fun number(field: Int): Long = fields.lastOrNull { it.first == field }?.second as? Long ?: 0L

        companion object {
            fun parse(bytes: ByteArray): ProtoMessage {
                val buffer = ByteBuffer.wrap(bytes)
                val fields = ArrayList<Pair<Int, Any>>()
                try {
                    while (buffer.hasRemaining()) {
                        val tag = buffer.varint()
                        val field = (tag ushr 3).toInt()
                        fields += field to when ((tag and 7).toInt()) {
                            0 -> buffer.varint()
                            2 -> {
                                val length = buffer.varint()
                                if (length < 0 || length > buffer.remaining()) throw IOException("Impossible length")
                                ByteArray(length.toInt()).also { buffer.get(it) }
                            }
                            else -> throw IOException("Unexpected field type")
                        }
                    }
                } catch (e: BufferUnderflowException) {
                    throw IOException("Message cut short", e)
                }
                return ProtoMessage(fields)
            }

            private fun ByteBuffer.varint(): Long {
                var value = 0L
                for (shift in 0 until 64 step 7) {
                    val byte = get().toInt()
                    value = value or ((byte and 0x7F).toLong() shl shift)
                    if (byte and 0x80 == 0) return value
                }
                throw IOException("Number too long")
            }
        }
    }

    // ==================== AES-SIV (RFC 5297) ====================

    /** Tink's AES-SIV: the first half of [key] authenticates, the second encrypts. */
    private fun decryptAesSiv(key: ByteArray, ciphertext: ByteArray, associatedData: ByteArray): ByteArray {
        if (ciphertext.size < BLOCK) throw IOException("Name too short")
        val expected = ciphertext.copyOf(BLOCK)
        val counter = expected.clone()
        counter[8] = counter[8] and 0x7F
        counter[12] = counter[12] and 0x7F

        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, 32, 32, "AES"), IvParameterSpec(counter))
        val plaintext = cipher.doFinal(ciphertext, BLOCK, ciphertext.size - BLOCK)

        val mac = AesCmac(SecretKeySpec(key, 0, 32, "AES"))
        val chained = xor(double(mac.compute(ByteArray(BLOCK))), mac.compute(associatedData))
        val last = if (plaintext.size >= BLOCK) {
            plaintext.clone().also { end ->
                for (i in 0 until BLOCK) end[end.size - BLOCK + i] = end[end.size - BLOCK + i] xor chained[i]
            }
        } else {
            xor(pad(plaintext), double(chained))
        }
        if (!MessageDigest.isEqual(expected, mac.compute(last))) throw AEADBadTagException("Name doesn't match its tag")
        return plaintext
    }

    /** AES-CMAC (RFC 4493), which Android offers under no name that every version knows. */
    @SuppressLint("GetInstance") // CMAC is defined on single AES blocks, which is what ECB gives
    private class AesCmac(key: SecretKeySpec) {
        private val aes = Cipher.getInstance("AES/ECB/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key) }
        private val wholeBlockKey = double(aes.doFinal(ByteArray(BLOCK)))
        private val partBlockKey = double(wholeBlockKey)

        fun compute(data: ByteArray): ByteArray {
            val lastStart = if (data.isEmpty()) 0 else (data.size - 1) / BLOCK * BLOCK
            val lastBlock = data.copyOfRange(lastStart, data.size)
            var state = ByteArray(BLOCK)
            for (start in 0 until lastStart step BLOCK) {
                state = aes.doFinal(xor(state, data.copyOfRange(start, start + BLOCK)))
            }
            val masked = if (lastBlock.size == BLOCK) xor(lastBlock, wholeBlockKey) else xor(pad(lastBlock), partBlockKey)
            return aes.doFinal(xor(state, masked))
        }
    }

    private const val BLOCK = 16

    private fun pad(part: ByteArray): ByteArray = part.copyOf(BLOCK).also { it[part.size] = 0x80.toByte() }

    private fun xor(a: ByteArray, b: ByteArray) = ByteArray(BLOCK) { a[it] xor b[it] }

    /** Doubling in GF(2^128), as both RFCs define it. */
    private fun double(block: ByteArray): ByteArray {
        val result = ByteArray(BLOCK) { i ->
            val carry = if (i < BLOCK - 1) (block[i + 1].toInt() and 0xFF) ushr 7 else 0
            ((block[i].toInt() shl 1) or carry).toByte()
        }
        if (block[0] < 0) result[BLOCK - 1] = result[BLOCK - 1] xor 0x87.toByte()
        return result
    }
}
