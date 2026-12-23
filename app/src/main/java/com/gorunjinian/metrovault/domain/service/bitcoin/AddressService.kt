package com.gorunjinian.metrovault.domain.service.bitcoin

import com.gorunjinian.metrovault.core.logging.AppLog
import com.gorunjinian.vaultovich.*
import com.gorunjinian.metrovault.data.model.BitcoinAddress
import com.gorunjinian.vaultovich.ScriptType
import com.gorunjinian.metrovault.domain.service.util.BitcoinUtils
import com.gorunjinian.metrovault.domain.service.util.WalletConstants

/**
 * Service responsible for Bitcoin address operations.
 * Handles address generation, address verification, and address key retrieval.
 */
class AddressService {

    companion object {
        private const val TAG = "AddressService"

        /** The address of type [scriptType] that [publicKey] has on [chainHash]; BIP-86's for taproot. */
        internal fun encodeAddress(publicKey: PublicKey, scriptType: ScriptType, chainHash: BlockHash): String =
            when (scriptType) {
                ScriptType.P2PKH -> Bitcoin.computeP2PkhAddress(publicKey, chainHash)
                ScriptType.P2SH_P2WPKH -> Bitcoin.computeP2ShOfP2WpkhAddress(publicKey, chainHash)
                ScriptType.P2WPKH -> Bitcoin.computeP2WpkhAddress(publicKey, chainHash)
                ScriptType.P2TR -> Bitcoin.computeBIP86Address(XonlyPublicKey(publicKey), chainHash)
            }
    }

    /**
     * Generates a Bitcoin address from an account public key.
     */
    fun generateAddress(
        accountPublicKey: DeterministicWallet.ExtendedPublicKey,
        index: Int,
        isChange: Boolean,
        scriptType: ScriptType,
        isTestnet: Boolean = false
    ): BitcoinAddress? {
        return try {
            val chainHash = BitcoinUtils.getChainHash(isTestnet)
            val changeIndex = if (isChange) 1L else 0L
            val addressKey = accountPublicKey
                .derivePublicKey(changeIndex)
                .derivePublicKey(index.toLong())

            val publicKey = addressKey.publicKey
            val address = encodeAddress(publicKey, scriptType, chainHash)

            val fullPath = "${accountPublicKey.path}/$changeIndex/$index"

            BitcoinAddress(
                address = address,
                derivationPath = fullPath,
                index = index,
                isChange = isChange,
                publicKey = publicKey.toHex(),
                scriptType = scriptType
            )
        } catch (_: Exception) {
            AppLog.e(TAG) { "Failed to generate address at index $index" }
            null
        }
    }

    /**
     * Data class for address key pair.
     */
    data class AddressKeyPair(
        val publicKey: String,      // Compressed public key (33 bytes hex, starts with 02 or 03)
        val privateKeyWIF: String   // Private key in WIF format (K/L for mainnet, c for testnet)
    )

    /**
     * Gets the public and private key for a specific address.
     * @param accountPrivateKey The wallet's account private key
     * @param index Address index
     * @param isChange Whether this is a change address
     * @param isTestnet Whether this is a testnet wallet (affects WIF encoding)
     * @return AddressKeyPair with public key (hex) and private key (WIF), or null on error
     */
    fun getAddressKeys(
        accountPrivateKey: DeterministicWallet.ExtendedPrivateKey,
        index: Int,
        isChange: Boolean,
        isTestnet: Boolean = false
    ): AddressKeyPair? {
        return try {
            val changeIndex = if (isChange) 1L else 0L
            val addressPrivateKey = accountPrivateKey
                .derivePrivateKey(changeIndex)
                .derivePrivateKey(index.toLong())

            val privateKey = addressPrivateKey.privateKey
            val publicKey = privateKey.publicKey()

            // Use testnet WIF prefix (0xEF) for testnet, mainnet prefix (0x80) for mainnet
            val wifPrefix = if (isTestnet) Base58.Prefix.SecretKeyTestnet else Base58.Prefix.SecretKey

            AddressKeyPair(
                publicKey = publicKey.toHex(),
                privateKeyWIF = privateKey.toBase58(wifPrefix)
            )
        } catch (e: Exception) {
            AppLog.e(TAG) { "Failed to get address keys at index $index: ${e.message}" }
            null
        }
    }

    /**
     * Checks if an address belongs to the wallet by scanning derived addresses.
     *
     * Compared as output scripts: [address] is decoded on the wallet's network and its script is
     * matched byte for byte against the wallet's ([findScripts]). A string that is not a valid
     * address there belongs to no wallet. Comparing the text would be wrong for Base58, which is
     * case-sensitive: a string that differs from one of ours only in case is another address.
     */
    fun checkAddressBelongsToWallet(
        address: String,
        accountPublicKey: DeterministicWallet.ExtendedPublicKey,
        scriptType: ScriptType,
        isTestnet: Boolean = false,
        scanRange: Int = WalletConstants.SINGLE_SIG_ADDRESS_GAP
    ): AddressCheckResult? {
        return try {
            val script = OutputScripts.scriptOf(address, BitcoinUtils.getChainHash(isTestnet))
                ?: return AddressCheckResult(false, null, null, null)
            findScripts(setOf(script), accountPublicKey, scriptType, scanRange)[script]
                ?: AddressCheckResult(false, null, null, null)
        } catch (_: Exception) {
            AppLog.e(TAG) { "Failed to check address" }
            null
        }
    }

    /**
     * Finds each of [addresses] among the wallet's first [scanRange] receive and change addresses,
     * in one pass however many there are, stopping once all are found. Each branch key is derived
     * once, where [checkAddressBelongsToWallet] would scan both branches again for every address.
     * Compared as output scripts, as [checkAddressBelongsToWallet] does.
     *
     * @return the addresses found, each with where it sits; the others are absent
     */
    fun findAddresses(
        addresses: Set<String>,
        accountPublicKey: DeterministicWallet.ExtendedPublicKey,
        scriptType: ScriptType,
        isTestnet: Boolean = false,
        scanRange: Int = WalletConstants.SINGLE_SIG_ADDRESS_GAP
    ): Map<String, AddressCheckResult> {
        val chainHash = BitcoinUtils.getChainHash(isTestnet)
        val scripts = addresses.mapNotNull { address -> OutputScripts.scriptOf(address, chainHash)?.let { address to it } }
        val found = findScripts(scripts.mapTo(HashSet()) { it.second }, accountPublicKey, scriptType, scanRange)
        return scripts.mapNotNull { (address, script) -> found[script]?.let { address to it } }.toMap()
    }

    /**
     * Finds each of [scripts] among the output scripts of the wallet's first [scanRange] receive
     * and change addresses, comparing bytes, in one pass that stops once all are found.
     */
    internal fun findScripts(
        scripts: Set<ByteVector>,
        accountPublicKey: DeterministicWallet.ExtendedPublicKey,
        scriptType: ScriptType,
        scanRange: Int = WalletConstants.SINGLE_SIG_ADDRESS_GAP
    ): Map<ByteVector, AddressCheckResult> {
        val found = HashMap<ByteVector, AddressCheckResult>()
        if (scripts.isEmpty()) return found
        for (changeIndex in 0L..1L) {
            val branch = runCatching { accountPublicKey.derivePublicKey(changeIndex) }.getOrNull() ?: continue
            for (index in 0 until scanRange) {
                // Derivation fails for about one index in 2^127; such an index has no script
                val script = runCatching {
                    createScriptPubKey(branch.derivePublicKey(index.toLong()).publicKey, scriptType)
                }.getOrNull() ?: continue
                if (script in scripts && script !in found) {
                    found[script] = AddressCheckResult(
                        belongs = true,
                        derivationPath = "${accountPublicKey.path}/$changeIndex/$index",
                        index = index,
                        isChange = changeIndex == 1L
                    )
                    if (found.size == scripts.size) return found
                }
            }
        }
        return found
    }

    /**
     * Creates a scriptPubKey for a given public key and script type.
     * Used internally for address lookup during PSBT signing.
     */
    fun createScriptPubKey(publicKey: PublicKey, scriptType: ScriptType): ByteVector? {
        return try {
            when (scriptType) {
                ScriptType.P2PKH -> Script.write(Script.pay2pkh(publicKey)).byteVector()
                ScriptType.P2SH_P2WPKH -> {
                    val p2wpkh = Script.pay2wpkh(publicKey)
                    Script.write(Script.pay2sh(p2wpkh)).byteVector()
                }
                ScriptType.P2WPKH -> Script.write(Script.pay2wpkh(publicKey)).byteVector()
                ScriptType.P2TR -> {
                    // BIP-86: the scriptPubKey commits to the tweaked *output* key, not to the
                    // internal key, so the key must go through the no-script TapTweak first.
                    val internalKey = XonlyPublicKey(publicKey)
                    val (outputKey, _) = internalKey.outputKey(Crypto.TaprootTweak.NoScriptTweak)
                    Script.write(Script.pay2tr(outputKey)).byteVector()
                }
            }
        } catch (_: Exception) {
            null
        }
    }
}

/**
 * Result of checking if an address belongs to a wallet.
 */
data class AddressCheckResult(
    val belongs: Boolean,
    val derivationPath: String?,
    val index: Int?,
    val isChange: Boolean?
)
