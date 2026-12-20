package com.gorunjinian.metrovault.data.model

/**
 * A PSBT that needs the open wallet's keys on the network the wallet isn't set to. It can't be
 * signed until the wallet is on that network, and reviewing it before then would mislead: its
 * addresses would be written for the wrong network, and its change wouldn't be recognized.
 *
 * @property isTestnet the PSBT's network. A PSBT can't tell the test networks apart, so this says
 *   "testnet" and never which one
 * @property wallet what kind of wallet is open, which decides whether it can switch
 * @property format the open wallet's address type, which switching keeps; null for a multisig wallet
 * @property elsewhere where the keys are if not at the open wallet's address type and account, so
 *   that switching the network alone would not be enough
 * @property otherWallet the name of a saved wallet already on that network that holds these keys
 */
data class PsbtNetworkMismatch(
    val isTestnet: Boolean,
    val wallet: OpenWallet,
    val format: AddressFormat? = null,
    val elsewhere: KeysElsewhere? = null,
    val otherWallet: String? = null,
) {
    enum class OpenWallet {
        /** A saved single-key wallet, whose network is a setting. */
        SINGLE_KEY,
        /** Its setup fixes the network: the cosigner keys are for one network only. */
        MULTISIG,
        /** Not saved, so there is no setting to change. */
        STATELESS,
    }

    /**
     * Whether "Switch to Testnet" (or Mainnet) is on offer. Not when the wallet has no address for
     * the key on either network: switching it would change the wallet for nothing.
     */
    val canSwitch: Boolean get() = wallet == OpenWallet.SINGLE_KEY && format != null && elsewhere != KeysElsewhere.OtherKey
}

/** Where a transaction's keys are, when the wallet wouldn't use them on the right network either. */
sealed interface KeysElsewhere {
    /** At another address type ([format]), another [account], or both; what doesn't differ is null. */
    data class OtherAccount(val format: AddressFormat?, val account: Int?) : KeysElsewhere

    /** At a path no single-key wallet uses, such as a multisig cosigner's. */
    data object OtherKey : KeysElsewhere
}
