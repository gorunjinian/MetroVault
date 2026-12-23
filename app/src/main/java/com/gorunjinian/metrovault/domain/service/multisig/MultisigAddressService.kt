package com.gorunjinian.metrovault.domain.service.multisig

import com.gorunjinian.metrovault.core.logging.AppLog
import com.gorunjinian.metrovault.data.model.BitcoinAddress
import com.gorunjinian.metrovault.data.model.MultisigConfig
import com.gorunjinian.metrovault.data.model.MultisigScriptType
import com.gorunjinian.metrovault.data.model.Result
import com.gorunjinian.metrovault.domain.service.bitcoin.SerializedXpub
import com.gorunjinian.vaultovich.ScriptType
import com.gorunjinian.vaultovich.*
import com.gorunjinian.vaultovich.MultisigScriptType as VaultovichMultisigScriptType
import com.gorunjinian.vaultovich.utils.Either
import com.gorunjinian.metrovault.domain.service.bitcoin.AddressCheckResult
import com.gorunjinian.metrovault.domain.service.bitcoin.OutputScripts
import com.gorunjinian.metrovault.domain.service.util.BitcoinUtils
import com.gorunjinian.metrovault.domain.service.util.WalletConstants

/**
 * Service for generating and verifying multisig addresses.
 *
 * Generates P2WSH, P2SH-P2WSH and P2SH addresses from multisig configurations, for both
 * `sortedmulti` (keys sorted lexicographically) and `multi` (keys in descriptor order) wallets.
 */
class MultisigAddressService {

    companion object {
        private const val TAG = "MultisigAddressService"
    }

    /**
     * Result of address generation.
     * Returns Result<BitcoinAddress, String> where success carries the generated address and failure carries error message.
     */

    /**
     * Generates a multisig address at the specified index.
     *
     * @param config The multisig configuration with all cosigner xpubs
     * @param index Address index
     * @param isChange Whether this is a change address (1) or receive address (0)
     * @param isTestnet Whether to generate testnet addresses
     * @return Result<BitcoinAddress, String> with the generated address or error
     */
    fun generateMultisigAddress(
        config: MultisigConfig,
        index: Int,
        isChange: Boolean,
        isTestnet: Boolean
    ): Result<BitcoinAddress, String> {
        return try {
            val chainHash = BitcoinUtils.getChainHash(isTestnet)
            val changeIndex = if (isChange) 1L else 0L

            // Derive child public keys from each cosigner's xpub
            // Track failures for better error reporting
            val failedCosigners = mutableListOf<String>()
            val childPubKeys = config.cosigners.mapIndexedNotNull { i, cosigner ->
                deriveChildPublicKey(cosigner.xpub, changeIndex, index.toLong())
                    ?: run {
                        failedCosigners.add("cosigner ${i + 1} (fingerprint: ${cosigner.fingerprint})")
                        null
                    }
            }

            if (childPubKeys.size != config.n) {
                val failedList = failedCosigners.joinToString(", ")
                return Result.Error(
                    "Failed to derive keys from $failedList (got ${childPubKeys.size}/${config.n} keys)"
                )
            }

            val encoded = Bitcoin.addressFromPublicKeyScript(chainHash, scriptPubKey(config, childPubKeys))
            val address = when (encoded) {
                is Either.Right -> encoded.value
                is Either.Left -> return Result.Error("Failed to compute multisig address: ${encoded.value.message}")
            }

            val scriptType = when (config.scriptType) {
                MultisigScriptType.P2WSH -> ScriptType.P2WPKH // Closest match for display
                MultisigScriptType.P2SH_P2WSH -> ScriptType.P2SH_P2WPKH
                MultisigScriptType.P2SH -> ScriptType.P2PKH
            }

            Result.Success(
                BitcoinAddress(
                    address = address,
                    derivationPath = "multisig/$changeIndex/$index",
                    index = index,
                    isChange = isChange,
                    publicKey = "", // Multisig doesn't have single public key
                    scriptType = scriptType
                )
            )
        } catch (e: Exception) {
            AppLog.e(TAG, e) { "Failed to generate multisig address: ${e.message}" }
            Result.Error("Failed to generate address: ${e.message}")
        }
    }

    /**
     * Derives the expected output scriptPubKey for a specific (change, index) from the multisig
     * descriptor. Comparing raw scriptPubKey bytes (rather than encoded addresses) avoids
     * address-encoding edge cases (network prefix, case, bech32 vs bech32m).
     *
     * @return the scriptPubKey bytes, or null if key derivation fails
     */
    fun generateMultisigScriptPubKey(
        config: MultisigConfig,
        index: Int,
        isChange: Boolean
    ): ByteArray? {
        return try {
            val changeIndex = if (isChange) 1L else 0L
            val childPubKeys = config.cosigners.mapNotNull { cosigner ->
                deriveChildPublicKey(cosigner.xpub, changeIndex, index.toLong())
            }
            if (childPubKeys.size != config.n) return null
            Script.write(scriptPubKey(config, childPubKeys))
        } catch (e: Exception) {
            AppLog.e(TAG) { "Failed to derive multisig scriptPubKey: ${e.message}" }
            null
        }
    }

    /**
     * The registered wallet as vaultovich's [MultisigAccount], the input `Psbt.verifyOutput` checks
     * outputs against. Each cosigner key carries the descriptor's key origin as its path; see
     * [accountKey] for why it is not decoded with the library's own decoder.
     *
     * @return null if any cosigner's fingerprint, derivation path or key cannot be read
     */
    fun toMultisigAccount(config: MultisigConfig): MultisigAccount? {
        return try {
            val cosigners = config.cosigners.map { cosigner ->
                val accountPath = KeyPath(cosigner.derivationPath.replace('H', 'h'))
                Cosigner(
                    masterFingerprint = cosigner.fingerprint.toLong(16),
                    accountPath = accountPath,
                    accountKey = accountKey(cosigner.xpub, accountPath) ?: return null
                )
            }
            MultisigAccount(
                threshold = config.m,
                cosigners = cosigners,
                scriptType = when (config.scriptType) {
                    MultisigScriptType.P2WSH -> VaultovichMultisigScriptType.P2WSH
                    MultisigScriptType.P2SH_P2WSH -> VaultovichMultisigScriptType.P2SH_P2WSH
                    MultisigScriptType.P2SH -> VaultovichMultisigScriptType.P2SH
                },
                // Cosigners are in descriptor order, which is the script order for `multi`
                sortedKeys = config.sortedKeys
            )
        } catch (e: Exception) {
            AppLog.e(TAG) { "Failed to build multisig account: ${e.message}" }
            null
        }
    }

    /**
     * Checks if an address belongs to the multisig wallet.
     *
     * Compared as output scripts: [address] is decoded on the wallet's network and its script is
     * matched byte for byte against [generateMultisigScriptPubKey] at each index. A string that is
     * not a valid address there belongs to no wallet; a Base58 string that differs from one of ours
     * only in case is another address.
     */
    fun checkAddressBelongsToMultisig(
        address: String,
        config: MultisigConfig,
        isTestnet: Boolean,
        scanRange: Int = WalletConstants.MULTISIG_ADDRESS_GAP
    ): AddressCheckResult {
        val script = OutputScripts.scriptOf(address, BitcoinUtils.getChainHash(isTestnet))?.toByteArray()
            ?: return AddressCheckResult(false, null, null, null)
        for (isChange in listOf(false, true)) {
            for (i in 0 until scanRange) {
                if (generateMultisigScriptPubKey(config, i, isChange)?.contentEquals(script) == true) {
                    return AddressCheckResult(true, "multisig/${if (isChange) 1 else 0}/$i", i, isChange)
                }
            }
        }
        return AddressCheckResult(false, null, null, null)
    }

    // ==================== Private Helpers ====================

    /**
     * Derives `xpub/changeIndex/addressIndex` with vaultovich's BIP-32 public derivation.
     * The xpub should already be at the account level (e.g., m/48'/0'/0'/2').
     */
    private fun deriveChildPublicKey(xpubString: String, changeIndex: Long, addressIndex: Long): PublicKey? {
        val accountKey = accountKey(xpubString) ?: return null
        return try {
            accountKey.derivePublicKey(listOf(changeIndex, addressIndex)).publicKey
        } catch (e: Exception) {
            // A hardened index, or an IL outside the curve order (probability below 2^-127)
            AppLog.e(TAG) { "Failed to derive child key from xpub: ${e.message}" }
            null
        }
    }

    /**
     * A cosigner's account key at [path], read with [SerializedXpub] so that inconsistent depth
     * bytes don't refuse it.
     *
     * @return null if [xpubString] is not a 78-byte extended public key holding a valid point
     */
    private fun accountKey(xpubString: String, path: KeyPath = KeyPath.empty): DeterministicWallet.ExtendedPublicKey? {
        // Public prefixes only, single-sig (lowercase) and BIP48 multisig (uppercase) alike
        val key = SerializedXpub.read(xpubString.trim())
            ?.takeIf { it.prefix in DeterministicWallet.mainnetPublicPrefixes || it.prefix in DeterministicWallet.testnetPublicPrefixes }
            ?.let { runCatching { it.toPublicKey(path) }.getOrNull() }
        if (key == null) AppLog.e(TAG) { "Failed to decode xpub" }
        return key
    }

    /**
     * The wallet's output script for one set of derived cosigner keys:
     * `OP_m <pubkey1> … <pubkeyN> OP_n OP_CHECKMULTISIG`, wrapped for the script type.
     * [childPubKeys] must be in cosigner (descriptor) order: `sortedmulti` sorts them
     * lexicographically (BIP-67), `multi` keeps that order. [toMultisigAccount] follows the same rule.
     */
    private fun scriptPubKey(config: MultisigConfig, childPubKeys: List<PublicKey>): List<ScriptElt> {
        val keys = if (config.sortedKeys) childPubKeys.sortedBy { it.toHex() } else childPubKeys
        val multisig = Script.createMultiSigMofN(config.m, keys)
        return when (config.scriptType) {
            MultisigScriptType.P2WSH -> Script.pay2wsh(multisig)
            MultisigScriptType.P2SH_P2WSH -> Script.pay2sh(Script.pay2wsh(multisig))
            MultisigScriptType.P2SH -> Script.pay2sh(multisig)
        }
    }
}