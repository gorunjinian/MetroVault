package com.gorunjinian.metrovault.core.util

/**
 * Centralized network (mainnet/testnet) detection utilities.
 *
 * Provides a single source of truth for determining whether keys,
 * derivation paths, or xpub strings belong to testnet or mainnet.
 */
object NetworkUtils {

    // ==================== Testnet xpub string prefixes ====================

    private val TESTNET_XPUB_PREFIXES = listOf(
        "tpub",  // BIP44 testnet public
        "tprv",  // BIP44 testnet private
        "upub",  // BIP49 testnet public (nested segwit)
        "uprv",  // BIP49 testnet private
        "vpub",  // BIP84 testnet public (native segwit)
        "vprv"   // BIP84 testnet private
        // Uppercase Vpub/Upub (BIP48 multisig) match too: the comparison is case-insensitive
    )

    // ==================== Derivation Path Detection ====================

    /**
     * Check if a derivation path is for testnet by examining the coin_type.
     * Per BIP-44, coin_type = 0' is mainnet, coin_type = 1' is testnet.
     *
     * @param derivationPath Path in format "m/84'/1'/0'" or "48h/1h/0h/2h"
     * @return true if coin_type = 1 (testnet)
     */
    fun isTestnetPath(derivationPath: String): Boolean {
        val steps = derivationPath.removePrefix("m/").removePrefix("M/").split("/").filter { it.isNotEmpty() }
        return steps.getOrNull(1)?.filterNot { it in "'hH" } == "1"
    }

    // ==================== Xpub String Detection ====================

    /**
     * Check if an xpub/xprv string is for testnet based on its prefix.
     *
     * @param xpub Extended public or private key string (e.g., "tpub...", "xpub...")
     * @return true if the prefix indicates testnet
     */
    fun isTestnetXpub(xpub: String): Boolean {
        val lower = xpub.lowercase()
        return TESTNET_XPUB_PREFIXES.any { lower.startsWith(it) }
    }

    // ==================== Convenience Methods ====================

    /** The network's name in running text. Never which test network: nothing here can tell them apart. */
    fun name(testnet: Boolean): String = if (testnet) "testnet" else "mainnet"

    /**
     * Determines testnet status from multiple sources, checking in order:
     * 1. Derivation path (if provided)
     * 2. Xpub string prefix (if provided)
     *
     * @param derivationPath Optional derivation path to check
     * @param xpub Optional xpub string to check
     * @return true if any indicator suggests testnet, false otherwise
     */
    fun isTestnet(derivationPath: String? = null, xpub: String? = null): Boolean =
        derivationPath?.let(::isTestnetPath) == true || xpub?.let(::isTestnetXpub) == true
}
