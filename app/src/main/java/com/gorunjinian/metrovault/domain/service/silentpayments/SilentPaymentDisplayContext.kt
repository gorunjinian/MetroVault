package com.gorunjinian.metrovault.domain.service.silentpayments

import com.gorunjinian.vaultovich.ScriptType
import com.gorunjinian.vaultovich.DeterministicWallet
import com.gorunjinian.vaultovich.PrivateKey

/**
 * Wallet keys needed to resolve silent-payment recipient outputs for display: the actual
 * `bc1p…` taproot output is derived from the spent input keys, so showing it on the confirmation
 * screen requires the active wallet's keys. When absent (multisig, or keys unavailable), SP
 * outputs are shown as ordinary outputs, without the `sp1q…` address nothing here checked.
 *
 * @param spendPrivateKey the BIP-352 spend key (`b_spend`) when the active wallet is a
 * silent-payment wallet, so inputs spending received SP outputs (`PSBT_IN_SP_TWEAK`) resolve too.
 */
data class SilentPaymentDisplayContext(
    val masterPrivateKey: DeterministicWallet.ExtendedPrivateKey,
    val accountPrivateKey: DeterministicWallet.ExtendedPrivateKey,
    val scriptType: ScriptType,
    val spendPrivateKey: PrivateKey? = null,
)
