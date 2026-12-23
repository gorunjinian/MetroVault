package com.gorunjinian.metrovault.domain.service.scan

import com.gorunjinian.metrovault.data.model.AddressFormat
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.DeterministicWallet.hardened
import com.gorunjinian.vaultovich.KeyPath
import com.gorunjinian.vaultovich.ScriptType

/**
 * The address a scanned key is for, to compare what a scan claims with where its key sits.
 *
 * @property scriptType What a single key's address of this kind is; null for a multisig cosigner's
 */
internal enum class AddressKind(val scriptType: ScriptType?) {
    P2PKH(ScriptType.P2PKH),
    P2SH_P2WPKH(ScriptType.P2SH_P2WPKH),
    P2WPKH(ScriptType.P2WPKH),
    P2TR(ScriptType.P2TR),
    P2SH_P2WSH(null),
    P2WSH(null);

    companion object {
        fun of(scriptType: ScriptType): AddressKind = entries.first { it.scriptType == scriptType }

        /** By SLIP-132 version. `xpub` and `tpub` name no address type, so they never disagree with one. */
        fun ofVersion(prefix: Int): AddressKind? = when (prefix) {
            DeterministicWallet.ypub, DeterministicWallet.upub -> P2SH_P2WPKH
            DeterministicWallet.zpub, DeterministicWallet.vpub -> P2WPKH
            DeterministicWallet.Ypub, DeterministicWallet.Upub -> P2SH_P2WSH
            DeterministicWallet.Zpub, DeterministicWallet.Vpub -> P2WSH
            else -> null
        }

        /** The address type a standard path is for, or null for a path no standard assigns one. */
        fun ofPath(path: KeyPath): AddressKind? = if (path.path.firstOrNull() == hardened(48)) {
            when (path.path.getOrNull(3)) {
                hardened(1) -> P2SH_P2WSH
                hardened(2) -> P2WSH
                else -> null
            }
        } else {
            AddressFormat.of(path)?.scriptType?.let(::of)
        }
    }
}
