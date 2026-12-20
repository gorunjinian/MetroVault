package com.gorunjinian.metrovault.domain.service.psbt

import com.gorunjinian.metrovault.domain.service.bitcoin.AddressService
import com.gorunjinian.metrovault.domain.service.bitcoin.SeedAccount
import com.gorunjinian.metrovault.domain.service.bitcoin.isOnNetwork
import com.gorunjinian.vaultovich.DeterministicWallet.hardened
import com.gorunjinian.vaultovich.DeterministicWallet.hardenedKeyIndex
import com.gorunjinian.vaultovich.DeterministicWallet.isHardened
import com.gorunjinian.vaultovich.Input
import com.gorunjinian.vaultovich.KeyPath
import com.gorunjinian.vaultovich.PrivateKey
import com.gorunjinian.vaultovich.Psbt

/**
 * Finds which of [account]'s seed's private keys signs an input of [psbt], without signing it:
 * [PsbtSigner] signs with the key, and the silent payment sender sums it. Both try the [declared]
 * key first, then look [byAddress].
 */
internal class PsbtKeyResolver(private val psbt: Psbt, private val account: SeedAccount) {

    /**
     * @property path Where the key sits below the master key
     * @property isAlternative Found at a standard path other than the one the PSBT declares
     */
    class ResolvedKey(val privateKey: PrivateKey, val path: KeyPath, val isAlternative: Boolean = false) {
        val publicKey = privateKey.publicKey()
    }

    /**
     * The key [input] declares under the seed's fingerprint, taproot or not (BIP-174, BIP-371). When
     * its path gives another key, or is the other network's, the key is looked for at the standard
     * paths instead ([standardPaths]).
     *
     * The other network's path is never used directly: a transaction carries no network tag, so a
     * testnet wallet that signed with the same seed's m/84'/0'/… key would hand out a valid mainnet
     * signature while every address on screen reads tb1….
     */
    fun declared(input: Input): ResolvedKey? =
        DeclaredKeys.declared(input, account.fingerprint).firstNotNullOfOrNull { claim ->
            val direct = claim.path
                .takeUnless { it.isOnNetwork(!account.isTestnet) }
                ?.let { path -> runCatching { keyAt(path, claim) }.getOrNull() }
            direct ?: standardPaths(claim.path).firstNotNullOfOrNull { path ->
                runCatching { keyAt(path, claim, isAlternative = true) }.getOrNull()
            }
        }

    private fun keyAt(path: KeyPath, claim: DeclaredKeys.Declared, isAlternative: Boolean = false): ResolvedKey? =
        ResolvedKey(account.master.derivePrivateKey(path).privateKey, path, isAlternative).takeIf { claim.matches(it.publicKey) }

    /**
     * The key of the account's address that [input] spends, whatever it declares. The first call
     * looks through the account's receive and change addresses, once for every input of the PSBT.
     */
    fun byAddress(input: Input): ResolvedKey? {
        val match = ownScripts[PsbtUtils.getInputScriptPubKey(input)] ?: return null
        val child = listOf(if (match.isChange == true) 1L else 0L, match.index?.toLong() ?: return null)
        return ResolvedKey(account.key.derivePrivateKey(child).privateKey, account.path.append(child))
    }

    private val ownScripts by lazy {
        val scripts = psbt.inputs.mapNotNullTo(HashSet()) { PsbtUtils.getInputScriptPubKey(it) }
        AddressService().findScripts(scripts, account.publicKey, account.scriptType)
    }

    /**
     * Where a key declared at [declared] may really be: coordinators rewrite paths (m/84' to m/48'
     * for a multisig) and normalize account numbers. The standard single-sig purposes, then BIP-48's
     * two script types, each at the declared account and accounts 0 to 9, on the wallet's own
     * network and below the same child path. None for a path that stops at the account.
     */
    private fun standardPaths(declared: KeyPath): Sequence<KeyPath> {
        val path = declared.path
        if (path.size < 4) return emptySequence()
        val coinType = hardened(if (account.isTestnet) 1 else 0)
        val child = path.drop(if (path.size >= 5 && isHardened(path[3])) 4 else 3)
        val accounts = (listOf(path[2].let { if (isHardened(it)) it - hardenedKeyIndex else it }) + (0L..9L)).distinct()
        return STANDARD_FORMS.asSequence().flatMap { forms ->
            accounts.asSequence().flatMap { number ->
                forms.asSequence().map { (purpose, scriptType) ->
                    KeyPath(listOfNotNull(hardened(purpose), coinType, hardened(number), scriptType?.let { hardened(it) }) + child)
                }
            }
        }
    }

    private companion object {
        /** Purposes, with the script type level BIP-48 adds: P2WPKH, P2PKH, P2SH-P2WPKH and P2TR; P2WSH and P2SH-P2WSH. */
        val STANDARD_FORMS = listOf(
            listOf(84L to null, 44L to null, 49L to null, 86L to null),
            listOf(48L to 2L, 48L to 1L),
        )
    }
}
