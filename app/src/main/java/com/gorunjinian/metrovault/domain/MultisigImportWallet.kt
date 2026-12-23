package com.gorunjinian.metrovault.domain

import com.gorunjinian.metrovault.data.model.MultisigConfig
import com.gorunjinian.metrovault.data.model.WalletMetadata
import com.gorunjinian.metrovault.domain.manager.LocalCosignerCheck
import com.gorunjinian.metrovault.domain.service.bitcoin.PassphraseFingerprint
import kotlinx.coroutines.flow.StateFlow

/**
 * What Import Multisig takes from [Wallet]. It is an interface of its own so the import can be
 * tested, which a [Wallet] (it needs a Context) doesn't allow.
 */
interface MultisigImportWallet {
    val wallets: StateFlow<List<WalletMetadata>>
    suspend fun checkLocalCosigners(config: MultisigConfig): LocalCosignerCheck
    suspend fun createMultisigWallet(name: String, config: MultisigConfig): String?
    fun passphraseFingerprint(mnemonic: List<String>, passphrase: String, expected: Collection<String>): PassphraseFingerprint?
    suspend fun setSessionKeyPassphrase(keyId: String, passphrase: String)
    fun clearSessionKeyPassphrase(keyId: String)
}
