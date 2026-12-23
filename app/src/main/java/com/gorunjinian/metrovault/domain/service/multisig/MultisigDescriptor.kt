package com.gorunjinian.metrovault.domain.service.multisig

import com.gorunjinian.metrovault.data.model.MultisigScriptType
import com.gorunjinian.metrovault.data.model.Result
import com.gorunjinian.vaultovich.Descriptor
import com.gorunjinian.vaultovich.DeterministicWallet

/**
 * One multisig output descriptor, read by its grammar, and only in the forms MetroVault
 * represents exactly. Anything else is refused with the reason rather than read approximately,
 * since a descriptor read differently here than by the coordinator registers other keys or
 * another script than the one the coordinator uses.
 *
 * The reader walks the text once, character by character, with no regular expression, so its
 * cost grows linearly with the text.
 */
internal class MultisigDescriptor private constructor(
    val scriptType: MultisigScriptType,
    val sorted: Boolean,
    val threshold: Int,
    val keys: List<Key>,
    val branches: Branches
) {

    /** A cosigner key: master fingerprint (lower case), origin path as written, extended public key. */
    data class Key(val fingerprint: String, val path: String, val xpub: String)

    /** The address branches a descriptor's keys name. */
    enum class Branches { RECEIVE_AND_CHANGE, RECEIVE, CHANGE }

    /** Whether [other] describes the same wallet, whatever branches each names. */
    fun sameWalletAs(other: MultisigDescriptor): Boolean =
        scriptType == other.scriptType && sorted == other.sorted && threshold == other.threshold && keys == other.keys

    companion object {

        // The grammar read here:
        //
        //   DESCRIPTOR := SCRIPT [ "#" CHECKSUM ]
        //   SCRIPT     := "wsh(" MULTI ")" | "sh(wsh(" MULTI "))" | "sh(" MULTI ")"
        //   MULTI      := ("multi(" | "sortedmulti(") THRESHOLD ( "," KEY )+ ")"
        //   KEY        := "[" FINGERPRINT ( "/" INDEX [ "'" | "h" ] )* "]" XPUB BRANCHES
        //   BRANCHES   := "/<0;1>/*" | "/0/*" | "/1/*"      and "/**" in a BSMS template
        //
        // FINGERPRINT is 8 hex digits and INDEX a decimal below 2^31 with no leading zero; "'" and
        // "h" are the hardened marks BIP-380 allows. Every key of one descriptor names the same
        // branches. No spaces, and nothing after the script but its checksum, which must match
        // (BIP-380). Every XPUB is 111 or 112 Base58 characters and must decode as an extended
        // public key (a point on the curve, BIP-32 test vector 5 refused), none repeated. Whether
        // the keys and their paths agree on one network is checked for every format, in the parser.

        /**
         * Reads [text], one descriptor. A BSMS descriptor template's keys may end in the template
         * wildcard when [allowTemplate]; they then name the receive and change branches, which is
         * how the record's path restrictions expand them.
         */
        fun read(text: String, allowTemplate: Boolean): Result<MultisigDescriptor, String> {
            val hash = text.indexOf('#')
            val body = (if (hash < 0) text else text.substring(0, hash)).trim()
            val descriptor = when (val read = readScript(body, allowTemplate)) {
                is Result.Success -> read.value
                is Result.Error -> return read
            }
            if (hash >= 0) checksumError(body, text.substring(hash + 1).trim())?.let { return Result.Error(it) }
            return Result.Success(descriptor)
        }

        /**
         * [text], a descriptor [read] took, with a BSMS template's wildcard written as the step
         * `<0;1>` and a wildcard: the same branches, in the form descriptor readers take (Bitcoin
         * Core, and this reader outside a BSMS record), so the wallet's own descriptor export
         * imports again. A checksum, if present, is recomputed for the new text.
         */
        fun withoutTemplate(text: String): String {
            if (TEMPLATE_BRANCHES !in text) return text
            val hash = text.indexOf('#')
            val body = (if (hash < 0) text else text.substring(0, hash)).trim().replace(TEMPLATE_BRANCHES, "/<0;1>/*")
            return if (hash < 0) body else "$body#${Descriptor.checksum(body)}"
        }

        /**
         * BIP-380: a descriptor's `#checksum`, when present, must match the text before it. It
         * catches a descriptor altered or corrupted between the coordinator and this device.
         */
        private fun checksumError(body: String, supplied: String): String? {
            if ('#' in supplied) return "Descriptor contains more than one '#'."
            val expected = runCatching { Descriptor.checksum(body) }.getOrNull()
                ?: return "Descriptor contains characters that are not allowed in a descriptor."
            if (supplied == expected) return null
            return "Descriptor checksum doesn't match its contents. It may have been altered or corrupted " +
                "on the way here; export it again from your coordinator."
        }

        private fun readScript(body: String, allowTemplate: Boolean): Result<MultisigDescriptor, String> {
            val reader = DescriptorReader(body)
            val (scriptType, closing) = when {
                reader.take("sh(wsh(") -> MultisigScriptType.P2SH_P2WSH to "))"
                reader.take("wsh(") -> MultisigScriptType.P2WSH to ")"
                reader.take("sh(") -> MultisigScriptType.P2SH to ")"
                else -> return Result.Error(NOT_A_MULTISIG)
            }
            val sorted = when {
                reader.take("sortedmulti(") -> true
                reader.take("multi(") -> false
                else -> return Result.Error(NOT_PLAIN_MULTISIG)
            }
            val threshold = reader.takeWhile { it in '0'..'9' }.takeIf { it.length in 1..2 }?.toInt()
                ?: return Result.Error("The descriptor's threshold isn't a number from 1 to 20.")

            val keys = mutableListOf<Key>()
            val branches = mutableSetOf<Branches>()
            while (reader.take(",")) {
                val (key, keyBranches) = when (val read = readKey(reader, keys.size + 1, allowTemplate)) {
                    is Result.Success -> read.value
                    is Result.Error -> return Result.Error(read.error)
                }
                keys.add(key)
                branches.add(keyBranches)
            }
            if (keys.isEmpty()) return Result.Error("The descriptor lists no keys after its threshold.")
            if (!reader.take(")") || !reader.take(closing)) {
                return Result.Error(
                    "The descriptor doesn't close where its key list ends (at character ${reader.position + 1}). " +
                        "MetroVault imports only a multi() or sortedmulti() of keys, with nothing beside it."
                )
            }
            if (!reader.atEnd) return Result.Error("The descriptor has text after its end. Export it again from your coordinator.")
            if (branches.size > 1) {
                return Result.Error(
                    "The keys of this descriptor derive from different branches. MetroVault takes a descriptor " +
                        "whose keys all end in /<0;1>/*, all in /0/*, or all in /1/*."
                )
            }
            keysError(keys)?.let { return Result.Error(it) }
            return Result.Success(MultisigDescriptor(scriptType, sorted, threshold, keys, branches.single()))
        }

        private fun readKey(reader: DescriptorReader, number: Int, allowTemplate: Boolean): Result<Pair<Key, Branches>, String> {
            // Not "no origin": nothing is there at all, as when a QR code's key couldn't be written
            if (reader.atEnd || reader.peek() == ',' || reader.peek() == ')') {
                return Result.Error("Key $number is missing: the descriptor has nothing where it should be.")
            }
            if (!reader.take("[")) {
                return Result.Error(
                    "Key $number has no origin. MetroVault needs every key as [fingerprint/path]xpub, " +
                        "to know which key is whose."
                )
            }
            val fingerprint = reader.takeWhile { it.isHexDigit() }
            if (fingerprint.length != 8) return Result.Error("Key $number's origin doesn't start with an 8-digit hex fingerprint.")
            val path = StringBuilder()
            while (reader.take("/")) {
                val digits = reader.takeWhile { it in '0'..'9' }
                val index = digits.takeIf { it.length in 1..10 }?.toLong()
                if (index == null || index >= HARDENED) {
                    return Result.Error("Key $number's origin path has a step that isn't an index below 2^31.")
                }
                // The network check and the comparison of one wallet's descriptors read a path as
                // text, so 01' must not pass for 1'. Descriptor writers such as Bitcoin Core don't
                // write a leading zero.
                if (digits.length > 1 && digits.first() == '0') {
                    return Result.Error("Key $number's origin path writes an index with a leading zero ($digits).")
                }
                if (path.isNotEmpty()) path.append('/')
                path.append(digits)
                val mark = reader.peek()
                if (mark != null && mark in HARDENED_MARKS) path.append(reader.next())
            }
            if (!reader.take("]")) return Result.Error("Key $number's origin isn't a fingerprint and a path of indexes.")

            val xpub = reader.takeWhile { it in BASE58 }
            // Checked before decoding, whose cost grows with the square of the length
            if (xpub.length !in EXTENDED_KEY_LENGTHS) return Result.Error(notAnExtendedPublicKey(number))
            val branches = when {
                reader.take("/<0;1>/*") -> Branches.RECEIVE_AND_CHANGE
                reader.take("/0/*") -> Branches.RECEIVE
                reader.take("/1/*") -> Branches.CHANGE
                allowTemplate && reader.take(TEMPLATE_BRANCHES) -> Branches.RECEIVE_AND_CHANGE
                else -> return Result.Error(
                    "Key $number doesn't end in /<0;1>/*, /0/* or /1/*. MetroVault derives receive " +
                        "addresses at /0/* and change at /1/* only."
                )
            }
            return Result.Success(Key(fingerprint.lowercase(), path.toString(), xpub) to branches)
        }

        /**
         * Each key decodes as an extended public key and none is repeated. A private key never
         * gets here: the parser refuses a setup that holds one before reading it.
         */
        private fun keysError(keys: List<Key>): String? {
            val seen = mutableSetOf<String>()
            keys.forEachIndexed { i, key ->
                val (_, decoded) = runCatching { DeterministicWallet.ExtendedPublicKey.decode(key.xpub) }.getOrNull()
                    ?: return notAnExtendedPublicKey(i + 1)
                if (!seen.add(decoded.publickeybytes.toHex() + decoded.chaincode.toHex())) {
                    return "Key ${i + 1} appears twice in this descriptor."
                }
            }
            return null
        }

        private fun notAnExtendedPublicKey(number: Int) = "Key $number isn't a valid extended public key."

        private fun Char.isHexDigit() = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

        private const val HARDENED = 0x80000000L
        private val HARDENED_MARKS = setOf('\'', 'h')
        private const val TEMPLATE_BRANCHES = "/**"

        /** 82 bytes, a 78-byte extended key and its checksum, in Base58 (every version byte). */
        private val EXTENDED_KEY_LENGTHS = 111..112
        private val BASE58 = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz".toSet()

        /** Says "threshold" so the user sees what a multisig descriptor is made of. */
        const val NOT_A_MULTISIG =
            "This isn't a multisig descriptor MetroVault can import. It reads wsh(), sh(wsh()) and sh() " +
                "descriptors whose script is a multi() or sortedmulti() with a threshold and keys."

        private const val NOT_PLAIN_MULTISIG =
            "MetroVault imports only multi() and sortedmulti() multisig. This descriptor's script is " +
                "something else, which may let other keys or conditions spend."
    }
}

/** A cursor over a descriptor's text. */
private class DescriptorReader(private val text: String) {
    var position = 0
        private set

    val atEnd: Boolean get() = position == text.length

    fun peek(): Char? = text.getOrNull(position)

    fun next(): Char = text[position++]

    /** Moves past [literal] if the text continues with it. */
    fun take(literal: String): Boolean {
        if (!text.startsWith(literal, position)) return false
        position += literal.length
        return true
    }

    /** The run of characters from here that satisfy [accept], possibly empty. */
    fun takeWhile(accept: (Char) -> Boolean): String {
        val start = position
        while (position < text.length && accept(text[position])) position++
        return text.substring(start, position)
    }
}
