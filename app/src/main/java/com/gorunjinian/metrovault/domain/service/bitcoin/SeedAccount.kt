package com.gorunjinian.metrovault.domain.service.bitcoin

import com.gorunjinian.metrovault.data.model.AddressFormat
import com.gorunjinian.metrovault.data.model.DerivationPaths
import com.gorunjinian.metrovault.data.model.WalletState
import com.gorunjinian.metrovault.domain.service.psbt.SingleSigSigningScope
import com.gorunjinian.metrovault.domain.service.silentpayments.SilentPaymentWalletService
import com.gorunjinian.metrovault.domain.service.util.BitcoinUtils
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.KeyPath
import com.gorunjinian.vaultovich.PrivateKey
import com.gorunjinian.vaultovich.ScriptType

/**
 * One account of a seed, with what its path says about it: what a PSBT or a scanned key is checked
 * against and signed with.
 *
 * @param path The account's path (`m/84'/0'/0'`, or a cosigner's `m/48'/0'/0'/2'`)
 * @property key The private key at [path]
 */
class SeedAccount(
    val master: DeterministicWallet.ExtendedPrivateKey,
    path: String,
    val key: DeterministicWallet.ExtendedPrivateKey = master.derivePrivateKey(KeyPath(path)),
) {
    val path = KeyPath(path)

    /** The single-key format of [path], or null for a path without one (such as BIP-48 multisig). */
    val format: AddressFormat? = AddressFormat.of(this.path)

    /** P2WPKH where [path] names no address type of its own, as a silent payment or BIP-48 path. */
    val scriptType: ScriptType = DerivationPaths.getScriptType(path)
    val isTestnet = DerivationPaths.isTestnet(path)
    val number = DerivationPaths.getAccountNumber(path)
    val publicKey: DeterministicWallet.ExtendedPublicKey = key.extendedPublicKey

    /** The master key's fingerprint, as PSBTs name it. */
    val fingerprint: Long = BitcoinUtils.computeFingerprintLong(master.publicKey)
    val fingerprintHex: String get() = BitcoinUtils.computeFingerprintHex(master.publicKey)

    /** A silent payment account's BIP-352 spend key (`b_spend`); null for any other account. */
    val spendKey: PrivateKey? by lazy {
        if (format?.isSilentPayment == true) SilentPaymentWalletService.deriveKeys(master, number, isTestnet).spendPrivateKey else null
    }

    /** What a single-key wallet at this account signs. */
    val scope: SingleSigSigningScope get() = SingleSigSigningScope(path, scriptType)

    override fun toString(): String = "SeedAccount($path)"
}

/** The account this wallet is at, or null when it has no private keys. */
fun WalletState.account(): SeedAccount? {
    val master = getMasterPrivateKey() ?: return null
    return SeedAccount(master, derivationPath, getAccountPrivateKey() ?: return null)
}
