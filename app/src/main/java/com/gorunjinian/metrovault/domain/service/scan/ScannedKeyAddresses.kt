package com.gorunjinian.metrovault.domain.service.scan

import com.gorunjinian.metrovault.domain.service.bitcoin.AddressService
import com.gorunjinian.metrovault.domain.service.bitcoin.SerializedXpub
import com.gorunjinian.vaultovich.DeterministicWallet.hardened
import com.gorunjinian.vaultovich.ScriptType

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
}

object ScannedKeyAddresses {

    /**
     * The address type comes from what a watch-only wallet would go by: the key's descriptor, then
     * its SLIP-132 version (`zpub`, `ypub`, …), then the purpose its origin path names.
     */
    fun of(key: ScannedExtendedKey): KeyAddresses {
        val serialized = SerializedXpub.read(key.xpub) ?: return KeyAddresses.Unreadable
        val path = key.originPath
        val kind = key.descriptorScript?.let(AddressKind::of)
            ?: AddressKind.ofVersion(serialized.prefix)
            ?: path?.let(AddressKind::ofPath)
        // A BIP-48 path is a cosigner's whatever script it names
        if (kind == null && path?.path?.firstOrNull() != hardened(48)) return KeyAddresses.UnknownType
        val scriptType = kind?.scriptType ?: return KeyAddresses.Multisig
        key.otherBranch?.let { return KeyAddresses.OtherBranch(it) }

        return runCatching {
            val account = serialized.toPublicKey()
            fun firstAddress(branch: Long) = AddressService.encodeAddress(
                account.derivePublicKey(branch).derivePublicKey(0).publicKey, scriptType, key.network.chainHash
            )
            KeyAddresses.Derived(receive = firstAddress(0), change = firstAddress(1), scriptType = scriptType)
        }.getOrElse { KeyAddresses.Unreadable }
    }
}
