package com.gorunjinian.metrovault.domain.service.scan

import com.gorunjinian.vaultovich.Base58Check
import com.gorunjinian.vaultovich.Bitcoin
import com.gorunjinian.vaultovich.Block
import com.gorunjinian.vaultovich.BlockHash
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.DeterministicWallet.hardened
import com.gorunjinian.vaultovich.KeyPath
import com.gorunjinian.vaultovich.PublicKey
import com.gorunjinian.vaultovich.ScriptType
import com.gorunjinian.vaultovich.XonlyPublicKey
import com.gorunjinian.vaultovich.byteVector
import com.gorunjinian.vaultovich.byteVector32

/**
 * The first addresses a scanned key gives on its own, with no wallet to check it against: what a
 * watch-only wallet built from it should show.
 */
sealed interface KeyAddresses {
    /**
     * @property receive The address at /0/0
     * @property change The address at /1/0
     */
    data class Derived(val receive: String, val change: String, val scriptType: ScriptType) : KeyAddresses

    /** Nothing in the scan says which address type the key is for. */
    data object UnknownType : KeyAddresses

    /** A multisig cosigner's key: its addresses depend on the other cosigners' keys too. */
    data object Multisig : KeyAddresses

    /** Its descriptor derives addresses at [childPath], outside the receive and change branches. */
    data class OtherBranch(val childPath: String) : KeyAddresses

    /** The serialized key holds no usable public key. */
    data object Unreadable : KeyAddresses

    /**
     * Its `tr(` descriptor lets other keys or a script tree spend too: its addresses depend on
     * those, so they are not this key's BIP-86 ones.
     */
    data object OtherSpendPaths : KeyAddresses
}

object ScannedKeyAddresses {

    /**
     * The address type comes from what a watch-only wallet would go by: the key's descriptor, then
     * its SLIP-132 version (`zpub`, `ypub`, …), then the purpose its origin path names.
     */
    fun of(key: ScannedExtendedKey): KeyAddresses {
        val (prefix, data) = runCatching { Base58Check.decodeWithIntPrefix(key.xpub) }.getOrNull()
            ?: return KeyAddresses.Unreadable
        if (data.size != EXTENDED_KEY_PAYLOAD_SIZE) return KeyAddresses.Unreadable

        if (key.otherSpendPaths) return KeyAddresses.OtherSpendPaths
        val scriptType = when (val kind = addressKind(key, prefix)) {
            is Kind.SingleSig -> kind.scriptType
            Kind.Multisig -> return KeyAddresses.Multisig
            Kind.Unknown -> return KeyAddresses.UnknownType
        }
        val childPath = key.childPath
        if (childPath != null && childPath !in STANDARD_BRANCHES) return KeyAddresses.OtherBranch(childPath)

        return runCatching {
            // Built from the raw key and chain code: the version, depth and parent bytes don't
            // change the addresses, and a decoder would refuse keys whose depth bytes disagree
            val account = DeterministicWallet.ExtendedPublicKey(
                publickeybytes = data.copyOfRange(41, 74).byteVector(),
                chaincode = data.copyOfRange(9, 41).byteVector32(),
                depth = 0,
                path = KeyPath.empty,
                parent = 0L
            )
            val chainHash = chainHash(key.network)
            KeyAddresses.Derived(
                receive = address(account.derivePublicKey(0).derivePublicKey(0).publicKey, scriptType, chainHash),
                change = address(account.derivePublicKey(1).derivePublicKey(0).publicKey, scriptType, chainHash),
                scriptType = scriptType
            )
        }.getOrElse { KeyAddresses.Unreadable }
    }

    private sealed interface Kind {
        class SingleSig(val scriptType: ScriptType) : Kind
        data object Multisig : Kind
        data object Unknown : Kind
    }

    private fun addressKind(key: ScannedExtendedKey, prefix: Int): Kind {
        key.descriptorScript?.let { return Kind.SingleSig(it) }
        when (prefix) {
            DeterministicWallet.zpub, DeterministicWallet.vpub -> return Kind.SingleSig(ScriptType.P2WPKH)
            DeterministicWallet.ypub, DeterministicWallet.upub -> return Kind.SingleSig(ScriptType.P2SH_P2WPKH)
            DeterministicWallet.Zpub, DeterministicWallet.Vpub,
            DeterministicWallet.Ypub, DeterministicWallet.Upub -> return Kind.Multisig
        }
        val purpose = key.derivationPath
            ?.let { runCatching { KeyPath(it.replace('H', 'h')) }.getOrNull() }
            ?.path?.firstOrNull()
        return when (purpose) {
            hardened(44) -> Kind.SingleSig(ScriptType.P2PKH)
            hardened(49) -> Kind.SingleSig(ScriptType.P2SH_P2WPKH)
            hardened(84) -> Kind.SingleSig(ScriptType.P2WPKH)
            hardened(86) -> Kind.SingleSig(ScriptType.P2TR)
            hardened(48) -> Kind.Multisig
            else -> Kind.Unknown
        }
    }

    private fun address(publicKey: PublicKey, scriptType: ScriptType, chainHash: BlockHash) =
        when (scriptType) {
            ScriptType.P2PKH -> Bitcoin.computeP2PkhAddress(publicKey, chainHash)
            ScriptType.P2SH_P2WPKH -> Bitcoin.computeP2ShOfP2WpkhAddress(publicKey, chainHash)
            ScriptType.P2WPKH -> Bitcoin.computeP2WpkhAddress(publicKey, chainHash)
            ScriptType.P2TR -> Bitcoin.computeBIP86Address(XonlyPublicKey(publicKey), chainHash)
        }

    private fun chainHash(network: ScanNetwork) = when (network) {
        ScanNetwork.MAINNET -> Block.LivenetGenesisBlock.hash
        ScanNetwork.TESTNET -> Block.Testnet4GenesisBlock.hash
        ScanNetwork.REGTEST -> Block.RegtestGenesisBlock.hash
    }

    /** Version bytes excluded: depth, parent, child number, chain code and key. */
    private const val EXTENDED_KEY_PAYLOAD_SIZE = 74

    private val STANDARD_BRANCHES = setOf("0/*", "1/*", "<0;1>/*")
}
