package com.gorunjinian.metrovault.data.model

import com.gorunjinian.metrovault.core.util.NetworkUtils
import com.gorunjinian.vaultovich.ScriptType

/**
 * The derivation paths wallets use, as text: `m/purpose'/coin'/account'` (BIP-44), with the purpose
 * of an [AddressFormat] and BIP-44's coin type, 0' on mainnet and 1' on every test network.
 */
object DerivationPaths {
    /** Where a new wallet starts: the first Native SegWit account on mainnet. */
    const val NATIVE_SEGWIT = "m/84'/0'/0'"

    /** The path of [format]'s account number [account]. */
    fun account(format: AddressFormat, account: Int = 0, testnet: Boolean = false): String =
        "m/${format.purpose}'/${coinType(testnet)}/$account'"

    /**
     * BIP-352 silent-payment spend key path: `m/352'/coin'/account'/0'/0`.
     * The spend private key (`b_spend`) never leaves the device.
     */
    fun silentPaymentSpend(account: Int = 0, testnet: Boolean = false): String =
        account(AddressFormat.SILENT_PAYMENTS, account, testnet) + "/0'/0"

    /**
     * BIP-352 silent-payment scan key path: `m/352'/coin'/account'/1'/0`.
     * The scan private key (`b_scan`) is exported once to the watching wallet.
     */
    fun silentPaymentScan(account: Int = 0, testnet: Boolean = false): String =
        account(AddressFormat.SILENT_PAYMENTS, account, testnet) + "/1'/0"

    /**
     * BIP48 script type constants:
     * - 1' = P2SH-P2WSH (Ypub/Upub)
     * - 2' = P2WSH native segwit (Zpub/Vpub)
     */
    enum class Bip48ScriptType(val value: String) {
        P2SH_P2WSH("1'"),
        P2WSH("2'");

        /** User-friendly display name */
        val displayName: String
            get() = when (this) {
                P2WSH -> "Native SegWit"
                P2SH_P2WSH -> "Wrapped SegWit"
            }
    }

    /** BIP-48 multisig cosigner path: `m/48'/coin'/account'/script'`. */
    fun bip48(
        account: Int = 0,
        scriptType: Bip48ScriptType = Bip48ScriptType.P2WSH,
        testnet: Boolean = false
    ): String = "m/48'/${coinType(testnet)}/$account'/${scriptType.value}"

    private fun coinType(testnet: Boolean) = if (testnet) "1'" else "0'"

    // === Reading a path ===

    private val ACCOUNT = Regex("""m/\d+'/\d+'/(\d+)'""")
    private val PURPOSE = Regex("""m/(\d+)'""")

    /** Extract account number from path, e.g. "m/84'/0'/5'" → 5 */
    fun getAccountNumber(path: String): Int = ACCOUNT.find(path)?.groupValues?.get(1)?.toIntOrNull() ?: 0

    /** Get purpose number from path, e.g. "m/84'/0'/5'" → 84 */
    fun getPurpose(path: String): Int = PURPOSE.find(path)?.groupValues?.get(1)?.toIntOrNull() ?: 84

    /** Check if a derivation path is for testnet (coin_type = 1') */
    fun isTestnet(path: String): Boolean = NetworkUtils.isTestnetPath(path)

    /** The script type of [path]'s format, P2WPKH for one without a script type of its own. */
    fun getScriptType(path: String): ScriptType = AddressFormat.fromPath(path).scriptType ?: ScriptType.P2WPKH

    /** [basePath]'s format and network at account number [account]. */
    fun withAccountNumber(basePath: String, account: Int): String =
        account(AddressFormat.fromPath(basePath), account, isTestnet(basePath))

    /**
     * [basePath]'s format on the network asked for, at account 0. For the create/import wizards'
     * testnet toggle; account selection is applied separately via [withAccountNumber].
     */
    fun forNetwork(basePath: String, testnet: Boolean): String =
        account(AddressFormat.fromPath(basePath), testnet = testnet)
}
