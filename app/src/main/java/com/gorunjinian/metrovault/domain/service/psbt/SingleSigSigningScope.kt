package com.gorunjinian.metrovault.domain.service.psbt

import com.gorunjinian.metrovault.data.model.InputSigningRefusal
import com.gorunjinian.metrovault.domain.service.bitcoin.AddressService
import com.gorunjinian.vaultovich.ByteVector
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.Input
import com.gorunjinian.vaultovich.KeyPath
import com.gorunjinian.vaultovich.OP_PUSHDATA
import com.gorunjinian.vaultovich.PublicKey
import com.gorunjinian.vaultovich.Script
import com.gorunjinian.vaultovich.ScriptType
import com.gorunjinian.vaultovich.silentpayments.Bip374Fields

/**
 * What a single-sig wallet signs: keys on its own receive and change branches, `account/0/i` and
 * `account/1/i` below [accountPath], each spending the single-key script of the wallet's address
 * type ([scriptType]) for that key.
 *
 * [PsbtSigner] finds keys anywhere under the master key: at the path a PSBT declares, by the sweep
 * of other standard paths, or by the address lookup. One seed can hold several wallets (accounts,
 * address types, multisig setups), and a transaction names none of them, so a key being the seed's
 * does not make an input the open wallet's. The signer checks every key it resolves here before it
 * signs. An input outside the wallet is refused with the reason, and the wallet's own inputs are
 * still signed. The silent-payment sender checks the keys it sums here too, and refuses the whole
 * payment for such an input, since its outputs depend on every input's key. A received silent
 * payment is left to the receive pre-stage that signed it ([isReceivedSilentPayment]). A multisig
 * wallet is checked by `MultisigChangeValidator` instead.
 *
 * The key check holds whatever the PSBT says, since it decides which private key signs. The script
 * check compares the script the PSBT says the input spends, and that binds only when the signature
 * commits to it: always for taproot (BIP-341 signs every spent script) and for a legacy input
 * (its previous transaction is checked against the txid). A segwit v0 signature commits only to
 * its scriptCode (BIP-143), which is the same for P2WPKH and P2SH-P2WPKH of one key, and for a
 * P2WSH whose witness script is that P2PKH template. So when the previous transaction isn't
 * required (a single input, or "Sign Anyway"), a PSBT that names the wrong one of those scripts
 * still gets a signature that spends the other. The key in it is still one of this wallet's.
 */
class SingleSigSigningScope(
    private val accountPath: KeyPath,
    private val scriptType: ScriptType,
) {
    private val addressService = AddressService()

    /**
     * Why the key at [keyPath] (below the master key), whose public key is [publicKey], may not
     * sign input [inputIndex]; null when it may.
     */
    internal fun refusal(inputIndex: Int, input: Input, keyPath: KeyPath, publicKey: PublicKey): InputSigningRefusal? {
        if (!onWalletBranches(keyPath)) {
            return InputSigningRefusal.OutsideWallet(inputIndex, keyPath.toString(), accountPath.toString())
        }
        // Without its UTXO the input cannot be signed at all, and vaultovich says so
        val scriptPubKey = PsbtUtils.getInputScriptPubKey(input) ?: return null
        // For taproot that is the BIP-86 output: one that commits to a script tree is not the wallet's
        if (scriptPubKey == addressService.createScriptPubKey(publicKey, scriptType)) return null
        return foreignScriptRefusal(inputIndex, input, scriptPubKey, keyPath, publicKey)
    }

    /**
     * Whether [input] spends a silent payment the wallet received: it carries PSBT_IN_SP_TWEAK. The
     * signer leaves it alone. `signSingleSig`'s receive pre-stage has signed it already, with the
     * spend key and the tweak once they gave the input's output key; the spend key is not on the
     * receive or change branches, so checking it here would refuse the input and withhold that
     * signature.
     */
    internal fun isReceivedSilentPayment(input: Input): Boolean =
        input.unknown.any { it.key.size() == 1 && it.key[0] == Bip374Fields.PSBT_IN_SP_TWEAK }

    /**
     * Whether [keyPath] is `accountPath/branch/index` with branch 0 (receive) or 1 (change) and an
     * unhardened index, where the wallet keeps its addresses. The index is not bounded: a coin at a
     * deep index is still the wallet's own.
     */
    private fun onWalletBranches(keyPath: KeyPath): Boolean {
        val account = accountPath.path
        val path = keyPath.path
        if (path.size != account.size + 2 || path.subList(0, account.size) != account) return false
        val branch = path[account.size]
        return (branch == 0L || branch == 1L) && !DeterministicWallet.isHardened(path[account.size + 1])
    }

    /**
     * The refusal for an input whose [scriptPubKey] is not the one the wallet makes for the key at
     * [keyPath]: [InputSigningRefusal.NotWalletScript] when that key could still sign it, null when
     * it could not.
     *
     * vaultovich signs only a script that pushes the key or its HASH160 (the scriptPubKey, the
     * redeem script or the witness script, whichever it signs), or a taproot output whose key it
     * derives from the key. Either is the wallet's key used outside the wallet. An input none of
     * whose scripts references the key is one the signer refuses anyway, as
     * [InputSigningRefusal.KeyMismatch], which says more precisely what is wrong.
     */
    private fun foreignScriptRefusal(
        inputIndex: Int,
        input: Input,
        scriptPubKey: ByteVector,
        keyPath: KeyPath,
        publicKey: PublicKey,
    ): InputSigningRefusal? {
        val isTaproot = runCatching { Script.isPay2tr(scriptPubKey) }.getOrDefault(false)
        val hash = ByteVector(publicKey.hash160())
        val scripts = listOfNotNull(runCatching { Script.parse(scriptPubKey) }.getOrNull(), input.redeemScript, input.witnessScript)
        val referencesKey = scripts.any { script ->
            script.any { it is OP_PUSHDATA && (it.data == publicKey.value || it.data == hash) }
        }
        return if (isTaproot || referencesKey) InputSigningRefusal.NotWalletScript(inputIndex, keyPath.toString()) else null
    }
}
