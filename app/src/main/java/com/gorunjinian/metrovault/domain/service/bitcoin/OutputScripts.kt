package com.gorunjinian.metrovault.domain.service.bitcoin

import com.gorunjinian.vaultovich.Bitcoin
import com.gorunjinian.vaultovich.Block
import com.gorunjinian.vaultovich.BlockHash
import com.gorunjinian.vaultovich.ByteVector
import com.gorunjinian.vaultovich.Script
import com.gorunjinian.vaultovich.byteVector
import com.gorunjinian.vaultovich.utils.Either

/**
 * Output scripts and the addresses that stand for them, matched by script bytes.
 *
 * vaultovich names a script's address by its shape: its templates check how many bytes a push
 * carries, not the opcode that pushes them. So `OP_0 OP_PUSHDATA1 0x14 <20 bytes>` gets the same
 * `bc1q…` address as the P2WPKH script `OP_0 0x14 <20 bytes>`, although it is not a witness program
 * and anyone can spend it; P2PKH, P2SH, P2WSH and P2TR scripts written with a longer push than
 * needed are named the same way. An address is therefore only taken to stand for a script when
 * the address's own script is the same bytes.
 */
internal object OutputScripts {

    /**
     * The address of [script] on [chainHash]: the one whose output script is exactly these bytes,
     * or null when there is none.
     */
    fun addressOf(script: ByteVector, chainHash: BlockHash): String? =
        nominalAddressOf(script, chainHash)?.takeIf { scriptOf(it, chainHash) == script }

    /**
     * The address vaultovich gives [script], picked by the script's shape (see [OutputScripts]);
     * null when it gives none. Only [addressOf]'s answer may be shown as the script's address.
     */
    fun nominalAddressOf(script: ByteVector, chainHash: BlockHash): String? = runCatching {
        (Bitcoin.addressFromPublicKeyScript(chainHash, Script.parse(script)) as? Either.Right)?.value
    }.getOrNull()

    /**
     * Whether [script] has an address's shape but not that address's bytes: vaultovich names an
     * address for it ([nominalAddressOf]), and [addressOf] finds none. The address it resembles is
     * not where its coins go. Such a script is a standard template written with a longer push than
     * needed, which Bitcoin Core does not relay, or a witness program of version 1 to 16 whose
     * length vaultovich does not decode (other than 20 or 32 bytes), which anyone can spend today.
     * No honest wallet pays either. [PAY_TO_ANCHOR] is the exception: [scriptOf] reads its address
     * back. The answer is the same on every network.
     */
    fun isLookalike(script: ByteVector): Boolean {
        val chainHash = Block.LivenetGenesisBlock.hash
        val nominal = nominalAddressOf(script, chainHash) ?: return false
        return scriptOf(nominal, chainHash) != script
    }

    /**
     * The output script [address] pays on [chainHash], or null when it is not a valid address
     * there. Base58 is case-sensitive, so a Base58 string that differs from an address only in
     * case is another address, or none; bech32 is read in either case, but not in mixed case.
     */
    fun scriptOf(address: String, chainHash: BlockHash): ByteVector? = runCatching {
        (Bitcoin.addressToPublicKeyScript(chainHash, address) as? Either.Right)?.value
            ?.let { Script.write(it).byteVector() }
    }.getOrNull() ?: PAY_TO_ANCHOR.takeIf { isPayToAnchorAddress(address, chainHash) }

    /**
     * Pay-to-anchor, `OP_1 <0x4e73>`: a 2-byte witness program that Bitcoin Core relays, used for
     * the fee-bumping anchor outputs of a transaction. vaultovich names its address but decodes only
     * 20- and 32-byte programs, so [scriptOf] reads this one back itself. Any other script of that
     * shape, the same program written with a longer push included, still has no address.
     */
    val PAY_TO_ANCHOR = ByteVector("51024e73")

    private fun isPayToAnchorAddress(address: String, chainHash: BlockHash): Boolean {
        val anchor = nominalAddressOf(PAY_TO_ANCHOR, chainHash) ?: return false
        return address == anchor || address == anchor.uppercase()
    }
}
