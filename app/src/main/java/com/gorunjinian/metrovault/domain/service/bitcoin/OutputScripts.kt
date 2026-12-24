package com.gorunjinian.metrovault.domain.service.bitcoin

import com.gorunjinian.vaultovich.Bech32
import com.gorunjinian.vaultovich.Bitcoin
import com.gorunjinian.vaultovich.Block
import com.gorunjinian.vaultovich.BlockHash
import com.gorunjinian.vaultovich.ByteVector
import com.gorunjinian.vaultovich.OP_PUSHDATA
import com.gorunjinian.vaultovich.Script
import com.gorunjinian.vaultovich.byteVector
import com.gorunjinian.vaultovich.utils.Either

/**
 * Output scripts and the addresses that stand for them, matched by script bytes.
 *
 * A script can have the shape of an address's script without being it: `OP_0 OP_PUSHDATA1 0x14
 * <20 bytes>` pushes the same data as the P2WPKH script `OP_0 0x14 <20 bytes>`, but it is not a
 * witness program and anyone can spend it. P2PKH, P2SH, P2WSH and P2TR scripts can be written with a
 * longer push than needed in the same way. So a witness program is recognized by its bytes
 * ([witnessProgram]), any other script is taken to stand for an address only when the address's own
 * script is the same bytes, and a script that has only the shape is told apart ([isLookalike]).
 * None of this depends on whether vaultovich gives such a script an address: it did up to 0.3.1.
 */
internal object OutputScripts {

    /**
     * The address of [script] on [chainHash]: the one whose output script is exactly these bytes,
     * or null when there is none. Every witness program ([witnessProgram]) has its BIP-173/BIP-350
     * address, whether or not a soft fork defines its version and length, except a version 0
     * program that is not 20 or 32 bytes long. Any other script has the address vaultovich names
     * for it only when that address pays exactly these bytes.
     */
    fun addressOf(script: ByteVector, chainHash: BlockHash): String? {
        val (version, program) = witnessProgram(script)
            ?: return runCatching {
                (Bitcoin.addressFromPublicKeyScript(chainHash, Script.parse(script)) as? Either.Right)?.value
            }.getOrNull()?.takeIf { scriptOf(it, chainHash) == script }
        if (version == 0 && program.size != 20 && program.size != 32) return null
        return runCatching { Bech32.encodeWitnessAddress(Bech32.hrp(chainHash), version.toByte(), program) }.getOrNull()
    }

    /**
     * The version and program of [script] when its bytes are a witness program as BIP-141 defines
     * one: `OP_0` or `OP_1`..`OP_16`, then a single direct push of 2 to 40 bytes, and nothing else.
     * Null for any other script, such as the same program pushed with `OP_PUSHDATA1`, followed by
     * another byte, or with `OP_1NEGATE` for its version.
     */
    fun witnessProgram(script: ByteVector): Pair<Int, ByteArray>? {
        val bytes = script.toByteArray()
        if (bytes.size !in 4..42 || (bytes[1].toInt() and 0xff) != bytes.size - 2) return null
        val version = when (val op = bytes[0].toInt() and 0xff) {
            0x00 -> 0
            in 0x51..0x60 -> op - 0x50
            else -> return null
        }
        return version to bytes.copyOfRange(2, bytes.size)
    }

    /**
     * [script] with every push written with the smallest opcode for its length, which is how an
     * address's script pushes its data; null when it can't be parsed.
     */
    private fun withSmallestPushes(script: ByteVector): ByteVector? = runCatching {
        Script.write(Script.parse(script).map { if (it is OP_PUSHDATA) OP_PUSHDATA(it.data) else it }).byteVector()
    }.getOrNull()

    /**
     * Whether [script] would pass for an address but has none ([addressOf]): it has one once its
     * pushes are the smallest, or it is a version 0 witness program that is not 20 or 32 bytes
     * long. The first is a standard template written with a longer push than needed, and so not
     * that template: a witness program written that way is no witness program, and anyone can spend
     * it; a P2SH one is a bare hash lock, spendable by anyone who knows the redeem script; a P2PKH
     * one still needs the key, but its owner's wallet never sees it. The second is unspendable
     * (BIP-141). Bitcoin Core relays neither, and no honest wallet pays either. A witness program
     * of version 1 to 16 is never one, whatever its length. The answer is the same on every network.
     */
    fun isLookalike(script: ByteVector): Boolean {
        if (hasAddress(script)) return false
        return witnessProgram(script) != null || withSmallestPushes(script)?.let(::hasAddress) == true
    }

    /** Whether [script] has an address ([addressOf]), which it then has on every network. */
    fun hasAddress(script: ByteVector): Boolean = addressOf(script, Block.LivenetGenesisBlock.hash) != null

    /**
     * The output script [address] pays on [chainHash], or null when it is not a valid address
     * there. Base58 is case-sensitive, so a Base58 string that differs from an address only in
     * case is another address, or none; bech32 is read in either case, but not in mixed case. A
     * segwit address is read for every version and program length BIP-173 and BIP-350 allow,
     * including those vaultovich does not decode (it reads 20- and 32-byte programs only).
     */
    fun scriptOf(address: String, chainHash: BlockHash): ByteVector? = runCatching {
        (Bitcoin.addressToPublicKeyScript(chainHash, address) as? Either.Right)?.value
            ?.let { Script.write(it).byteVector() }
    }.getOrNull() ?: witnessScriptOf(address, chainHash)

    /**
     * The network [address] is valid on, or null when it is on none. Testnet and regtest share
     * their Base58 prefixes, so such an address counts as testnet.
     */
    fun chainOf(address: String): BlockHash? =
        listOf(Block.LivenetGenesisBlock, Block.Testnet4GenesisBlock, Block.RegtestGenesisBlock)
            .map { it.hash }.firstOrNull { scriptOf(address, it) != null }

    /**
     * [text] in lower case when it is bech32 written all in upper case, as QR codes do to stay
     * small; otherwise as it is. Base58 and mixed-case bech32 keep their case, which changes what
     * the first means and makes the second invalid.
     */
    fun normalizeBech32Case(text: String): String {
        val lower = text.lowercase()
        return if (BECH32_PREFIXES.any(lower::startsWith) && text == text.uppercase()) lower else text
    }

    private val BECH32_PREFIXES = listOf("bc1", "tb1", "bcrt1", "sp1", "tsp1")

    private fun witnessScriptOf(address: String, chainHash: BlockHash): ByteVector? = runCatching {
        // Checks the checksum (bech32 for version 0, bech32m above), the version and the length
        val (hrp, version, program) = Bech32.decodeWitnessAddress(address)
        if (hrp != Bech32.hrp(chainHash)) return null
        val versionOp = if (version == 0.toByte()) 0x00 else 0x50 + version
        (byteArrayOf(versionOp.toByte(), program.size.toByte()) + program).byteVector()
    }.getOrNull()
}
