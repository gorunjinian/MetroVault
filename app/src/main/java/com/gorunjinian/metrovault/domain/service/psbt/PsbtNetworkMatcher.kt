package com.gorunjinian.metrovault.domain.service.psbt

import com.gorunjinian.metrovault.data.model.DerivationPaths
import com.gorunjinian.metrovault.data.model.MultisigConfig
import com.gorunjinian.metrovault.data.model.PsbtNetworkMismatch
import com.gorunjinian.metrovault.data.model.PsbtNetworkMismatch.OpenWallet
import com.gorunjinian.metrovault.data.model.WalletMetadata
import com.gorunjinian.metrovault.domain.service.bitcoin.SeedAccount
import com.gorunjinian.metrovault.domain.service.bitcoin.addressUnder
import com.gorunjinian.metrovault.domain.service.multisig.MultisigChangeValidator
import com.gorunjinian.vaultovich.KeyPath
import com.gorunjinian.vaultovich.Psbt

/**
 * Whether a PSBT is for the network the open wallet isn't on, and what the user can do about it.
 * Null means "not that", not "fine to sign": the review and the signer decide that.
 */
internal class PsbtNetworkMatcher(private val multisigChangeValidator: MultisigChangeValidator) {

    /**
     * For an open single-key wallet, decided by [PsbtNetworkCheck].
     *
     * @param saved false for a stateless wallet, which has no setting to switch
     * @param others the session's other saved wallets, one of which may hold the keys already
     */
    fun forSingleKey(
        psbt: Psbt,
        account: SeedAccount,
        saved: Boolean,
        others: List<WalletMetadata>,
    ): PsbtNetworkMismatch? {
        val check = PsbtNetworkCheck(account)
        val keys = check.otherNetworkKeys(psbt).ifEmpty { return null }
        val isTestnet = !account.isTestnet
        return PsbtNetworkMismatch(
            isTestnet = isTestnet,
            wallet = if (saved) OpenWallet.SINGLE_KEY else OpenWallet.STATELESS,
            format = account.format,
            elsewhere = check.elsewhere(keys),
            otherWallet = holderOf(psbt, keys, isTestnet, others),
        )
    }

    /** For an open multisig wallet, decided by [MultisigChangeValidator.otherNetworkKeys]. */
    fun forMultisig(psbt: Psbt, config: MultisigConfig, others: List<WalletMetadata>): PsbtNetworkMismatch? {
        val keys = multisigChangeValidator.otherNetworkKeys(psbt, config).ifEmpty { return null }
        val isTestnet = !config.isTestnet()
        return PsbtNetworkMismatch(
            isTestnet = isTestnet,
            wallet = OpenWallet.MULTISIG,
            otherWallet = holderOf(psbt, keys, isTestnet, others),
        )
    }

    /** The name of the first of [wallets] on the PSBT's network that holds a key for each input in [keys]. */
    private fun holderOf(psbt: Psbt, keys: List<InputKey>, isTestnet: Boolean, wallets: List<WalletMetadata>): String? {
        val byInput = keys.groupBy { it.inputIndex }
        return wallets.firstOrNull { wallet ->
            val config = wallet.multisigConfig
            if (wallet.isMultisig) {
                config != null && config.isTestnet() == isTestnet &&
                    byInput.keys.all { multisigChangeValidator.spendsFrom(psbt.inputs[it], config) }
            } else {
                byInput.values.all { needed -> needed.any { holds(wallet, it) } }
            }
        }?.name
    }

    /** Whether a single-key [wallet] signs with [key], at the account and address type it is on now. */
    private fun holds(wallet: WalletMetadata, key: InputKey): Boolean {
        if (wallet.masterFingerprint.toLongOrNull(16) != key.fingerprint) return false
        val accountPath = wallet.getActiveDerivationPath()
        if (wallet.isSilentPayment) {
            val account = DerivationPaths.getAccountNumber(accountPath)
            return key.keyPath == KeyPath(DerivationPaths.silentPaymentSpend(account, DerivationPaths.isTestnet(accountPath)))
        }
        return runCatching { key.keyPath.addressUnder(KeyPath(accountPath)) }.getOrNull() != null
    }
}
